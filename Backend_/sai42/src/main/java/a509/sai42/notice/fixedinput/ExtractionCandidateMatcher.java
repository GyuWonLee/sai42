package a509.sai42.notice.fixedinput;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource.CitationSpan;
import a509.sai42.analysis.llm.api.DocumentExtractionResponse;
import a509.sai42.analysis.llm.api.DocumentExtractionResponse.Candidate;
import a509.sai42.analysis.llm.api.DocumentExtractionResponse.Citation;
import a509.sai42.analysis.llm.api.DocumentExtractionResponse.Kind;

/**
 * 1단계 추출 후보 → 채택 묶음 고정 ID 자동 대응(187, AUTO_MATCH) 계산. 규칙은 BE3 11-09 회신으로 확정했고, 결정적 규칙만 쓴다
 * (유사도 비교 없음 — 갈리는 후보는 승인 대기 → 사람 검토).
 *
 * <ol>
 *   <li><b>인용 → 009</b>: 인용 문서의 009 중 {@code quote}가 원문({@code quote_text})의 부분 문자열인 블록. 009에 쪽이 있으면 인용 쪽과 같아야
 *       한다. 정확히 하나일 때만. location은 인용 원문 그대로.</li>
 *   <li><b>009 → 고정 ID({@link #EVIDENCE_013})</b>: 인용마다 그 009를 013으로 가리키는 채택 묶음 행을 모으고 <b>인용 간 교집합</b>을 쓴다.
 *       자격 → 010 조건(LOGICAL 제외), 공식 평가 → 012, 과업 → S3 대표 011(대표 행이 직접 걸리면 그 행, 대표 둘 이상이면 승인 대기,
 *       MERGED 행으로만 걸리면 대표로 올림).</li>
 *   <li><b>자격이 갈리면({@link #EXACT_TEXT})</b>: 공백만 정규화했을 때 후보 제목이나 인용 원문이 010 조건 원문과 완전히 같은 행 하나.</li>
 *   <li><b>공식 평가가 013으로 안 맞으면({@link #TITLE_EXACT}, 임시)</b>: 012 {@code title}과 후보 제목이 공백 정규화 후 완전히 같고, 후보 인용이 그
 *       012의 013 근거와 같은 문서·쪽인 행 하나. AI spanKeys가 항목 이름 칸을 포함하게 되면 빠질 규칙이라 표시를 남긴다.</li>
 *   <li>인용이 하나라도 대응되지 않으면 그 후보는 미대응. 한 고정 ID에 후보 둘이면 둘 다 취소.</li>
 *   <li><b>전부 대응({@link Matched#complete})</b>: 추출 후보 전부와 채택 과업(S3 대표) 전부가 대응될 때만 포트에 돌려준다. 하나라도 남으면
 *       승인 대기(empty)이고, 남은 후보는 사람 검토 대상이다.</li>
 * </ol>
 */
@Component
public class ExtractionCandidateMatcher {

	/** 대응 규칙 버전. 저장된 대응은 이 값과 함께 고정한다(규칙이 바뀌어도 같은 입력의 저장값은 그대로). */
	public static final String MATCHER_VERSION = "candidate-matcher/v1";

	public static final String EVIDENCE_013 = "EVIDENCE_013";
	public static final String EXACT_TEXT = "EXACT_TEXT";
	public static final String TITLE_EXACT = "TITLE_EXACT";

	public static final String NO_ADOPTION = "NO_ADOPTION";
	public static final String CITATION_NOT_FOUND = "CITATION_NOT_FOUND";
	public static final String CITATION_AMBIGUOUS = "CITATION_AMBIGUOUS";
	public static final String NO_FIXED_ITEM = "NO_FIXED_ITEM";
	public static final String FIXED_ITEM_AMBIGUOUS = "FIXED_ITEM_AMBIGUOUS";
	public static final String FIXED_ITEM_SHARED = "FIXED_ITEM_SHARED";

	private final NoticeFixedInputService fixedInputs;
	private final NamedParameterJdbcTemplate jdbc;

	public ExtractionCandidateMatcher(NoticeFixedInputService fixedInputs, NamedParameterJdbcTemplate jdbc) {
		this.fixedInputs = fixedInputs;
		this.jdbc = jdbc;
	}

	/**
	 * @param candidateIds      대응된 후보 → 고정 ID(010·012·대표 011)
	 * @param citationSpans     대응된 후보 → 인용마다 009
	 * @param matchRules        대응된 후보 → 맞춘 규칙(EVIDENCE_013·EXACT_TEXT·TITLE_EXACT)
	 * @param unmatched         대응하지 않은 후보 → 사유 코드(사람 검토 대상)
	 * @param unmatchedTasks    대응된 후보가 하나도 가리키지 않는 채택 과업(S3 대표 011)
	 * @param bundleId          계산에 쓴 채택 묶음(없으면 null)
	 */
	public record Matched(Map<String, UUID> candidateIds, Map<String, List<CitationSpan>> citationSpans,
						  Map<String, String> matchRules, Map<String, String> unmatched, Set<UUID> unmatchedTasks,
						  UUID bundleId, long pointerSeq) {

		/** 추출 후보 전부와 채택 과업 전부가 대응됐는지. false면 포트는 empty(승인 대기)를 돌려준다. */
		public boolean complete() {
			return bundleId != null && unmatched.isEmpty() && unmatchedTasks.isEmpty() && !candidateIds.isEmpty();
		}
	}

	private record Span(UUID id, UUID documentId, Integer page, String quote) {
	}

	private record Located(UUID documentId, Integer page) {
	}

	@Transactional(readOnly = true)
	public Matched match(UUID noticeVersionId, DocumentExtractionResponse response) {
		NoticeFixedInput fixed = fixedInputs.fixedInput(noticeVersionId);
		Map<String, String> unmatched = new LinkedHashMap<>();
		if (fixed == null || fixed.adoption() == null) {
			response.candidates().forEach(c -> unmatched.put(c.candidateId(), NO_ADOPTION));
			return new Matched(Map.of(), Map.of(), Map.of(), unmatched, Set.of(), null, 0);
		}

		Map<UUID, String> ruleTitles = new HashMap<>();
		fixed.eligibilityRules().stream().filter(r -> !"LOGICAL".equals(r.kind()))
			.forEach(r -> ruleTitles.put(r.ruleId(), r.title()));
		Map<UUID, String> criterionTitles = new HashMap<>();
		fixed.evaluationCriteria().forEach(c -> criterionTitles.put(c.criterionId(), c.title()));
		Map<String, UUID> representativeByKey = new HashMap<>();
		for (NoticeFixedInput.CoreTask t : fixed.coreTasks()) {
			if (t.coreTaskKey() != null) {
				representativeByKey.putIfAbsent(t.coreTaskKey(), t.requirementId());
			}
		}
		Map<UUID, UUID> representativeOf = new HashMap<>();
		Set<UUID> representatives = new LinkedHashSet<>(representativeByKey.values());
		for (NoticeFixedInput.CoreTask t : fixed.coreTasks()) {
			if (representatives.contains(t.requirementId())) {
				representativeOf.put(t.requirementId(), t.requirementId());
			} else if (t.mergedIntoKey() != null && representativeByKey.containsKey(t.mergedIntoKey())) {
				representativeOf.put(t.requirementId(), representativeByKey.get(t.mergedIntoKey()));
			}
		}

		Map<UUID, List<Span>> spansByDocument = spans(response);
		Map<UUID, Located> spanLocation = new HashMap<>();
		Map<UUID, Map<String, Set<UUID>>> linksBySpan = links(ruleTitles.keySet(), criterionTitles.keySet(),
			representativeOf.keySet(), spanLocation);
		Map<UUID, Set<Located>> criterionLocations = new HashMap<>();
		linksBySpan.forEach((span, byType) -> byType.getOrDefault("EVALUATION_CRITERION", Set.of())
			.forEach(c -> criterionLocations.computeIfAbsent(c, k -> new HashSet<>()).add(spanLocation.get(span))));

		Map<String, UUID> candidateIds = new LinkedHashMap<>();
		Map<String, List<CitationSpan>> citationSpans = new LinkedHashMap<>();
		Map<String, String> matchRules = new LinkedHashMap<>();
		for (Candidate candidate : response.candidates()) {
			List<CitationSpan> spans = new ArrayList<>();
			List<Span> hits = new ArrayList<>();
			String failure = candidate.citations().isEmpty() ? CITATION_NOT_FOUND : null;
			for (Citation citation : candidate.citations()) {
				List<Span> found = spansByDocument.getOrDefault(citation.documentId(), List.of()).stream()
					.filter(s -> s.page() == null || s.page() == citation.page())
					.filter(s -> citation.quote() != null && !citation.quote().isBlank()
						&& s.quote().contains(citation.quote().strip()))
					.toList();
				if (found.isEmpty() || citation.location() == null || citation.location().isBlank()) {
					failure = CITATION_NOT_FOUND;
					break;
				}
				if (found.size() > 1) {
					failure = CITATION_AMBIGUOUS;
					break;
				}
				Span hit = found.getFirst();
				spans.add(new CitationSpan(hit.documentId(), hit.page(), citation.location(), hit.id(), 0));
				hits.add(hit);
			}
			if (failure != null) {
				unmatched.put(candidate.candidateId(), failure);
				continue;
			}
			Set<UUID> targets = intersect(candidate.kind(), hits, linksBySpan, representativeOf, representatives);
			String rule = EVIDENCE_013;
			if (targets.size() > 1 && candidate.kind() == Kind.ELIGIBILITY) {
				Set<String> texts = new HashSet<>();
				texts.add(normalize(candidate.title()));
				candidate.citations().forEach(c -> texts.add(normalize(c.quote())));
				Set<UUID> exact = new LinkedHashSet<>();
				targets.stream().filter(t -> texts.contains(normalize(ruleTitles.get(t)))).forEach(exact::add);
				if (exact.size() == 1) {
					targets = exact;
					rule = EXACT_TEXT;
				}
			}
			if (targets.isEmpty() && candidate.kind().official()) {
				Set<Located> cited = new HashSet<>();
				hits.forEach(h -> cited.add(new Located(h.documentId(), h.page())));
				Set<UUID> titled = new LinkedHashSet<>();
				criterionTitles.forEach((id, title) -> {
					if (Objects.equals(normalize(title), normalize(candidate.title()))
						&& criterionLocations.getOrDefault(id, Set.of()).stream().anyMatch(cited::contains)) {
						titled.add(id);
					}
				});
				if (titled.size() == 1) {
					targets = titled;
					rule = TITLE_EXACT;
				}
			}
			if (targets.isEmpty()) {
				unmatched.put(candidate.candidateId(), NO_FIXED_ITEM);
			} else if (targets.size() > 1) {
				unmatched.put(candidate.candidateId(), FIXED_ITEM_AMBIGUOUS);
			} else {
				candidateIds.put(candidate.candidateId(), targets.iterator().next());
				citationSpans.put(candidate.candidateId(), List.copyOf(spans));
				matchRules.put(candidate.candidateId(), rule);
			}
		}
		// 한 고정 ID에 후보 둘 이상이면 모두 대응 취소
		Map<UUID, List<String>> byTarget = new HashMap<>();
		candidateIds.forEach((c, id) -> byTarget.computeIfAbsent(id, k -> new ArrayList<>()).add(c));
		byTarget.values().stream().filter(list -> list.size() > 1).flatMap(List::stream).toList().forEach(c -> {
			candidateIds.remove(c);
			citationSpans.remove(c);
			matchRules.remove(c);
			unmatched.put(c, FIXED_ITEM_SHARED);
		});
		Set<UUID> unmatchedTasks = new LinkedHashSet<>(representatives);
		unmatchedTasks.removeAll(candidateIds.values());
		return new Matched(Map.copyOf(candidateIds), Map.copyOf(citationSpans), Map.copyOf(matchRules), unmatched,
			Set.copyOf(unmatchedTasks), fixed.adoption().bundleId(), fixed.adoption().pointerSeq());
	}

	/** 공백만 정규화(앞뒤 제거, 연속 공백 하나로). 다른 글자는 바꾸지 않는다. */
	static String normalize(String text) {
		return text == null ? null : text.strip().replaceAll("\\s+", " ");
	}

	/** 인용마다 고정 ID 후보를 모아 교집합. 과업은 대표 행이 직접 걸리면 그 행들, 아니면 MERGED를 대표로 올린다. */
	private static Set<UUID> intersect(Kind kind, List<Span> hits, Map<UUID, Map<String, Set<UUID>>> linksBySpan,
		Map<UUID, UUID> representativeOf, Set<UUID> representatives) {
		String type = switch (kind) {
			case ELIGIBILITY -> "ELIGIBILITY_RULE";
			case TASK -> "REQUIREMENT";
			default -> "EVALUATION_CRITERION";
		};
		Set<UUID> result = null;
		for (Span hit : hits) {
			Set<UUID> entities = new LinkedHashSet<>(linksBySpan.getOrDefault(hit.id(), Map.of()).getOrDefault(type, Set.of()));
			if (kind == Kind.TASK) {
				Set<UUID> direct = new LinkedHashSet<>();
				entities.stream().filter(representatives::contains).forEach(direct::add);
				if (direct.isEmpty()) {
					entities.forEach(e -> {
						UUID representative = representativeOf.get(e);
						if (representative != null) {
							direct.add(representative);
						}
					});
				}
				entities = direct;
			}
			if (result == null) {
				result = entities;
			} else {
				result.retainAll(entities);
			}
		}
		return result == null ? Set.of() : result;
	}

	private Map<UUID, List<Span>> spans(DocumentExtractionResponse response) {
		Set<UUID> documents = new LinkedHashSet<>();
		response.candidates().forEach(c -> c.citations().forEach(ci -> documents.add(ci.documentId())));
		Map<UUID, List<Span>> result = new HashMap<>();
		if (documents.isEmpty()) {
			return result;
		}
		jdbc.query("""
			SELECT id, document_id, page_no, quote_text FROM evidence_span
			WHERE document_id IN (:docs) AND availability_status = 'AVAILABLE'
			""", new MapSqlParameterSource("docs", documents), rs -> {
			Span span = new Span(rs.getObject("id", UUID.class), rs.getObject("document_id", UUID.class),
				(Integer) rs.getObject("page_no"), rs.getString("quote_text"));
			result.computeIfAbsent(span.documentId(), k -> new ArrayList<>()).add(span);
		});
		return result;
	}

	/** 009 → (entity_type → 묶음 행 id). 채택 묶음의 010 조건·012·011(대표·MERGED)만. 009의 문서·쪽도 같이 모은다. */
	private Map<UUID, Map<String, Set<UUID>>> links(Set<UUID> rules, Set<UUID> criteria, Set<UUID> requirements,
		Map<UUID, Located> spanLocation) {
		Set<UUID> entities = new HashSet<>();
		entities.addAll(rules);
		entities.addAll(criteria);
		entities.addAll(requirements);
		Map<UUID, Map<String, Set<UUID>>> result = new HashMap<>();
		if (entities.isEmpty()) {
			return result;
		}
		jdbc.query("""
			SELECT e.evidence_span_id, e.entity_type, e.entity_id, s.document_id, s.page_no
			FROM entity_evidence e JOIN evidence_span s ON s.id = e.evidence_span_id
			WHERE e.entity_id IN (:ids)
			""", new MapSqlParameterSource("ids", entities), rs -> {
			UUID entity = rs.getObject("entity_id", UUID.class);
			String type = rs.getString("entity_type");
			boolean allowed = switch (type) {
				case "ELIGIBILITY_RULE" -> rules.contains(entity);
				case "EVALUATION_CRITERION" -> criteria.contains(entity);
				case "REQUIREMENT" -> requirements.contains(entity);
				default -> false;
			};
			if (allowed) {
				UUID span = rs.getObject("evidence_span_id", UUID.class);
				spanLocation.put(span, new Located(rs.getObject("document_id", UUID.class), (Integer) rs.getObject("page_no")));
				result.computeIfAbsent(span, k -> new HashMap<>()).computeIfAbsent(type, k -> new LinkedHashSet<>()).add(entity);
			}
		});
		return result;
	}
}

package a509.sai42.notice.fixedinput;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource.ApprovalSource;
import a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource.CitationSpan;
import a509.sai42.common.entity.IdGenerator;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 187 대응 저장({@code extraction_candidate_mapping}). 키(공고 버전, 추출 체크섬, 채택 묶음, 포인터 세대, 대응 규칙 버전)마다 처음 계산한 결과 한 행을
 * 남기고 그 뒤로는 저장된 값을 돌려준다. 그래서 같은 입력이면 approvedAt까지 같은 값이다. PENDING_REVIEW 행이 사람 검토 대기 목록이다.
 */
@Component
public class ExtractionCandidateMappingStore {

	public static final String APPROVED = "APPROVED";
	public static final String PENDING_REVIEW = "PENDING_REVIEW";

	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper json;

	public ExtractionCandidateMappingStore(NamedParameterJdbcTemplate jdbc, JsonMapper json) {
		this.jdbc = jdbc;
		this.json = json;
	}

	/**
	 * @param status         APPROVED·PENDING_REVIEW
	 * @param approvalSource APPROVED일 때만 값(AUTO_MATCH·REVIEWED)
	 * @param approvedAt     APPROVED일 때만 값
	 */
	public record Stored(UUID id, String status, Map<String, UUID> candidateIds, Map<String, List<CitationSpan>> citationSpans,
						 UUID bundleId, long pointerSeq, ApprovalSource approvalSource, Instant approvedAt) {

		public boolean approved() {
			return APPROVED.equals(status);
		}
	}

	/** 현재 대응 규칙 버전({@link ExtractionCandidateMatcher#MATCHER_VERSION})으로 {@link #saveIfAbsent(UUID, String, ExtractionCandidateMatcher.Matched, String)}. */
	@Transactional
	public Stored saveIfAbsent(UUID noticeVersionId, String extractionChecksum, ExtractionCandidateMatcher.Matched matched) {
		return saveIfAbsent(noticeVersionId, extractionChecksum, matched, ExtractionCandidateMatcher.MATCHER_VERSION);
	}

	/**
	 * 같은 키(공고 버전, 추출 체크섬, 채택 묶음, 포인터 세대, 대응 규칙 버전)가 없으면 대응 결과를 저장하고(전부 대응이면 AUTO_MATCH 승인),
	 * 있든 없든 저장된 행을 돌려준다. 규칙 버전이 다르면 같은 입력이라도 새로 저장한다(BE3 11-10 협의: 예전 규칙의 승인 행을 다시 쓰지 않음).
	 */
	@Transactional
	public Stored saveIfAbsent(UUID noticeVersionId, String extractionChecksum, ExtractionCandidateMatcher.Matched matched,
							   String matcherVersion) {
		if (matched.bundleId() == null) {
			throw new IllegalArgumentException("채택 묶음 없는 대응은 저장하지 않습니다");
		}
		boolean complete = matched.complete();
		Map<String, Object> spans = new LinkedHashMap<>();
		matched.citationSpans().forEach((candidate, list) -> spans.put(candidate, list.stream().map(s -> {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("documentId", s.documentId().toString());
			m.put("page", s.page());
			m.put("location", s.location());
			m.put("spanId", s.spanId().toString());
			m.put("order", s.order());
			return m;
		}).toList()));
		jdbc.update("""
			INSERT INTO extraction_candidate_mapping (id, opportunity_revision_id, extraction_checksum, adoption_bundle_id,
			    pointer_seq, matcher_version, mapping_status, approval_source, approved_at, candidate_ids, citation_spans,
			    match_rules, unmatched, unmatched_tasks)
			VALUES (:id, :rev, :checksum, :bundle, :pointer, :matcher, :status, :source,
			    CASE WHEN :approved THEN CURRENT_TIMESTAMP END, CAST(:candidates AS jsonb), CAST(:spans AS jsonb),
			    CAST(:rules AS jsonb), CAST(:unmatched AS jsonb), CAST(:tasks AS jsonb))
			ON CONFLICT (opportunity_revision_id, extraction_checksum, adoption_bundle_id, pointer_seq, matcher_version) DO NOTHING
			""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("rev", noticeVersionId)
			.addValue("checksum", extractionChecksum).addValue("bundle", matched.bundleId())
			.addValue("pointer", matched.pointerSeq()).addValue("matcher", matcherVersion)
			.addValue("status", complete ? APPROVED : PENDING_REVIEW)
			.addValue("source", complete ? ApprovalSource.AUTO_MATCH.name() : null).addValue("approved", complete)
			.addValue("candidates", json.writeValueAsString(matched.candidateIds()))
			.addValue("spans", json.writeValueAsString(spans))
			.addValue("rules", json.writeValueAsString(matched.matchRules()))
			.addValue("unmatched", json.writeValueAsString(matched.unmatched()))
			.addValue("tasks", json.writeValueAsString(matched.unmatchedTasks().stream().map(UUID::toString).sorted().toList())));
		return find(noticeVersionId, extractionChecksum, matched.bundleId(), matched.pointerSeq(), matcherVersion).orElseThrow();
	}

	public Optional<Stored> find(UUID noticeVersionId, String extractionChecksum, UUID bundleId, long pointerSeq,
								 String matcherVersion) {
		return jdbc.query("""
			SELECT id, mapping_status, approval_source, approved_at, candidate_ids::text AS candidate_ids,
			       citation_spans::text AS citation_spans, adoption_bundle_id, pointer_seq
			FROM extraction_candidate_mapping
			WHERE opportunity_revision_id = :rev AND extraction_checksum = :checksum AND adoption_bundle_id = :bundle
			  AND pointer_seq = :pointer AND matcher_version = :matcher
			""", new MapSqlParameterSource("rev", noticeVersionId).addValue("checksum", extractionChecksum)
			.addValue("bundle", bundleId).addValue("pointer", pointerSeq).addValue("matcher", matcherVersion), (rs, n) -> {
			Map<String, UUID> candidates = new LinkedHashMap<>();
			json.readTree(rs.getString("candidate_ids")).properties()
				.forEach(e -> candidates.put(e.getKey(), UUID.fromString(e.getValue().asString())));
			Map<String, List<CitationSpan>> spans = new LinkedHashMap<>();
			json.readTree(rs.getString("citation_spans")).properties().forEach(e -> {
				List<CitationSpan> list = new ArrayList<>();
				for (JsonNode s : e.getValue()) {
					list.add(new CitationSpan(UUID.fromString(s.get("documentId").asString()),
						s.get("page").isNull() ? null : s.get("page").asInt(), s.get("location").asString(),
						UUID.fromString(s.get("spanId").asString()), s.get("order").asInt()));
				}
				spans.put(e.getKey(), List.copyOf(list));
			});
			String source = rs.getString("approval_source");
			Timestamp approvedAt = rs.getTimestamp("approved_at");
			return new Stored(rs.getObject("id", UUID.class), rs.getString("mapping_status"), candidates, spans,
				rs.getObject("adoption_bundle_id", UUID.class), rs.getLong("pointer_seq"),
				source == null ? null : ApprovalSource.valueOf(source), approvedAt == null ? null : approvedAt.toInstant());
		}).stream().findFirst();
	}
}

package a509.sai42.notice.structuring;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.JsonNode;

/**
 * 구조화 실행기 ③-3: AI 근거를 BE2 009(evidence_span)로 찾는다(계약 9.5 013 규칙). 013 행 만들기는 {@link PostprocessEvidenceLinker}.
 *
 * <ul>
 *   <li>AI evidenceKey는 009 UUID가 아니다. 응답 {@code evidence[key]}의 {@code parseResultId}(prs-…)·{@code blockId}로 009
 *       {@code span_key = "<prs-…>:<blockId>"}를 찾는다.</li>
 *   <li>대조: 그 prs가 이번 요청 requestedInputs(R에 들어가는 입력)의 같은 문서 P인지, 009 {@code document_id}가 근거의 documentId인지,
 *       009 {@code content_hash}(= quote_text SHA-256)가 근거의 {@code quoteSha256}인지. 하나라도 다르면 그 근거는 연결하지 않는다.</li>
 *   <li>106 제출 목록은 키 대신 blockId만 주므로 목록의 문서 → requestedInputs의 P로 같은 방식으로 찾는다(인용 지문 대조 없음).</li>
 *   <li>빈 블록은 009가 없으므로(파싱 저장이 비운 블록은 넣지 않음) {@code SPAN_NOT_FOUND}가 된다.</li>
 * </ul>
 */
@Component
public class PostprocessEvidenceResolver {

	private final NamedParameterJdbcTemplate jdbc;

	public PostprocessEvidenceResolver(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/** 찾은 009(키 → id, 키 → span_key)와 못 찾은 이유(키 → 코드). */
	public record Resolved(Map<String, UUID> spans, Map<String, String> spanKeys, Map<String, String> failures) {
	}

	/**
	 * @param keys AI evidenceKey 목록(항목·010 노드·012 후보가 참조한 것)
	 */
	@Transactional(readOnly = true)
	public Resolved resolveKeys(PostprocessRequest request, JsonNode response, Collection<String> keys) {
		Map<String, String> prsByDocument = prsByDocument(request);
		JsonNode evidence = response.path("evidence");
		Map<String, String> failures = new LinkedHashMap<>();
		Map<String, Wanted> wanted = new LinkedHashMap<>();
		for (String key : new LinkedHashSet<>(keys)) {
			JsonNode e = evidence.path(key);
			if (!e.isObject()) {
				failures.put(key, "EVIDENCE_KEY_UNKNOWN");
				continue;
			}
			String document = text(e, "documentId");
			String prs = text(e, "parseResultId");
			String block = text(e, "blockId");
			if (document == null || prs == null || block == null || !prs.equals(prsByDocument.get(document))) {
				failures.put(key, "EVIDENCE_SOURCE_MISMATCH");
				continue;
			}
			wanted.put(key, new Wanted(prs + ":" + block, document, text(e, "quoteSha256")));
		}
		Map<String, UUID> spans = new LinkedHashMap<>();
		Map<String, String> spanKeys = new LinkedHashMap<>();
		Map<String, Span> found = spans(wanted.values().stream().map(Wanted::spanKey).toList());
		wanted.forEach((key, w) -> {
			Span s = found.get(w.spanKey());
			if (s == null) {
				failures.put(key, "SPAN_NOT_FOUND");
			} else if (!s.documentId().toString().equals(w.documentId())) {
				failures.put(key, "SPAN_DOCUMENT_MISMATCH");
			} else if (w.quoteSha256() == null || !w.quoteSha256().equals(s.contentHash())) {
				failures.put(key, "QUOTE_MISMATCH");
			} else {
				spans.put(key, s.id());
				spanKeys.put(key, w.spanKey());
			}
		});
		return new Resolved(spans, spanKeys, failures);
	}

	/**
	 * 106 제출 목록 블록. 반환 키는 {@code "<documentId>/<blockId>"}.
	 */
	@Transactional(readOnly = true)
	public Resolved resolveBlocks(PostprocessRequest request, String documentId, Collection<String> blockIds) {
		String prs = prsByDocument(request).get(documentId);
		Map<String, String> failures = new LinkedHashMap<>();
		Map<String, UUID> spans = new LinkedHashMap<>();
		Map<String, String> spanKeys = new LinkedHashMap<>();
		if (prs == null) {
			blockIds.forEach(b -> failures.put(documentId + "/" + b, "EVIDENCE_SOURCE_MISMATCH"));
			return new Resolved(spans, spanKeys, failures);
		}
		Map<String, Span> found = spans(blockIds.stream().map(b -> prs + ":" + b).toList());
		for (String b : new LinkedHashSet<>(blockIds)) {
			Span s = found.get(prs + ":" + b);
			String key = documentId + "/" + b;
			if (s == null) {
				failures.put(key, "SPAN_NOT_FOUND");
			} else if (!s.documentId().toString().equals(documentId)) {
				failures.put(key, "SPAN_DOCUMENT_MISMATCH");
			} else {
				spans.put(key, s.id());
				spanKeys.put(key, prs + ":" + b);
			}
		}
		return new Resolved(spans, spanKeys, failures);
	}

	/** 응답 전체에서 항목·010 노드(직접·동등)·012 후보가 참조한 evidenceKey. */
	public static Set<String> referencedKeys(JsonNode response) {
		Set<String> keys = new LinkedHashSet<>();
		response.path("items").forEach(i -> i.path("evidenceKeys").forEach(k -> keys.add(k.asString())));
		response.path("eligibilityTree").path("tree").path("nodes").forEach(n -> {
			n.path("evidenceKeys").forEach(k -> keys.add(k.asString()));
			n.path("equivalentEvidenceKeys").forEach(k -> keys.add(k.asString()));
		});
		response.path("evaluationPoints").forEach(p -> p.path("candidates")
			.forEach(c -> c.path("spanKeys").forEach(k -> keys.add(k.asString()))));
		return keys;
	}

	private static Map<String, String> prsByDocument(PostprocessRequest request) {
		Map<String, String> result = new HashMap<>();
		request.requestedInputs().stream().filter(i -> "DOCUMENT".equals(i.inputKind()) && i.documentId() != null)
			.forEach(i -> result.put(i.documentId(), i.parseResultId()));
		return result;
	}

	private Map<String, Span> spans(List<String> spanKeys) {
		Map<String, Span> result = new HashMap<>();
		if (spanKeys.isEmpty()) {
			return result;
		}
		List<String> distinct = new ArrayList<>(new LinkedHashSet<>(spanKeys));
		jdbc.query("""
			SELECT id, span_key, document_id, content_hash FROM evidence_span WHERE span_key IN (:keys)
			""", new MapSqlParameterSource("keys", distinct), rs -> {
			result.put(rs.getString("span_key"), new Span(rs.getObject("id", UUID.class),
				rs.getObject("document_id", UUID.class), rs.getString("content_hash")));
		});
		return result;
	}

	private static String text(JsonNode node, String field) {
		JsonNode value = node.path(field);
		return value.isString() ? value.asString() : null;
	}

	private record Wanted(String spanKey, String documentId, String quoteSha256) {
	}

	private record Span(UUID id, UUID documentId, String contentHash) {
	}
}

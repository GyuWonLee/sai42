package a509.sai42.notice.structuring;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Component;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.notice.structuring.NoticeResultSetStore.Requirement;
import a509.sai42.notice.structuring.PostprocessResultMapper.Mapped;
import tools.jackson.databind.JsonNode;

/**
 * 구조화 실행기 ③-3: R에 저장할 항목 행과 AI 근거를 묶어 013 연결 행을 만든다(저장 전, 봉인 전).
 *
 * <ul>
 *   <li>011 REQUIREMENT: {@code items[itemKey].evidenceKeys} → DIRECT</li>
 *   <li>010 ELIGIBILITY_RULE: 노드 {@code evidenceKeys} → DIRECT, {@code equivalentEvidenceKeys} → EQUIVALENT</li>
 *   <li>012 EVALUATION_CRITERION: 후보 {@code spanKeys} → DIRECT</li>
 *   <li>106 SUBMISSION_REQUIREMENT: 목록 항목 {@code blockIds}(목록 documentId의 요청 P) → DIRECT</li>
 *   <li>011에 근거 키가 하나도 없으면 {@code EVIDENCE_MISSING}(BE3 대표 과업 후보라 근거 필수).</li>
 *   <li>근거를 못 찾은 키는 연결하지 않고 사유를 남긴다({@link PostprocessEvidenceResolver}). 같은 (항목, 009, 역할)은 한 번만.</li>
 * </ul>
 */
@Component
public class PostprocessEvidenceLinker {

	public static final String REQUIREMENT = "REQUIREMENT";
	public static final String ELIGIBILITY_RULE = "ELIGIBILITY_RULE";
	public static final String EVALUATION_CRITERION = "EVALUATION_CRITERION";
	public static final String SUBMISSION_REQUIREMENT = "SUBMISSION_REQUIREMENT";
	public static final String DIRECT = "DIRECT";
	public static final String EQUIVALENT = "EQUIVALENT";

	private final PostprocessEvidenceResolver resolver;

	public PostprocessEvidenceLinker(PostprocessEvidenceResolver resolver) {
		this.resolver = resolver;
	}

	/** 013 한 행(id는 새 UUID). spanKey는 봉인 해시용 009 고정 키. */
	public record Link(UUID id, String entityType, UUID entityId, String itemId, String canonicalPath, String linkRole,
					   UUID evidenceSpanId, String spanKey) {
	}

	/**
	 * @param failures 연결하지 못한 근거: {@code "<entityType>/<itemId>/<근거 키 또는 documentId/blockId>"} → 사유 코드
	 */
	public record Linked(List<Link> links, Map<String, String> failures) {
	}

	public Linked link(PostprocessRequest request, JsonNode response, Mapped mapped) {
		List<Want> wants = new ArrayList<>();
		Map<String, JsonNode> items = new HashMap<>();
		response.path("items").forEach(i -> items.put(i.path("itemKey").asString(), i));
		Map<String, String> missing = new LinkedHashMap<>();
		for (Requirement r : mapped.requirements()) {
			JsonNode item = items.get(r.itemId());
			if (item == null || strings(item.path("evidenceKeys")).isEmpty()) {
				// 011은 BE3 대표 과업 후보라 근거가 반드시 있어야 한다
				missing.put(REQUIREMENT + "/" + r.itemId(), "EVIDENCE_MISSING");
			} else {
				strings(item.path("evidenceKeys")).forEach(k -> wants.add(
					new Want(REQUIREMENT, r.id(), r.itemId(), r.canonicalPath(), DIRECT, k, null)));
			}
		}
		Map<String, JsonNode> nodes = new HashMap<>();
		response.path("eligibilityTree").path("tree").path("nodes").forEach(n -> nodes.put(n.path("id").asString(), n));
		for (Map<String, Object> row : mapped.eligibilityRules()) {
			JsonNode node = nodes.get((String) row.get("item_id"));
			if (node != null) {
				add(wants, ELIGIBILITY_RULE, row, DIRECT, strings(node.path("evidenceKeys")));
				add(wants, ELIGIBILITY_RULE, row, EQUIVALENT, strings(node.path("equivalentEvidenceKeys")));
			}
		}
		Map<String, JsonNode> candidates = new HashMap<>();
		response.path("evaluationPoints").forEach(p -> p.path("candidates").forEach(c ->
			candidates.put(p.path("itemKey").asString() + "/" + c.path("key").asString(), c)));
		for (Map<String, Object> row : mapped.evaluationCriteria()) {
			JsonNode c = candidates.get((String) row.get("item_id"));
			if (c != null) {
				add(wants, EVALUATION_CRITERION, row, DIRECT, strings(c.path("spanKeys")));
			}
		}
		Map<String, String> submissionDocuments = new HashMap<>();
		Map<String, JsonNode> submissionItems = new HashMap<>();
		// 항목 ID는 R 저장과 같은 규칙(같은 순서로 불러야 "~2" 순번이 맞는다)
		Map<String, Integer> seen = new HashMap<>();
		response.path("submissionDocuments").path("lists").forEach(l -> l.path("items").forEach(i -> {
			String itemId = PostprocessResultMapper.submissionItemId(seen, l.path("headingBlockId").asString(),
				i.path("no").asString());
			submissionDocuments.put(itemId, l.path("documentId").asString());
			submissionItems.put(itemId, i);
		}));
		for (Map<String, Object> row : mapped.submissionRequirements()) {
			String itemId = (String) row.get("item_id");
			JsonNode i = submissionItems.get(itemId);
			if (i != null) {
				String document = submissionDocuments.get(itemId);
				strings(i.path("blockIds")).forEach(b -> wants.add(new Want(SUBMISSION_REQUIREMENT, (UUID) row.get("id"),
					itemId, (String) row.get("canonical_path"), DIRECT, document + "/" + b, b)));
			}
		}
		Linked linked = resolve(request, response, wants);
		if (missing.isEmpty()) {
			return linked;
		}
		Map<String, String> failures = new LinkedHashMap<>(missing);
		failures.putAll(linked.failures());
		return new Linked(linked.links(), failures);
	}

	private Linked resolve(PostprocessRequest request, JsonNode response, List<Want> wants) {
		Set<String> keys = new LinkedHashSet<>();
		Map<String, Set<String>> blocksByDocument = new LinkedHashMap<>();
		for (Want w : wants) {
			if (w.blockId() == null) {
				keys.add(w.key());
			} else {
				blocksByDocument.computeIfAbsent(w.key().substring(0, w.key().length() - w.blockId().length() - 1),
					d -> new LinkedHashSet<>()).add(w.blockId());
			}
		}
		var byKey = resolver.resolveKeys(request, response, keys);
		Map<String, UUID> spans = new HashMap<>(byKey.spans());
		Map<String, String> spanKeys = new HashMap<>(byKey.spanKeys());
		Map<String, String> reasons = new HashMap<>(byKey.failures());
		blocksByDocument.forEach((document, blocks) -> {
			var byBlock = resolver.resolveBlocks(request, document, blocks);
			spans.putAll(byBlock.spans());
			spanKeys.putAll(byBlock.spanKeys());
			reasons.putAll(byBlock.failures());
		});
		List<Link> links = new ArrayList<>();
		Map<String, String> failures = new LinkedHashMap<>();
		Set<String> seen = new LinkedHashSet<>();
		for (Want w : wants) {
			UUID span = spans.get(w.key());
			if (span == null) {
				failures.put(w.entityType() + "/" + w.itemId() + "/" + w.key(), reasons.getOrDefault(w.key(), "SPAN_NOT_FOUND"));
				continue;
			}
			if (seen.add(w.entityType() + "|" + w.entityId() + "|" + span + "|" + w.linkRole())) {
				links.add(new Link(IdGenerator.newId(), w.entityType(), w.entityId(), w.itemId(), w.canonicalPath(),
					w.linkRole(), span, spanKeys.get(w.key())));
			}
		}
		return new Linked(links, failures);
	}

	private static void add(List<Want> wants, String type, Map<String, Object> row, String role, List<String> keys) {
		keys.forEach(k -> wants.add(new Want(type, (UUID) row.get("id"), (String) row.get("item_id"),
			(String) row.get("canonical_path"), role, k, null)));
	}

	private static List<String> strings(JsonNode array) {
		List<String> result = new ArrayList<>();
		array.forEach(v -> {
			if (v.isString()) {
				result.add(v.asString());
			}
		});
		return result;
	}

	/** blockId가 있으면 106 블록(key = documentId/blockId), 없으면 AI 근거 키. */
	private record Want(String entityType, UUID entityId, String itemId, String canonicalPath, String linkRole, String key,
						String blockId) {
	}
}

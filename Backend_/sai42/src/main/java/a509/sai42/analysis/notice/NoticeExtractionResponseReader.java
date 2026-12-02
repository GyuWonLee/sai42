package a509.sai42.analysis.notice;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import a509.sai42.analysis.llm.api.AssessmentFailure;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * notice-extraction-response-v1 해석·검증(원문 추출 모드, 11-17). 모델 응답을 {@link NoticeExtractionItems}로 바꾸고, 분석 입력으로 쓸 수 없는
 * 응답은 사유 코드와 함께 거절한다(유료 재호출은 하지 않는다). 검사:
 * <ul>
 *   <li>요청 ID·문서 목록: 문서마다 읽기 상태 1번, 모두 COMPLETE. 미해결 항목은 거절하지 않고 추출 결과에 남긴다(11-17).</li>
 *   <li>평가 항목: 1개 이상, 지역 ID 중복·순환·없는 상위 없음, 배점 잎 합 = 100(또는 가격 잎이 있고 기술 잎 합 = 100, 11-17),
 *       배점 잎마다 인용, 기술 배점 잎마다 방식(QUALITATIVE·QUANTITATIVE).</li>
 *   <li>자격 규칙: 종류(CONDITION·LOGICAL)·연산자, 조건마다 내용과 인용, 비교 칸은 객체이거나 null.</li>
 *   <li>과업: 목적과 인용. 인용은 문서 목록 안의 문서·1 이상 쪽·비지 않은 문장.</li>
 * </ul>
 */
public final class NoticeExtractionResponseReader {

	public static final String RESPONSE_SCHEMA = "notice-extraction-response-v1";
	static final int MAX_TASKS = 10;
	static final int MAX_QUOTE = 600;
	private static final Set<String> STAGES = Set.of("TECHNICAL", "PRICE");
	private static final Set<String> METHODS = Set.of("QUALITATIVE", "QUANTITATIVE");
	private static final Set<String> OPERATORS = Set.of("AND", "OR", "NOT");
	private static final Set<String> SCOPES = Set.of("SINGLE", "CONSORTIUM", "ALL", "UNKNOWN");
	private static final JsonMapper JSON = new JsonMapper();

	/** 배점이 하나도 없어 평가 항목을 0건으로 둔 추출의 미해결 표시. */
	static final String EVALUATION_POINTS_UNCONFIRMED_CODE = "EVALUATION_POINTS_UNCONFIRMED";
	public static final String EVALUATION_POINTS_UNCONFIRMED = EVALUATION_POINTS_UNCONFIRMED_CODE + ": 문서에 항목별 배점이 없어 평가 항목 없이 분석한다";

	/** 배점 미확인으로 평가 항목을 0건으로 둔 추출인지. */
	public static boolean pointsUnconfirmed(NoticeExtractionItems items) {
		return items.criteria().isEmpty() && items.unresolved().contains(EVALUATION_POINTS_UNCONFIRMED);
	}

	/** 문서 목록 한 줄(요청에 실은 순서·이름). */
	public record ManifestDocument(UUID documentId, String role, String fileName) {}

	public NoticeExtractionItems read(String content, UUID requestId, UUID extractionId, List<ManifestDocument> manifest) {
		JsonNode root;
		try {
			root = JSON.readTree(content == null ? "" : content);
		} catch (RuntimeException ex) {
			throw reject("NOTICE_EXTRACTION_MALFORMED");
		}
		if (root == null || !root.isObject() || !RESPONSE_SCHEMA.equals(text(root, "schemaVersion"))) throw reject("NOTICE_EXTRACTION_MALFORMED");
		if (!requestId.toString().equals(text(root, "requestId"))) throw reject("NOTICE_EXTRACTION_IDENTITY_MISMATCH");
		Map<UUID, String> names = new HashMap<>();
		manifest.forEach(d -> names.put(d.documentId(), d.fileName()));
		documents(root.path("documents"), names.keySet());
		// 11-17: 미해결 항목은 거절하지 않고 추출 결과에 그대로 남긴다(배점 표기 설명 등 정보성 문장이 많다). 구조 검사는 아래에서 한다
		List<String> unresolved = new ArrayList<>();
		for (JsonNode u : array(root, "unresolved")) {
			if (!u.isString() || u.asString().isBlank()) throw reject("NOTICE_EXTRACTION_MALFORMED");
			// 배점 미확인 표시는 서버만 붙인다. 모델이 같은 문장을 써도 평가 0건 응답이 NO_CRITERIA를 피하지 못하게 거른다
			if (u.asString().strip().startsWith(EVALUATION_POINTS_UNCONFIRMED_CODE)) continue;
			unresolved.add(u.asString().strip());
		}

		List<NoticeExtractionItems.Citation> citations = new ArrayList<>();
		Map<String, UUID> criterionIds = ids(array(root, "criteria"), extractionId, "criterion");
		Map<String, UUID> ruleIds = ids(array(root, "eligibilityRules"), extractionId, "rule");
		Map<String, UUID> taskIds = ids(array(root, "tasks"), extractionId, "task");

		List<NoticeExtractionItems.Criterion> criteria = new ArrayList<>();
		int order = 0;
		for (JsonNode c : array(root, "criteria")) {
			UUID id = criterionIds.get(text(c, "localId"));
			String stage = text(c, "stage");
			if (stage == null || !STAGES.contains(stage)) throw reject("NOTICE_EXTRACTION_STAGE_INVALID");
			String title = text(c, "title");
			if (title == null) throw reject("NOTICE_EXTRACTION_CRITERION_INVALID");
			BigDecimal points = number(c, "points");
			if (points != null && points.signum() < 0) throw reject("NOTICE_EXTRACTION_CRITERION_INVALID");
			String method = text(c, "method");
			if (method != null && !METHODS.contains(method)) throw reject("NOTICE_EXTRACTION_METHOD_INVALID");
			criteria.add(new NoticeExtractionItems.Criterion(id, parent(c, criterionIds), stage, title, text(c, "detail"), points,
				text(c, "unit"), method, text(c, "scoringMethodText"), order++, citations(c, extractionId, "criterion:" + text(c, "localId"), names, citations)));
		}
		List<NoticeExtractionItems.Rule> rules = new ArrayList<>();
		order = 0;
		for (JsonNode r : array(root, "eligibilityRules")) {
			UUID id = ruleIds.get(text(r, "localId"));
			String kind = text(r, "kind");
			String operator = text(r, "logicalOperator");
			String category = text(r, "category");
			String requirement = text(r, "requirement");
			if ("LOGICAL".equals(kind)) {
				if (operator == null || !OPERATORS.contains(operator)) throw reject("NOTICE_EXTRACTION_RULE_INVALID");
				category = null;
			} else if ("CONDITION".equals(kind)) {
				if (requirement == null || operator != null) throw reject("NOTICE_EXTRACTION_RULE_INVALID");
			} else {
				throw reject("NOTICE_EXTRACTION_RULE_INVALID");
			}
			String scope = text(r, "applicationScope");
			if (scope == null || !SCOPES.contains(scope)) scope = "UNKNOWN";
			JsonNode comparison = r.get("comparison");
			if (comparison != null && !comparison.isNull() && !comparison.isObject()) throw reject("NOTICE_EXTRACTION_RULE_INVALID");
			JsonNode required = r.get("requiredValue");
			var ruleCitations = citations(r, extractionId, "rule:" + text(r, "localId"), names, citations);
			if ("CONDITION".equals(kind) && ruleCitations.isEmpty()) throw reject("NOTICE_EXTRACTION_CITATION_MISSING");
			JsonNode mandatory = r.get("mandatory");
			rules.add(new NoticeExtractionItems.Rule(id, parent(r, ruleIds), kind, operator, category,
				requirement == null ? (operator == null ? "LOGICAL" : operator) : requirement,
				mandatory == null || !mandatory.isBoolean() || mandatory.asBoolean(), scope,
				comparison == null || comparison.isNull() ? null : comparison, required == null || required.isNull() ? null : required,
				category, order++, ruleCitations));
		}
		List<NoticeExtractionItems.Task> tasks = new ArrayList<>();
		order = 0;
		for (JsonNode t : array(root, "tasks")) {
			String purpose = text(t, "purpose");
			if (purpose == null) throw reject("NOTICE_EXTRACTION_TASK_INVALID");
			var taskCitations = citations(t, extractionId, "task:" + text(t, "localId"), names, citations);
			if (taskCitations.isEmpty()) throw reject("NOTICE_EXTRACTION_CITATION_MISSING");
			tasks.add(new NoticeExtractionItems.Task(taskIds.get(text(t, "localId")), purpose, text(t, "technology"), text(t, "deliverables"),
				text(t, "scope"), order++, taskCitations));
		}
		if (tasks.size() > MAX_TASKS) throw reject("NOTICE_EXTRACTION_TOO_MANY_TASKS");
		if (!criteria.isEmpty() && criteria.stream().allMatch(c -> c.points() == null)) {
			// 배점 미확인(11-17): 문서에 항목별 배점이 하나도 없으면(세부 평가표가 첨부되지 않은 공고) 평가 항목을 0건으로 두고 사유를 남긴다.
			// 채택 경로의 배점 미확인 평가와 같이 평가 영역 EMPTY_CONFIRMED로 넘겨, 점수 없이 자격·과업만 분석한다
			criteria = List.of();
			unresolved.add(EVALUATION_POINTS_UNCONFIRMED);
		}
		var items = new NoticeExtractionItems(criteria, rules, tasks, citations, unresolved);
		validate(items);
		return items;
	}

	/** 분석 입력으로 쓸 수 있는 구조인지(파싱 뒤, 저장 전). */
	public static void validate(NoticeExtractionItems items) {
		boolean unconfirmed = pointsUnconfirmed(items);
		if (items.criteria().isEmpty() && !unconfirmed) throw reject("NOTICE_EXTRACTION_NO_CRITERIA");
		Map<UUID, NoticeExtractionItems.Criterion> byId = new LinkedHashMap<>();
		items.criteria().forEach(c -> byId.put(c.id(), c));
		acyclic(byId.keySet(), id -> byId.get(id).parentId(), "NOTICE_EXTRACTION_CRITERIA_TREE_INVALID");
		Map<UUID, NoticeExtractionItems.Rule> rules = new LinkedHashMap<>();
		items.eligibilityRules().forEach(r -> rules.put(r.id(), r));
		acyclic(rules.keySet(), id -> rules.get(id).parentId(), "NOTICE_EXTRACTION_RULE_TREE_INVALID");
		for (var r : items.eligibilityRules()) {
			if (r.parentId() != null && !"LOGICAL".equals(rules.get(r.parentId()).kind())) throw reject("NOTICE_EXTRACTION_RULE_TREE_INVALID");
		}
		// 배점 미확인(평가 항목 0건)은 배점 잎·합계 검사만 건너뛴다. 기준·규칙 트리 검사는 위에서 그대로 했다
		if (unconfirmed) return;
		// 잎 = 배점 있는 항목 가운데, 다른 배점 항목의 가장 가까운 배점 조상이 아닌 것(AdoptedNoticePreparation.leaves와 같은 규칙)
		Set<UUID> scoredParents = new HashSet<>();
		for (var c : items.criteria()) {
			UUID parent = nearestScoredAncestor(c, byId);
			if (parent != null) scoredParents.add(parent);
		}
		BigDecimal total = BigDecimal.ZERO, withoutPrice = BigDecimal.ZERO;
		boolean hasPrice = false;
		for (var c : items.criteria()) {
			if (c.points() == null || scoredParents.contains(c.id())) continue;
			total = total.add(c.points());
			if ("PRICE".equals(c.stage())) hasPrice = true; else withoutPrice = withoutPrice.add(c.points());
			// 채택 경로와 같은 조건: 배점 잎마다 공고 근거, 가격이 아닌 배점 잎마다 방식
			if (c.citationIds().isEmpty()) throw reject("NOTICE_EXTRACTION_CITATION_MISSING");
			if ("TECHNICAL".equals(c.stage()) && c.method() == null) throw reject("NOTICE_EXTRACTION_METHOD_MISSING");
		}
		// 전체 잎 합 100, 또는 가격 잎이 있고 기술 잎 합 100(기술 원배점 + 가격 비율 표기 공고). 채택 경로·채점 정책과 같은 규칙
		if (!a509.sai42.analysis.llm.api.OfficialScoringPolicy.pointsComplete(total, withoutPrice, hasPrice))
			throw reject("NOTICE_EXTRACTION_POINTS_NOT_100");
	}

	/** 가장 가까운 배점 있는 조상(없으면 null). AdoptedNoticePreparation.scoredParent와 같은 규칙이다. */
	static UUID nearestScoredAncestor(NoticeExtractionItems.Criterion c, Map<UUID, NoticeExtractionItems.Criterion> byId) {
		if (c.points() == null) return null;
		UUID parent = c.parentId();
		while (parent != null) {
			var row = byId.get(parent);
			if (row.points() != null) return parent;
			parent = row.parentId();
		}
		return null;
	}

	private static void acyclic(Set<UUID> ids, java.util.function.Function<UUID, UUID> parentOf, String code) {
		for (UUID id : ids) {
			Set<UUID> seen = new HashSet<>();
			UUID node = id;
			while (node != null) {
				if (!seen.add(node)) throw reject(code);
				UUID parent = parentOf.apply(node);
				if (parent != null && !ids.contains(parent)) throw reject(code);
				node = parent;
			}
		}
	}

	private static void documents(JsonNode documents, Set<UUID> manifest) {
		if (!documents.isArray()) throw reject("NOTICE_EXTRACTION_MALFORMED");
		Set<UUID> seen = new HashSet<>();
		for (JsonNode d : documents) {
			UUID id = uuid(d, "documentId");
			if (id == null || !manifest.contains(id) || !seen.add(id)) throw reject("NOTICE_EXTRACTION_DOCUMENT_MISMATCH");
			if (!"COMPLETE".equals(text(d, "status"))) throw reject("NOTICE_EXTRACTION_DOCUMENT_INCOMPLETE");
		}
		if (!seen.equals(manifest)) throw reject("NOTICE_EXTRACTION_DOCUMENT_MISMATCH");
	}

	private static Map<String, UUID> ids(List<JsonNode> nodes, UUID extractionId, String kind) {
		Map<String, UUID> ids = new LinkedHashMap<>();
		for (JsonNode n : nodes) {
			String local = text(n, "localId");
			if (local == null || ids.put(local, NoticeExtractionItems.itemId(extractionId, kind, local)) != null) throw reject("NOTICE_EXTRACTION_ID_INVALID");
		}
		return ids;
	}

	private static UUID parent(JsonNode node, Map<String, UUID> ids) {
		String parent = text(node, "parentLocalId");
		if (parent == null) return null;
		UUID id = ids.get(parent);
		if (id == null) throw reject("NOTICE_EXTRACTION_PARENT_MISSING");
		return id;
	}

	private static List<UUID> citations(JsonNode node, UUID extractionId, String owner, Map<UUID, String> names,
		List<NoticeExtractionItems.Citation> all) {
		List<UUID> ids = new ArrayList<>();
		int index = 0;
		for (JsonNode c : array(node, "citations")) {
			UUID document = uuid(c, "documentId");
			JsonNode page = c.path("page");
			String quote = text(c, "quote");
			if (document == null || !names.containsKey(document) || !page.isIntegralNumber() || page.asInt() < 1
				|| quote == null || quote.length() > MAX_QUOTE) throw reject("NOTICE_EXTRACTION_CITATION_INVALID");
			String location = text(c, "location");
			UUID id = NoticeExtractionItems.itemId(extractionId, "citation", owner + ":" + index++);
			all.add(new NoticeExtractionItems.Citation(id, document, names.get(document), page.asInt(), location == null ? "p" + page.asInt() : location, quote));
			ids.add(id);
		}
		return ids;
	}

	private static List<JsonNode> array(JsonNode node, String field) {
		JsonNode value = node.get(field);
		if (value == null || value.isNull()) return List.of();
		if (!value.isArray()) throw reject("NOTICE_EXTRACTION_MALFORMED");
		List<JsonNode> out = new ArrayList<>();
		value.forEach(out::add);
		return out;
	}

	private static String text(JsonNode node, String field) {
		JsonNode value = node.get(field);
		return value != null && value.isString() && !value.asString().isBlank() ? value.asString().strip() : null;
	}

	private static BigDecimal number(JsonNode node, String field) {
		JsonNode value = node.get(field);
		if (value == null || value.isNull()) return null;
		if (!value.isNumber()) throw reject("NOTICE_EXTRACTION_CRITERION_INVALID");
		return value.decimalValue();
	}

	private static UUID uuid(JsonNode node, String field) {
		String value = text(node, field);
		try {
			return value == null ? null : UUID.fromString(value);
		} catch (IllegalArgumentException ex) {
			return null;
		}
	}

	static AssessmentFailure reject(String code) {
		return new AssessmentFailure(AssessmentFailure.Stage.EXTRACTION, AssessmentFailure.Kind.VALIDATION, code);
	}
}

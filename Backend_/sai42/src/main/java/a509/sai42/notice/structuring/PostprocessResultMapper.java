package a509.sai42.notice.structuring;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.notice.structuring.NoticeResultSetStore.Area;
import a509.sai42.notice.structuring.NoticeResultSetStore.Requirement;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 구조화 실행기 ③-1: 검증을 통과한 AI {@code postprocess/v1} FINAL 응답을 R 저장 행으로 바꾼다(DB 없음).
 * 규칙은 매핑표 2장(11-06)·9.5(11-09). R 열기·저장·봉인은 다음 단계에서 {@link NoticeResultSetStore}로 한다.
 *
 * <ul>
 *   <li><b>영역</b>: 응답 {@code areas}의 이름·status·itemCount 그대로(OVERVIEW·ELIGIBILITY·TASK·EVALUATION·BID_SUBMISSION·DELIVERABLE).
 *       TASK·DELIVERABLE 준비 상태를 BE2 TASK로 합치는 판단은 채택(S2)에서 한다.</li>
 *   <li><b>011</b>: {@code items[]} 중 TASK·DELIVERABLE을 selectionIndex로 합쳐 하나의 순서(0부터). title = text 첫 줄(200자,
 *       문장 중간에서 줄이 끊겼으면 새 항목 줄 전까지 이어 붙이고, 맨 앞 글머리 기호는 뗌 — {@link #title}),
 *       description = text 전체, requiredness·requiredCondition(CONDITIONAL인데 조건이 비면 UNKNOWN), is_mandatory = MANDATORY만.
 *       text·requiredCondition의 제어문자(U+0000~U+001F·DEL(U+007F)·C1(U+0080~U+009F), 탭·줄바꿈·CR 제외 — AI 범위와 같음)는
 *       저장 전에 거른다(AI 11-16). AI는 원문 text에 U+0001을 그대로 두므로(경고 CONTROL_CHARACTERS_IN_TEXT) BE2가 바꾼다.
 *       HWP 원문에서 U+0001이 띄어쓰기 자리에 오므로 지우지 않고 공백 하나로 바꾸고(앞뒤 공백과 합침), 줄 끝이면 지운다.
 *       줄 처음이면 제어문자와 뒤 공백만 지우고 앞 들여쓰기 공백은 남긴다.
 *       조건이 거른 뒤 비면 CONDITIONAL이라도 UNKNOWN이다.</li>
 *   <li><b>010</b>: {@code eligibilityTree.tree.nodes[]} 트리 순서(부모 먼저), children 순서가 rule_order. predicate_json = ruleType 원값 +
 *       modelRuleType·conditionSource·effectiveAppliesWhen·referenceTime·comparison(있을 때), required_value_json = requiredValue(형제 필드).
 *       <b>검수 전이라 review_required = true</b>(계약 9.6, humanReview PENDING). is_mandatory = true(트리 구조가 의무 표현),
 *       단 ruleType이 CONTRACT_PERFORMANCE_RESTRICTION(하도급 등 계약 이행 조건)인 조건은 참가 자격이 아니라 false(11-15).</li>
 *   <li><b>012</b>: {@code evaluationPoints[].candidates[]}, TOTAL은 합계 검사용이라 저장하지 않는다. item_id = itemKey/key.
 *       evaluation_stage = evaluationStage(TECHNICAL·PRICE, 없거나 null이면 null — 원문 라벨이 없으면 추정하지 않음).</li>
 *   <li><b>106</b>: {@code submissionDocuments.lists[].items[]}, item_id = headingBlockId#no(AI key는 겹칠 수 있어 안 씀, 같은 ID가
 *       또 나오면 "~2"부터 붙임 — {@link #submissionItemId}),
 *       is_required = MANDATORY·CONDITIONAL, appliesWhen은 필수성 추정에 쓰지 않음, submission_phase BID_SUBMISSION → BID.</li>
 * </ul>
 */
public final class PostprocessResultMapper {

	private static final Set<String> REQUIREMENT_AREAS = Set.of("TASK", "DELIVERABLE");
	private static final Set<String> REQUIREDNESS = Set.of("MANDATORY", "OPTIONAL", "CONDITIONAL", "UNKNOWN");
	private static final int TITLE_MAX = 200;
	/**
	 * 과업 글에서 거를 제어문자 묶음(DEL(U+007F)·C1(U+0080~U+009F) 포함, AI 범위와 같음). 사이 공백까지 한 묶음으로 본다.
	 * 탭·줄바꿈·CR은 원문 줄 구조라 남긴다.
	 */
	private static final String CONTROL = "(?:[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\x7F-\\x9F]+[ ]*)+";
	/** 줄 경계는 \n·\r만 본다(MULTILINE은 C1의 U+0085도 줄 끝으로 봐서 쓰지 않음). */
	private static final String LINE_START = "(?:^|(?<=[\\r\\n]))";
	private static final String LINE_END = "(?=[\\r\\n]|\\z)";
	/** 줄 끝의 제어문자(앞 공백 포함): 지운다. */
	private static final Pattern TRAILING_CONTROL_CHARS = Pattern.compile("[ ]*" + CONTROL + LINE_END);
	/** 줄 처음의 제어문자(뒤 공백 포함): 지우되 앞 들여쓰기 공백은 남긴다(AI 리뷰). */
	private static final Pattern LEADING_CONTROL_CHARS = Pattern.compile("(" + LINE_START + "[ ]*)" + CONTROL);
	/** 줄 안의 제어문자(앞뒤 공백 포함): 공백 하나로 바꾼다. */
	private static final Pattern CONTROL_CHARS = Pattern.compile("[ ]*" + CONTROL);
	/** 012 평가 단계(AI 11-09, `evaluation-stage-label-1`). 그 밖의 값은 검증에서 거절, 없으면 null. */
	static final Set<String> EVALUATION_STAGES = Set.of("TECHNICAL", "PRICE");

	private PostprocessResultMapper() {
	}

	/** R에 저장할 행 묶음. 행 id는 새로 만든 UUID다. */
	public record Mapped(List<Area> areas, List<Requirement> requirements, List<Map<String, Object>> eligibilityRules,
						 List<Map<String, Object>> evaluationCriteria, List<Map<String, Object>> submissionRequirements) {
	}

	public static Mapped map(JsonNode response, JsonMapper json) {
		return new Mapped(areas(response), requirements(response), eligibilityRules(response, json),
			evaluationCriteria(response), submissionRequirements(response));
	}

	static List<Area> areas(JsonNode response) {
		List<Area> result = new ArrayList<>();
		JsonNode areas = response.path("areas");
		for (String name : areas.propertyNames()) {
			JsonNode a = areas.get(name);
			result.add(new Area(name, a.path("status").asString(),
				a.path("itemCount").isIntegralNumber() ? a.path("itemCount").asInt() : null));
		}
		return result;
	}

	static List<Requirement> requirements(JsonNode response) {
		List<JsonNode> items = new ArrayList<>();
		response.path("items").forEach(i -> {
			if (REQUIREMENT_AREAS.contains(i.path("area").asString())) {
				items.add(i);
			}
		});
		items.sort(Comparator.comparingInt(i -> i.path("selectionIndex").asInt()));
		List<Requirement> result = new ArrayList<>();
		int order = 0;
		for (JsonNode i : items) {
			String key = i.path("itemKey").asString();
			String text = replaceControlChars(i.path("text").asString());
			String requiredness = requiredness(i);
			String condition = "CONDITIONAL".equals(requiredness) ? replaceControlChars(str(i, "requiredCondition")) : null;
			if ("CONDITIONAL".equals(requiredness) && blankToNull(condition) == null) {
				// 조건이 제어문자뿐이었으면 거른 뒤 빈 조건이 된다: 기존 규칙대로 UNKNOWN(AI 리뷰)
				requiredness = "UNKNOWN";
				condition = null;
			}
			result.add(new Requirement(IdGenerator.newId(), null, key, order++, i.path("area").asString(),
				title(text, key), text, "MANDATORY".equals(requiredness), "/items/" + key, requiredness, condition));
		}
		return result;
	}

	/** 참가 자격이 아닌 계약 이행 조건(하도급 승인 등). 필수 자격에서 뺀다. */
	static final String CONTRACT_PERFORMANCE_RESTRICTION = "CONTRACT_PERFORMANCE_RESTRICTION";

	static List<Map<String, Object>> eligibilityRules(JsonNode response, JsonMapper json) {
		JsonNode tree = response.path("eligibilityTree").path("tree");
		JsonNode nodes = tree.path("nodes");
		if (!nodes.isArray() || nodes.isEmpty()) {
			return List.of();
		}
		Map<String, JsonNode> byId = new LinkedHashMap<>();
		nodes.forEach(n -> byId.put(n.path("id").asString(), n));
		Map<String, UUID> ids = new HashMap<>();
		byId.keySet().forEach(id -> ids.put(id, IdGenerator.newId()));
		List<Map<String, Object>> rows = new ArrayList<>();
		String root = tree.path("rootId").asString();
		walk(root, null, 0, byId, ids, rows, json);
		return rows;
	}

	private static void walk(String nodeId, String parentId, int order, Map<String, JsonNode> byId, Map<String, UUID> ids,
		List<Map<String, Object>> rows, JsonMapper json) {
		JsonNode n = byId.get(nodeId);
		if (n == null) {
			throw new IllegalArgumentException("ELIGIBILITY_NODE_MISSING: " + nodeId);
		}
		boolean logical = "LOGICAL".equals(n.path("kind").asString());
		Map<String, Object> predicate = new LinkedHashMap<>();
		for (String field : List.of("ruleType", "modelRuleType", "conditionSource", "effectiveAppliesWhen", "referenceTime")) {
			if (n.has(field) && !n.get(field).isNull()) {
				predicate.put(field, json.convertValue(n.get(field), Object.class));
			}
		}
		if (!logical && n.has("comparison") && !n.get("comparison").isNull()) {
			predicate.put("comparison", json.convertValue(n.get("comparison"), Object.class));
		}
		Map<String, Object> row = new LinkedHashMap<>();
		row.put("id", ids.get(nodeId));
		row.put("parent_rule_id", parentId == null ? null : ids.get(parentId));
		row.put("item_id", nodeId);
		row.put("rule_kind", n.path("kind").asString());
		row.put("logical_operator", logical ? n.path("op").asString() : null);
		row.put("rule_order", order);
		row.put("title", logical ? n.path("op").asString() : n.path("condition").asString());
		row.put("predicate_json", predicate.isEmpty() ? null : predicate);
		row.put("required_value_json", !logical && n.has("requiredValue") && !n.get("requiredValue").isNull()
			? json.convertValue(n.get("requiredValue"), Object.class) : null);
		row.put("application_scope", n.path("applicationScope").asString());
		row.put("is_mandatory", !CONTRACT_PERFORMANCE_RESTRICTION.equals(n.path("ruleType").asString()));
		row.put("review_required", true);
		row.put("canonical_path", "/eligibilityTree/" + nodeId);
		row.put("subject_role", n.path("subjectRole").asString());
		row.put("basis_date", n.path("basisDate").isString() ? n.path("basisDate").asString() : null);
		rows.add(row);
		int childOrder = 0;
		for (JsonNode child : n.path("children")) {
			walk(child.asString(), nodeId, childOrder++, byId, ids, rows, json);
		}
	}

	static List<Map<String, Object>> evaluationCriteria(JsonNode response) {
		List<Map<String, Object>> rows = new ArrayList<>();
		for (JsonNode point : response.path("evaluationPoints")) {
			String itemKey = point.path("itemKey").asString();
			Map<String, UUID> ids = new HashMap<>();
			Map<String, Integer> nextOrder = new HashMap<>();
			for (JsonNode c : point.path("candidates")) {
				if ("TOTAL".equals(c.path("role").asString())) {
					continue;
				}
				String key = c.path("key").asString();
				UUID id = IdGenerator.newId();
				ids.put(key, id);
				String parent = c.path("parent").isString() ? c.path("parent").asString() : null;
				int order = nextOrder.merge(String.valueOf(parent), 1, Integer::sum) - 1;
				List<String> description = new ArrayList<>();
				c.path("description").forEach(d -> description.add(d.asString()));
				Map<String, Object> row = new LinkedHashMap<>();
				row.put("id", id);
				row.put("parent_criterion_id", parent == null ? null : ids.get(parent));
				row.put("item_id", itemKey + "/" + key);
				row.put("criterion_order", order);
				row.put("title", c.path("label").asString());
				row.put("description", description.isEmpty() ? null : String.join("\n", description));
				row.put("official_points", c.path("officialPoints").isNumber() ? c.path("officialPoints").decimalValue()
					: (BigDecimal) null);
				row.put("canonical_path", "/evaluationPoints/" + itemKey + "/" + key);
				String stage = str(c, "evaluationStage");
				row.put("evaluation_stage", stage != null && EVALUATION_STAGES.contains(stage) ? stage : null);
				rows.add(row);
			}
		}
		return rows;
	}

	/**
	 * 106 항목 ID(headingBlockId#no). 같은 머리 아래 번호가 다시 시작해 같은 ID가 또 나오면 "~2", "~3"을 붙인다
	 * (R 안에서 유일해야 함, uq_submission_requirements_set_item). 목록·항목 순서대로 부르면 근거 연결과 같은 ID가 나온다.
	 */
	static String submissionItemId(Map<String, Integer> seen, String heading, String no) {
		String base = heading + "#" + no;
		int n = seen.merge(base, 1, Integer::sum);
		return n == 1 ? base : base + "~" + n;
	}

	static List<Map<String, Object>> submissionRequirements(JsonNode response) {
		List<Map<String, Object>> rows = new ArrayList<>();
		Map<String, Integer> seen = new HashMap<>();
		for (JsonNode list : response.path("submissionDocuments").path("lists")) {
			String heading = list.path("headingBlockId").asString();
			String phase = "BID_SUBMISSION".equals(list.path("context").asString()) ? "BID" : list.path("context").asString();
			for (JsonNode i : list.path("items")) {
				String no = i.path("no").asString();
				String requiredness = requiredness(i);
				String itemId = submissionItemId(seen, heading, no);
				Map<String, Object> row = new LinkedHashMap<>();
				row.put("id", IdGenerator.newId());
				row.put("item_id", itemId);
				row.put("title", i.path("text").asString());
				row.put("description", null);
				row.put("is_required", "MANDATORY".equals(requiredness) || "CONDITIONAL".equals(requiredness));
				row.put("requiredness", requiredness);
				row.put("required_condition", "CONDITIONAL".equals(requiredness) || "OPTIONAL".equals(requiredness)
					? blankToNull(str(i, "requiredCondition")) : null);
				row.put("submission_phase", phase);
				row.put("canonical_path", "/submissionDocuments/" + itemId.replace('#', '/'));
				rows.add(row);
			}
		}
		return rows;
	}

	/** 허용값이 아니거나 CONDITIONAL인데 조건이 비면 UNKNOWN(검수 필요). */
	private static String requiredness(JsonNode item) {
		String value = item.path("requiredness").isString() ? item.path("requiredness").asString() : "UNKNOWN";
		if (!REQUIREDNESS.contains(value)) {
			return "UNKNOWN";
		}
		if ("CONDITIONAL".equals(value) && blankToNull(str(item, "requiredCondition")) == null) {
			return "UNKNOWN";
		}
		return value;
	}

	static String replaceControlChars(String value) {
		if (value == null) {
			return null;
		}
		// 줄 끝 먼저(제어문자뿐인 들여쓴 줄은 공백까지 지운다), 다음 줄 처음(들여쓰기 유지), 마지막으로 줄 안
		String trailingRemoved = TRAILING_CONTROL_CHARS.matcher(value).replaceAll("");
		String leadingRemoved = LEADING_CONTROL_CHARS.matcher(trailingRemoved).replaceAll("$1");
		return CONTROL_CHARS.matcher(leadingRemoved).replaceAll(" ");
	}

	/** 문장이 끝났다고 보는 끝 글자: 마침표·물음표·느낌표·쌍점·쌍반점과 서술형 종결("~다", "~함", "~음", "~임", "~것", "~됨").
	 * "~요"는 "필요"·"중요"처럼 낱말 끝에도 흔해서 넣지 않는다. */
	private static final Pattern SENTENCE_END = Pattern.compile("(?:[.。!?！？:：;；]|[다함음임것됨])$");
	/** 새 항목으로 시작하는 줄: 글머리표, "1." "1)" "(1)"(점 뒤에 숫자가 오면 "3.5억"처럼 수라 제외) "가." "가)" "(가)"(가~하 열네 글자), 원문자, 로마 숫자, 대괄호 머리. */
	private static final Pattern NEW_ITEM = Pattern.compile(
		"^(?:[-*•·◦▪▫□■○●◎◇◆※▶►ㆍ]|\\(?\\d{1,3}(?:\\)|\\.(?![0-9]))|\\(?[가나다라마바사아자차카타파하][.)]|[①-⑳㉠-㉭㉮-㉻]|[ⅰ-ⅹⅠ-Ⅹ][.)]?|[\\[［【<〈])");

	/**
	 * 과업명 맨 앞의 글머리 기호(원문 "○ 작업장소 협의 시…"의 "○" 등)와 뒤 공백. 과업명에서만 떼고 설명(원문)은 그대로 둔다.
	 * "1." "가." 같은 번호는 순서 정보라 남긴다.
	 */
	private static final Pattern LEADING_BULLET = Pattern.compile("^[○●◎◇◆□■▣▪▫◦•·ㆍ※▶►▷▸*\\-]+\\s*");
	/** 줄바꿈이 쪽 너비 때문에 생긴 것으로 볼 최소 줄 길이. 이보다 짧은 줄("1. 시스템 구축" 같은 제목 줄)은 거기서 끝난 것으로 본다. */
	private static final int WRAPPED_LINE_MIN = 30;

	/**
	 * 과업명: 원문 첫 줄. HWP는 한 문장이 여러 줄로 나뉘어 첫 줄만 쓰면 "…관련", "…입찰자는"처럼 문장 중간에서 끊긴다(11-16 화면).
	 * 방금 붙인 줄이 길고({@value #WRAPPED_LINE_MIN}자 이상, 쪽 너비로 꺾인 줄) 문장 끝으로 끝나지 않았으면, 다음 줄이 빈 줄이나
	 * 새 항목(글머리·번호)이 아닐 때까지 공백 하나로 이어 붙인다. 짧은 제목 줄은 이어 붙이지 않는다. 200자에서 자른다.
	 */
	static String title(String text, String fallback) {
		List<String> lines = text == null ? List.of() : text.strip().lines().map(String::strip).toList();
		String title = lines.isEmpty() ? "" : LEADING_BULLET.matcher(lines.getFirst()).replaceFirst("");
		if (title.isEmpty()) {
			return fallback;
		}
		StringBuilder joined = new StringBuilder(title);
		String last = title;
		for (int i = 1; i < lines.size() && joined.length() < TITLE_MAX && last.length() >= WRAPPED_LINE_MIN
			&& !SENTENCE_END.matcher(last).find(); i++) {
			String next = lines.get(i);
			if (next.isEmpty() || NEW_ITEM.matcher(next).find()) {
				break;
			}
			joined.append(' ').append(next);
			last = next;
		}
		return joined.length() > TITLE_MAX ? joined.substring(0, TITLE_MAX) : joined.toString();
	}

	private static String str(JsonNode node, String field) {
		JsonNode value = node.path(field);
		return value.isString() ? value.asString() : null;
	}

	private static String blankToNull(String value) {
		return value == null || value.isBlank() ? null : value;
	}
}

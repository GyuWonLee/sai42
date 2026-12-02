package a509.sai42.notice.fixedinput;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 010 자격 조건의 비교 규격(BE3 11-11: 포트 {@code EligibilityRule}에 넣을 칸). 010 {@code predicate_json.comparison}과
 * {@code required_value_json}을 AI v2 계약 그대로 푼다. 값을 고치거나 단위를 바꾸지 않는다(판정 가능 여부는 BE3 판정기가 정한다).
 *
 * <ul>
 *   <li>{@code subject}·{@code operator}·{@code unit}·{@code target}: comparison의 원값(없으면 null).</li>
 *   <li>{@code referenceTime}: comparison의 값, 없으면 노드 수준({@code predicate_json.referenceTime}) 값.</li>
 *   <li>{@code requiredValue}: {@code required_value_json} 원문 JSON(숫자·문자열·배열·객체, 없으면 null). 숫자만 쓰는지는 BE3가 정한다.</li>
 * </ul>
 * 비교 칸이 없는 조건(LOGICAL 노드, comparison null)은 {@link #NONE}.
 */
public record RuleComparison(String subject, String operator, String unit, String referenceTime, String target,
							 JsonNode requiredValue) {

	public static final RuleComparison NONE = new RuleComparison(null, null, null, null, null, null);

	public boolean present() {
		return subject != null || operator != null;
	}

	/**
	 * @param predicateJson     010 predicate_json 원문(null 가능)
	 * @param requiredValueJson 010 required_value_json 원문(null 가능)
	 */
	public static RuleComparison of(String predicateJson, String requiredValueJson, JsonMapper json) {
		JsonNode predicate = predicateJson == null ? null : json.readTree(predicateJson);
		JsonNode comparison = predicate == null ? null : predicate.get("comparison");
		JsonNode required = requiredValueJson == null ? null : json.readTree(requiredValueJson);
		if ((comparison == null || !comparison.isObject()) && required == null) {
			return NONE;
		}
		String reference = text(comparison, "referenceTime");
		if (reference == null) {
			reference = text(predicate, "referenceTime");
		}
		return new RuleComparison(text(comparison, "subject"), text(comparison, "operator"), text(comparison, "unit"),
			reference, text(comparison, "target"), required == null || required.isNull() ? null : required);
	}

	private static String text(JsonNode node, String field) {
		if (node == null || !node.isObject()) {
			return null;
		}
		JsonNode value = node.get(field);
		return value == null || !value.isString() ? null : value.asString();
	}
}

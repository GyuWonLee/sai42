package a509.sai42.company.document.confirmation;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Set;

import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.profile.supplement.DocumentReviewSupplements;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * AI 후보 값(필드 이름 → 값)을 직접 보완(6.11)과 같은 형식의 프로필 항목·범위·값으로 바꾼다. 값이 없는 필드는 넣지 않는다.
 * 형식 검사는 6.11 검사(DocumentReviewSupplements.prepare)가 하고, 6.11이 보지 않는 날짜(계약일·발급일)만 여기서 본다.
 * <ul>
 *   <li>실적 → project: 제목·발주처·기간, 금액은 전체 금액(TOTAL_CONTRACT)을 쓰고 없으면 지분 금액(COMPANY_SHARE). 둘 다 있으면
 *       지분 금액은 shareAmount로 보관. 지분율·참여 역할·계약일·수행 상태·계약자명은 그대로 보관</li>
 *   <li>인증 → certifications: 범위 {certType(회원 선택), certNo(없으면 서버가 itemKey)}, 값 {name, issuer, issueDate,
 *       validFrom, validUntil, holderName}</li>
 * </ul>
 */
final class CandidateValues {

	static final String PROJECT = "PROJECT";
	static final String CERTIFICATION = "CERTIFICATION";

	/** 후보 종류별 AI 필드 이름(고친 값으로 보낼 수 있는 이름) */
	static final Map<String, Set<String>> FIELDS = Map.of(
		PROJECT, Set.of("projectName", "client", "contractorName", "contractDate", "periodStart", "periodEnd",
			"totalAmount", "shareAmount", "shareRate", "partyRole", "performanceStatus", "completedDate"),
		CERTIFICATION, Set.of("certificationName", "certificationNo", "issuer", "holderName", "issueDate", "validFrom",
			"validUntil", "noExpiry"));

	/**
	 * AI 수행 상태(performanceStatus) → 판정용 완료 상태(6.11 completionStatus, 010 판정). 계약만 확인된 CONTRACTED는
	 * 진행 중으로 바꾸지 않고 넣지 않는다.
	 */
	private static final Map<String, String> COMPLETION_STATUS = Map.of(
		"COMPLETED", "COMPLETED", "IN_PROGRESS", "IN_PROGRESS");

	private static final List<String> CHECKED_DATES = List.of("contractDate", "issueDate");
	private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

	private CandidateValues() {
	}

	/** 6.11 검사가 보지 않는 날짜(계약일·발급일) 중 형식이 틀린 필드 이름. */
	static List<String> badDates(Map<String, JsonNode> values) {
		return CHECKED_DATES.stream().filter(name -> !validDate(values.get(name))).toList();
	}

	/**
	 * @param values   AI 필드 이름 → 값(고친 값 반영). 값이 없으면 JSON null이거나 빠져 있다
	 * @param certType 인증 종류(인증만). 없으면 null(6.11 검사에서 422)
	 */
	static Input toProfile(String type, Map<String, JsonNode> values, String certType) {
		ObjectNode scope = NODES.objectNode();
		ObjectNode value = NODES.objectNode();
		if (PROJECT.equals(type)) {
			copy(values, value, "projectName", "title");
			keep(values, value, "client", "periodStart", "periodEnd");
			JsonNode total = present(values.get("totalAmount"));
			JsonNode share = present(values.get("shareAmount"));
			if (total != null || share != null) {
				value.set("amount", total != null ? total : share);
				value.put("currency", "KRW");
				value.put("amountScope", total != null ? "TOTAL_CONTRACT" : "COMPANY_SHARE");
			}
			if (total != null && share != null) {
				value.set("shareAmount", share);
			}
			keep(values, value, "shareRate", "partyRole", "contractDate", "performanceStatus", "contractorName");
			completion(values, value);
			return new Input(DocumentReviewSupplements.PROJECT, scope, value);
		}
		if (certType != null) {
			scope.put("certType", certType);
		}
		copy(values, scope, "certificationNo", "certNo");
		copy(values, value, "certificationName", "name");
		keep(values, value, "issuer", "issueDate", "validFrom", "validUntil", "holderName");
		// 원문에 무기한이 명시된 경우만 표시한다. 마지막 날과 함께면 6.11 검사가 입력 충돌(422)로 거절한다
		JsonNode noExpiry = present(values.get("noExpiry"));
		if (noExpiry != null && noExpiry.isBoolean() && noExpiry.booleanValue()) {
			value.put("noExpiry", true);
		}
		return new Input(ProfileFields.CERTIFICATIONS, scope, value);
	}

	/**
	 * 완료 상태와 완료일(010 판정). 원래 수행 상태(performanceStatus)는 근거로 그대로 두고, 정해 둔 값만 completionStatus로
	 * 옮긴다. 완료일은 완료일 때만 넣는다(완료가 아닌데 넣으면 6.11 검사에서 확인 전체가 거절된다).
	 */
	private static void completion(Map<String, JsonNode> values, ObjectNode value) {
		JsonNode performance = present(values.get("performanceStatus"));
		String status = performance == null || !performance.isString() ? null
			: COMPLETION_STATUS.get(performance.asString());
		if (status == null) {
			return;
		}
		value.put("completionStatus", status);
		if ("COMPLETED".equals(status)) {
			copy(values, value, "completedDate", "completedDate");
		}
	}

	// 같은 이름으로 옮긴다
	private static void keep(Map<String, JsonNode> values, ObjectNode target, String... names) {
		for (String name : names) {
			copy(values, target, name, name);
		}
	}

	private static void copy(Map<String, JsonNode> values, ObjectNode target, String from, String to) {
		JsonNode node = present(values.get(from));
		if (node != null) {
			target.set(to, node);
		}
	}

	// 빈 값(null·빈 글자)은 없는 것으로 본다
	private static JsonNode present(JsonNode node) {
		if (node == null || node.isNull() || node.isMissingNode() || node.isString() && node.asString().isBlank()) {
			return null;
		}
		return node;
	}

	private static boolean validDate(JsonNode node) {
		JsonNode date = present(node);
		if (date == null) {
			return true;
		}
		try {
			LocalDate.parse(date.asString());
			return date.isString();
		} catch (DateTimeParseException e) {
			return false;
		}
	}

	/** 프로필 항목·범위·값(6.11 형식). */
	record Input(String field, JsonNode scope, JsonNode value) {
	}
}

package a509.sai42.company.profile.supplement;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.response.ErrorBody.FieldErrorDetail;
import a509.sai42.company.api.PerformanceRecord;
import a509.sai42.company.api.PerformanceRecord.CompletionStatus;
import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.profile.ProfileFinalizer;
import a509.sai42.company.profile.SidoNames;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 직접 보완(6.11)으로 입력할 수 있는 항목과 범위·값 형식(항목 사전 v3).
 * 관심 분야(058 경로)와 사업자번호(가입값)는 입력하지 않는다. 형식만 보고 값의 사실 여부는 보지 않는다.
 * <ul>
 *   <li>번호가 없는 면허·인증은 범위에 {@value #ITEM_KEY}(항목 ID)를 넣어 서로 구분한다(같은 범위로 덮어쓰지 않음)</li>
 *   <li>지점({@code branchKey})과 수행 이력·특허({@value #ITEM_KEY})는 서버가 항목 ID로 범위를 만든다. 수정해도 유지된다</li>
 * </ul>
 */
final class SupplementFields {

	/** 서버가 항목 ID로 채우는 범위 키. */
	static final String ITEM_KEY = "itemKey";
	static final String PROJECT = "project";
	static final String SELF_REPORTED = "SELF_REPORTED";

	private static final Set<String> CONSOLIDATION = Set.of("CFS", "OFS", "UNKNOWN");
	private static final Set<String> COMPANY_SIZE = Set.of("LARGE", "MIDDLE_STANDING", "SMALL_MEDIUM", "SMALL", "MICRO",
		"UNKNOWN");
	private static final Set<String> GRADE = Set.of("SPECIAL", "ADVANCED", "INTERMEDIATE", "BEGINNER", "UNKNOWN");
	private static final Set<String> LICENSE_TYPE = Set.of("SW_BUSINESS", "INFO_COMM_CONSTRUCTION", "ENGINEERING",
		"OTHER");
	private static final Set<String> CERT_TYPE = Set.of("SME_CONFIRMATION", "DIRECT_PRODUCTION", "VENTURE", "INNOBIZ",
		"MAINBIZ", "WOMEN_OWNED", "DISABLED_OWNED", "SOCIAL_ENTERPRISE", "RESEARCH_INSTITUTE", "ISO_9001",
		"ISO_27001", "ISMS", "ISMS_P", "GS", "CC", "OTHER");
	private static final Set<String> BUSINESS_STATUS = Set.of("ACTIVE", "SUSPENDED", "CLOSED", "UNKNOWN");
	// 결손이 날 수 있는 재무 항목(음수는 결측·오류로 보정하지 않음)
	private static final Set<String> SIGNED_MONEY = Set.of(ProfileFields.TOTAL_EQUITY, ProfileFields.OPERATING_INCOME,
		ProfileFields.NET_INCOME);
	private static final List<String> FINANCIAL_SCOPE = List.of("fiscalYear", "consolidation");

	private static final Map<String, Rule> RULES = rules();

	private SupplementFields() {
	}

	/**
	 * 항목·범위·값을 검사하고 저장할 범위·값을 만든다. 틀리면 422 VALIDATION_ERROR(어느 칸인지 fieldErrors).
	 *
	 * @param category 보내지 않으면 null(서버가 항목으로 정한다). 보냈으면 항목의 분류와 같아야 한다
	 * @param itemId   새 항목 ID(서버가 만드는 범위 키에 쓴다)
	 */
	static Normalized validate(String field, String category, JsonNode scope, JsonNode value, UUID itemId) {
		Errors errors = new Errors();
		Rule rule = field == null ? null : RULES.get(field);
		if (rule == null) {
			errors.add("field", "직접 입력할 수 없는 항목입니다.");
			throw errors.exception();
		}
		if (category != null && !category.equals(rule.category())) {
			errors.add("category", "항목 " + field + "의 분류는 " + rule.category() + "입니다.");
		}
		Map<String, Object> normalizedScope = scope(rule, scope, itemId, errors);
		if (value == null || value.isNull() || value.isMissingNode()) {
			errors.add("value", "값을 입력해 주세요.");
		} else {
			rule.value().accept(new ValueCheck(field, errors), value);
		}
		if (errors.any()) {
			throw errors.exception();
		}
		return new Normalized(normalizedScope, normalizeValue(field, value));
	}

	/**
	 * 수정할 값만 검사한다(범위는 처음 입력 그대로). 틀리면 422 VALIDATION_ERROR.
	 *
	 * @return 저장할 값
	 */
	static JsonNode validateValue(String field, JsonNode value) {
		Errors errors = new Errors();
		if (value == null || value.isNull() || value.isMissingNode()) {
			errors.add("value", "값을 입력해 주세요.");
		} else {
			RULES.get(field).value().accept(new ValueCheck(field, errors), value);
		}
		if (errors.any()) {
			throw errors.exception();
		}
		return normalizeValue(field, value);
	}

	static String categoryOf(String field) {
		return RULES.get(field).category();
	}

	private static Map<String, Object> scope(Rule rule, JsonNode scope, UUID itemId, Errors errors) {
		Map<String, Object> result = new LinkedHashMap<>();
		JsonNode given = scope == null || scope.isNull() || scope.isMissingNode() ? null : scope;
		if (given != null && !given.isObject()) {
			errors.add("scope", "범위는 객체여야 합니다.");
			return result;
		}
		if (given != null) {
			for (String key : given.propertyNames()) {
				if (!rule.scopeKeys().contains(key) && !key.equals(rule.identityKey())) {
					errors.add("scope." + key, "이 항목에 쓸 수 없는 범위입니다.");
				}
			}
		}
		for (String key : rule.scopeKeys()) {
			JsonNode node = given == null ? null : given.get(key);
			Object scopeValue = scopeValue(key, node, errors);
			if (scopeValue != null) {
				result.put(key, scopeValue);
			}
		}
		if (rule.identityKey() != null) {
			JsonNode number = given == null ? null : given.get(rule.identityKey());
			if (number != null && number.isString() && !number.asString().isBlank()) {
				result.put(rule.identityKey(), number.asString().strip());
			} else {
				// 번호가 없으면 항목 ID로 구분한다(대체 식별자)
				result.put(ITEM_KEY, itemId.toString());
			}
		}
		if (rule.issuedKey() != null) {
			result.put(rule.issuedKey(), itemId.toString());
		}
		return result;
	}

	private static Object scopeValue(String key, JsonNode node, Errors errors) {
		String path = "scope." + key;
		if (node == null || node.isNull()) {
			errors.add(path, "범위 " + key + "를 입력해 주세요.");
			return null;
		}
		switch (key) {
			case "fiscalYear" -> {
				if (!node.isIntegralNumber() || node.asInt() < 1900 || node.asInt() > 2100) {
					errors.add(path, "회계연도는 1900~2100 정수입니다.");
					return null;
				}
				return node.asInt();
			}
			case "consolidation" -> {
				return oneOf(node, CONSOLIDATION, path, errors);
			}
			case "grade" -> {
				return oneOf(node, GRADE, path, errors);
			}
			case "licenseType" -> {
				return oneOf(node, LICENSE_TYPE, path, errors);
			}
			case "certType" -> {
				return oneOf(node, CERT_TYPE, path, errors);
			}
			case "month" -> {
				try {
					return YearMonth.parse(node.asString()).toString();
				} catch (DateTimeParseException e) {
					errors.add(path, "월은 YYYY-MM 형식입니다.");
					return null;
				}
			}
			default -> {
				if (!node.isString() || node.asString().isBlank()) {
					errors.add(path, "범위 " + key + "를 입력해 주세요.");
					return null;
				}
				return node.asString().strip();
			}
		}
	}

	private static String oneOf(JsonNode node, Set<String> allowed, String path, Errors errors) {
		if (!node.isString() || !allowed.contains(node.asString())) {
			errors.add(path, "허용 값: " + String.join(", ", allowed.stream().sorted().toList()));
			return null;
		}
		return node.asString();
	}

	// 직접 입력한 직원 수는 기준을 회원 입력으로 고정한다(나라장터 등록 인원과 구분)
	// 시·도 이름은 정식 명칭으로 저장한다. 지점이 시·도를 안 보냈으면 주소 첫 단어로 채우고, 모르면 비워 둔다
	private static JsonNode normalizeValue(String field, JsonNode value) {
		if (ProfileFields.EMPLOYEE_COUNT.equals(field) && value.isObject()) {
			ObjectNode copy = ((ObjectNode)value).deepCopy();
			copy.put("basis", SELF_REPORTED);
			return copy;
		}
		if ((ProfileFields.HEADQUARTERS_REGION.equals(field) || ProfileFields.BRANCH_REGIONS.equals(field))
			&& value.isObject()) {
			JsonNode name = value.get("sidoName");
			var sido = name != null && name.isString() ? SidoNames.normalize(name.asString())
				: SidoNames.fromAddress(value.path("address").asString(null));
			if (sido.isPresent()) {
				ObjectNode copy = ((ObjectNode)value).deepCopy();
				copy.put("sidoName", sido.get());
				return copy;
			}
		}
		return value;
	}

	private static Map<String, Rule> rules() {
		Map<String, Rule> rules = new LinkedHashMap<>();
		// 기본 정보
		for (String field : List.of(ProfileFields.COMPANY_NAME, ProfileFields.ENGLISH_NAME,
			ProfileFields.REPRESENTATIVE_NAME, ProfileFields.HOMEPAGE_URL)) {
			rules.put(field, Rule.of("BASIC", ValueCheck::text));
		}
		rules.put(ProfileFields.ESTABLISHED_DATE, Rule.of("BASIC", ValueCheck::date));
		rules.put(ProfileFields.CORPORATE_REGISTRATION_NO, Rule.of("BASIC", (check, value) -> check.digits(value, 13)));
		rules.put(ProfileFields.BUSINESS_STATUS, Rule.of("BASIC", (check, value) -> check.oneOf(value, BUSINESS_STATUS)));
		for (String field : List.of(ProfileFields.LISTING_STATUS, ProfileFields.TAX_TYPE,
			ProfileFields.BUSINESS_DIVISION, ProfileFields.MANUFACTURING_DIVISION)) {
			rules.put(field, Rule.of("BASIC", ValueCheck::codeName));
		}
		rules.put(ProfileFields.BUSINESS_STATUS_DETAIL, Rule.of("BASIC", ValueCheck::object));
		rules.put(ProfileFields.HEADQUARTERS_REGION, Rule.of("BASIC", ValueCheck::headquartersRegion));
		rules.put(ProfileFields.HEADQUARTERS_ADDRESS, Rule.of("BASIC", (check, value) -> check.required(value, "address")));
		rules.put(ProfileFields.BRANCH_REGIONS, new Rule("BASIC", List.of(), null, "branchKey",
			ValueCheck::branchRegion));
		// 규모
		rules.put(ProfileFields.COMPANY_SIZE, Rule.of("SCALE", (check, value) -> check.oneOf(value, COMPANY_SIZE)));
		rules.put(ProfileFields.EMPLOYEE_COUNT, Rule.of("SCALE", (check, value) -> check.count(value, "count")));
		rules.put(ProfileFields.NPS_SUBSCRIBER_COUNT, new Rule("SCALE", List.of("month"), null, null,
			ValueCheck::count));
		// 등록
		rules.put(ProfileFields.INDUSTRY_CODES, Rule.of("REGISTRATION", ValueCheck::industryCodes));
		rules.put(ProfileFields.LICENSES, new Rule("REGISTRATION", List.of("licenseType"), "registrationNo", null,
			ValueCheck::validity));
		rules.put(ProfileFields.PROCUREMENT_REGISTRATION, Rule.of("REGISTRATION",
			(check, value) -> check.bool(value, "registered")));
		rules.put(ProfileFields.SUPPLY_PRODUCTS, Rule.of("REGISTRATION", (check, value) -> check.list(value, "name")));
		rules.put(ProfileFields.SANCTION_STATUS, Rule.of("REGISTRATION", (check, value) -> check.bool(value, "sanctioned")));
		// 인증·특허
		rules.put(ProfileFields.CERTIFICATIONS, new Rule("CERTIFICATION", List.of("certType"), "certNo", null,
			ValueCheck::certification));
		// 회원 입력 특허는 입력마다 별도 항목(itemKey)이다. KIPRIS 확인 목록(빈 범위)과 섞지 않는다
		rules.put(ProfileFields.PATENTS, new Rule("CERTIFICATION", List.of(), null, ITEM_KEY,
			(check, value) -> check.list(value, "applicationNo")));
		// 재무
		for (String field : List.of(ProfileFields.ANNUAL_REVENUE, ProfileFields.CAPITAL_AMOUNT,
			ProfileFields.TOTAL_ASSETS, ProfileFields.TOTAL_LIABILITIES, ProfileFields.TOTAL_EQUITY,
			ProfileFields.OPERATING_INCOME, ProfileFields.NET_INCOME)) {
			rules.put(field, new Rule("FINANCIAL", FINANCIAL_SCOPE, null, null, ValueCheck::money));
		}
		rules.put(ProfileFields.CREDIT_RATING, new Rule("FINANCIAL", List.of("agency"), null, null,
			(check, value) -> check.required(value, "grade")));
		// 인력
		rules.put(ProfileFields.SW_ENGINEER_COUNT, new Rule("WORKFORCE", List.of("grade"), null, null,
			ValueCheck::count));
		rules.put(ProfileFields.QUALIFIED_STAFF_COUNT, new Rule("WORKFORCE", List.of("qualification"), null, null,
			ValueCheck::count));
		// 수행 이력(실적 목록 반영은 조회 쪽)
		rules.put(PROJECT, new Rule("PROJECT_HISTORY", List.of(), null, ITEM_KEY, ValueCheck::project));
		return Map.copyOf(rules);
	}

	/**
	 * @param scopeKeys   회원이 넣어야 하는 범위 키
	 * @param identityKey 있으면 쓰고 없으면 {@value #ITEM_KEY}로 대신하는 번호 키(면허·인증 번호)
	 * @param issuedKey   서버가 항목 ID로 채우는 범위 키
	 */
	private record Rule(String category, List<String> scopeKeys, String identityKey, String issuedKey,
						BiConsumer<ValueCheck, JsonNode> value) {

		static Rule of(String category, BiConsumer<ValueCheck, JsonNode> value) {
			return new Rule(category, List.of(), null, null, value);
		}
	}

	/**
	 * @param scope 저장할 범위(서버가 만든 키 포함)
	 * @param value 저장할 값
	 */
	record Normalized(Map<String, Object> scope, JsonNode value) {
	}

	private static final class Errors {

		private final List<FieldErrorDetail> details = new ArrayList<>();

		void add(String field, String reason) {
			details.add(new FieldErrorDetail(field, reason));
		}

		boolean any() {
			return !details.isEmpty();
		}

		BusinessException exception() {
			return new BusinessException(CommonErrorCode.VALIDATION_ERROR, CommonErrorCode.VALIDATION_ERROR.message(),
				details);
		}
	}

	// 값 형식 검사. 칸 이름은 value 또는 value.{키}
	private record ValueCheck(String field, Errors errors) {

		void text(JsonNode value) {
			if (!value.isString() || value.asString().isBlank()) {
				errors.add("value", "글자를 입력해 주세요.");
			}
		}

		void date(JsonNode value) {
			if (!isDate(value)) {
				errors.add("value", "날짜는 YYYY-MM-DD 형식입니다.");
			}
		}

		void digits(JsonNode value, int length) {
			if (!value.isString() || !value.asString().matches("\\d{" + length + "}")) {
				errors.add("value", "숫자 " + length + "자리입니다.");
			}
		}

		void oneOf(JsonNode value, Set<String> allowed) {
			if (!value.isString() || !allowed.contains(value.asString())) {
				errors.add("value", "허용 값: " + String.join(", ", allowed.stream().sorted().toList()));
			}
		}

		void codeName(JsonNode value) {
			if (!value.isObject() || !hasText(value, "code") && !hasText(value, "name")) {
				errors.add("value", "code나 name을 입력해 주세요.");
			}
		}

		void object(JsonNode value) {
			if (!value.isObject()) {
				errors.add("value", "객체여야 합니다.");
			}
		}

		void required(JsonNode value, String key) {
			if (!value.isObject() || !hasText(value, key)) {
				errors.add("value." + key, key + "를 입력해 주세요.");
			}
		}

		void bool(JsonNode value, String key) {
			if (!value.isObject() || !value.path(key).isBoolean()) {
				errors.add("value." + key, "true 또는 false입니다.");
			}
		}

		void count(JsonNode value) {
			if (!value.isIntegralNumber() || value.asLong() < 0) {
				errors.add("value", "0 이상 정수입니다.");
			}
		}

		void count(JsonNode value, String key) {
			JsonNode count = value.path(key);
			if (!value.isObject() || !count.isIntegralNumber() || count.asLong() < 0) {
				errors.add("value." + key, "0 이상 정수입니다.");
			}
		}

		// 본사 지역: 시·도는 정식 명칭·옛 이름·줄임말만(저장은 정식 명칭, normalizeValue)
		void headquartersRegion(JsonNode value) {
			required(value, "sidoName");
			if (hasText(value, "sidoName")) {
				sidoName(value.get("sidoName"));
			}
		}

		// 지점: 주소 필수. 시·도는 보냈을 때만 검사하고, 안 보내면 주소로 채운다(normalizeValue)
		void branchRegion(JsonNode value) {
			required(value, "address");
			JsonNode name = value.path("sidoName");
			if (!name.isMissingNode() && !name.isNull()) {
				sidoName(name);
			}
		}

		private void sidoName(JsonNode name) {
			if (!name.isString() || SidoNames.normalize(name.asString()).isEmpty()) {
				errors.add("value.sidoName", "시·도 이름을 확인해 주세요(예: 서울특별시, 경기도).");
			}
		}

		// 업종 코드: 나라장터 업종 코드 숫자 4자리(공고 허용 업종 "이름/4615"와 글자 그대로 비교한다)
		void industryCodes(JsonNode value) {
			list(value, "code");
			if (!value.isArray()) {
				return;
			}
			for (int i = 0; i < value.size(); i++) {
				JsonNode code = value.get(i).path("code");
				if (code.isString() && !code.asString().isBlank() && !code.asString().matches("\\d{4}")) {
					errors.add("value[" + i + "].code", "나라장터 업종 코드 숫자 4자리입니다.");
				}
			}
		}

		void list(JsonNode value, String key) {
			if (!value.isArray() || value.isEmpty()) {
				errors.add("value", "목록을 하나 이상 입력해 주세요.");
				return;
			}
			for (int i = 0; i < value.size(); i++) {
				if (!hasText(value.get(i), key)) {
					errors.add("value[" + i + "]." + key, key + "를 입력해 주세요.");
				}
			}
		}

		void money(JsonNode value) {
			if (!value.isObject()) {
				errors.add("value", "{amount, currency} 객체입니다.");
				return;
			}
			JsonNode amount = value.path("amount");
			if (!amount.isIntegralNumber()) {
				errors.add("value.amount", "원 단위 정수입니다.");
			} else if (amount.asLong() < 0 && !SIGNED_MONEY.contains(field)) {
				errors.add("value.amount", "음수일 수 없습니다.");
			}
			currency(value);
			optionalDate(value, "periodStart");
			optionalDate(value, "periodEnd");
		}

		// 면허·인증: 유효 기간이 있으면 날짜 형식
		void validity(JsonNode value) {
			object(value);
			optionalDate(value, "validFrom");
			optionalDate(value, "validUntil");
		}

		// 인증: 유효 기간 + 무기한 표시(noExpiry, 010 판정). 무기한이면 마지막 날을 함께 넣을 수 없다(입력 충돌)
		void certification(JsonNode value) {
			validity(value);
			// 발급일: 시작일이 없을 때 `analysis` 모듈이 대체 근거로 본다
			optionalDate(value, "issueDate");
			JsonNode noExpiry = value.path("noExpiry");
			if (noExpiry.isMissingNode() || noExpiry.isNull()) {
				return;
			}
			if (!noExpiry.isBoolean()) {
				errors.add("value.noExpiry", "true 또는 false입니다.");
			} else if (noExpiry.booleanValue() && !value.path("validUntil").isMissingNode()
				&& !value.path("validUntil").isNull()) {
				errors.add("value.noExpiry", "무기한 인증에는 유효기간 마지막 날을 넣을 수 없습니다.");
			}
		}

		void project(JsonNode value) {
			required(value, "title");
			JsonNode type = value.path("projectType");
			if (!type.isMissingNode() && !type.isNull()) {
				SupplementFields.oneOf(type, ProfileFinalizer.MEMBER_PROJECT_TYPES.keySet(), "value.projectType", errors);
			}
			JsonNode share = value.path("shareRate");
			if (!share.isMissingNode() && !share.isNull()
				&& (!share.isNumber() || !PerformanceRecord.validShareRate(share.decimalValue()))) {
				errors.add("value.shareRate", "지분율은 0~100(%), 소수 6자리까지입니다.");
			}
			JsonNode amount = value.path("amount");
			if (!amount.isMissingNode() && !amount.isNull()) {
				if (!amount.isIntegralNumber() || amount.asLong() < 0) {
					errors.add("value.amount", "0 이상 원 단위 정수입니다.");
				}
				currency(value);
			}
			optionalDate(value, "periodStart");
			optionalDate(value, "periodEnd");
			optionalDate(value, "contractDate");
			completion(value);
		}

		// 완료 상태·완료일(010 완료 기준 판정). 완료일은 완료(COMPLETED)일 때만, 시작일보다 앞설 수 없다
		private void completion(JsonNode value) {
			JsonNode status = value.path("completionStatus");
			if (!status.isMissingNode() && !status.isNull()) {
				SupplementFields.oneOf(status, ProfileFinalizer.MEMBER_COMPLETION_STATUSES.keySet(),
					"value.completionStatus", errors);
			}
			JsonNode completed = value.path("completedDate");
			if (completed.isMissingNode() || completed.isNull()) {
				return;
			}
			if (!isDate(completed)) {
				errors.add("value.completedDate", "날짜는 YYYY-MM-DD 형식입니다.");
			} else if (ProfileFinalizer.MEMBER_COMPLETION_STATUSES.get(status.asString("")) != CompletionStatus.COMPLETED) {
				errors.add("value.completedDate", "완료일은 완료 상태(COMPLETED)일 때만 넣을 수 있습니다.");
			} else if (isDate(value.path("periodStart"))
				&& LocalDate.parse(completed.asString()).isBefore(LocalDate.parse(value.path("periodStart").asString()))) {
				errors.add("value.completedDate", "완료일은 시작일보다 앞설 수 없습니다.");
			}
		}

		private void currency(JsonNode value) {
			if (!"KRW".equals(value.path("currency").asString(null))) {
				errors.add("value.currency", "통화는 KRW입니다.");
			}
		}

		private void optionalDate(JsonNode value, String key) {
			JsonNode node = value.path(key);
			if (!node.isMissingNode() && !node.isNull() && !isDate(node)) {
				errors.add("value." + key, "날짜는 YYYY-MM-DD 형식입니다.");
			}
		}

		private static boolean isDate(JsonNode node) {
			if (!node.isString()) {
				return false;
			}
			try {
				LocalDate.parse(node.asString());
				return true;
			} catch (DateTimeParseException e) {
				return false;
			}
		}

		private static boolean hasText(JsonNode node, String key) {
			JsonNode child = node == null ? null : node.get(key);
			return child != null && child.isString() && !child.asString().isBlank();
		}
	}
}

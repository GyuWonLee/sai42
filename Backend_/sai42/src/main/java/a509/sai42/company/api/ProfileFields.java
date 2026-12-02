package a509.sai42.company.api;

/**
 * 기업 프로필 항목 키(ProfileItem.field). 항목 사전 v2 기준.
 *
 * <p>키 이름은 바꾸지 않고 추가만 한다(호환 유지). API 명세 6.9 응답의 field와 같은 camelCase를 쓴다.
 * 항목별 범위(scope) 키는 아래 상수 주석에 적었다. 값 형식·단위의 확정본은 API 명세 6.9·6.11에 반영한다.
 *
 * <p>1차안 14개 키는 이름을 유지한다. v2에서 값 형식이 바뀐 1차안 키: annualRevenue·licenses(범위별 객체),
 * employeeCount·headquartersRegion(객체). 실제 저장·운영 제공 전에 바뀌어 변환은 없다(이전 형식은 local·test 샘플에만 있었음).
 * v2에서 추가한 11개는 값 형식이 바뀔 수 있다:
 * branchRegions, npsSubscriberCount, capitalAmount, totalAssets, totalLiabilities, totalEquity, creditRating,
 * certifications, patents, swEngineerCount, qualifiedStaffCount. 공개한 키는 지우지 않고, 바꿀 때는 새 키를 더하고 이전 키를
 * 사용 중단으로 표시한다.
 *
 * <p>v3(2026-11-01): 프로필 화면(와이어프레임 회사 정보)에 필요한 키 12개(기본 정보 10, 재무 2)를 추가했다. 기존 키는 바꾸지 않았다.
 * 국민연금 월별 입사·퇴사 인원은 입찰 자격·추천 판정에 쓰이지 않아 넣지 않는다.
 *
 * <p>v4(2026-11-02): 특허를 둘로 나눴다. 빈 범위 {@link #PATENTS}는 회원이 맞음으로 확인한 KIPRIS 특허만(근거로 쓴다),
 * 범위 {itemKey}인 {@link #PATENTS}는 회원이 직접 입력한 특허(검증 전, 연결 회원용만)다.
 * {@link #PATENT_CANDIDATES}는 KIPRIS 이름 일치 후보 중 아직 확인하지 않은 것(근거로 쓰지 않는다). 아님으로 확인한 특허는 둘 다에서 빠진다.
 *
 * <p>v5(2026-11-04): KIPRIS를 특허고객번호(사업자번호로 조회) 기반 등록 특허 조회로 바꿨다. 빈 범위 {@link #PATENTS}는 가장 최근
 * 성공 수집이 받은 등록 특허(공공 출처 확인, 근거로 쓴다)이고 회원 확인을 거치지 않는다. {@link #PATENT_CANDIDATES}는 더 만들지 않는다
 * (v4 이전 확정본에만 있다). 범위 {itemKey}인 {@link #PATENTS}는 그대로다.
 *
 * <p>v6(2026-11-05): {@link #EMPLOYEE_COUNT} 대표값을 회원 입력·국민연금 가입자 수·나라장터 직원 수 중 "지금 숫자가 그 출처에서
 * 처음 나온 날"이 가장 늦은 값으로 고른다(같은 날이면 회원 → 국민연금 → 나라장터). 값의 basis에 NPS_SUBSCRIBER(국민연금)를
 * 더했고 기준일(effectiveDate)은 처음 나온 날이다. {@link #NPS_SUBSCRIBER_COUNT} 월별 값은 그대로 따로 준다.
 */
public final class ProfileFields {

	// 항목 사전 버전. 문서 추출 요청(profileFieldsVersion)에 함께 보낸다
	public static final String VERSION = "2026-11-05.v6";

	// 기본 정보
	public static final String COMPANY_NAME = "companyName";
	public static final String BUSINESS_REGISTRATION_NO = "businessRegistrationNo";
	public static final String BUSINESS_STATUS = "businessStatus";
	public static final String ESTABLISHED_DATE = "establishedDate";
	public static final String HEADQUARTERS_REGION = "headquartersRegion";
	// 범위 {"branchKey"}
	public static final String BRANCH_REGIONS = "branchRegions";

	// 규모
	public static final String COMPANY_SIZE = "companySize";
	// 대표 직원 수 {count, basis}. 회원 입력·국민연금·나라장터 중 처음 나온 날이 가장 늦은 값(v6)
	public static final String EMPLOYEE_COUNT = "employeeCount";
	// 국민연금 월별 가입자 수. 범위 {"month"}
	public static final String NPS_SUBSCRIBER_COUNT = "npsSubscriberCount";

	// 재무. 범위 {"fiscalYear", "consolidation"}
	public static final String ANNUAL_REVENUE = "annualRevenue";
	public static final String CAPITAL_AMOUNT = "capitalAmount";
	public static final String TOTAL_ASSETS = "totalAssets";
	public static final String TOTAL_LIABILITIES = "totalLiabilities";
	public static final String TOTAL_EQUITY = "totalEquity";
	// 범위 {"agency"}
	public static final String CREDIT_RATING = "creditRating";

	// 업종·등록·자격
	public static final String INDUSTRY_CODES = "industryCodes";
	// 신고·등록·면허. 범위 {"licenseType", "registrationNo"}
	public static final String LICENSES = "licenses";
	public static final String PROCUREMENT_REGISTRATION = "procurementRegistration";
	public static final String SUPPLY_PRODUCTS = "supplyProducts";
	public static final String SANCTION_STATUS = "sanctionStatus";

	// 인증·확인서. 범위 {"certType", "certNo"}
	public static final String CERTIFICATIONS = "certifications";
	// 특허. 빈 범위는 KIPRIS 등록 특허(v5부터 특허고객번호 기반, v4는 회원 확인 특허), 범위 {"itemKey"}는 회원 직접 입력(검증 전)
	public static final String PATENTS = "patents";
	/**
	 * 확인 전 특허 후보(KIPRIS 출원인 이름 일치, v4). v5부터 만들지 않으며 v4 이전 확정본을 읽을 때만 나온다.
	 *
	 * @deprecated v5부터 {@link #PATENTS}만 쓴다
	 */
	@Deprecated
	public static final String PATENT_CANDIDATES = "patentCandidates";

	// 인력(직접 입력만). 범위 {"grade"}, {"qualification"}. 자격별 인원은 합산하지 않는다
	public static final String SW_ENGINEER_COUNT = "swEngineerCount";
	public static final String QUALIFIED_STAFF_COUNT = "qualifiedStaffCount";

	/**
	 * 기업이 고른 관심 분야.
	 *
	 * @deprecated 2026-11-01부터 프로필 항목으로 내보내지 않는다. 추천 필터는 현재 관심 분야를 쓰므로
	 *     {@link CompanyInterestQueryService}로 조회하고, 변경은 재분석 요청 trigger INTEREST_INDUSTRIES_CHANGED로 알린다.
	 *     공개한 키라 지우지 않는다.
	 */
	@Deprecated
	public static final String INTEREST_INDUSTRIES = "interestIndustries";

	// v3 기본 정보. 대표자는 원문 그대로(공동대표는 "갑, 을")
	public static final String REPRESENTATIVE_NAME = "representativeName";
	// 법인등록번호 13자리(숫자만)
	public static final String CORPORATE_REGISTRATION_NO = "corporateRegistrationNo";
	// 상장 구분 {"code", "name"}. 금융위 corpRegMrktDcd(P 유가증권, E 기타 등)
	public static final String LISTING_STATUS = "listingStatus";
	public static final String ENGLISH_NAME = "englishName";
	// 본사 상세 주소 {"postalCode", "address", "detail"}. 지역 판정은 headquartersRegion을 쓴다
	public static final String HEADQUARTERS_ADDRESS = "headquartersAddress";
	public static final String HOMEPAGE_URL = "homepageUrl";
	// 과세 유형 {"code", "name"}
	public static final String TAX_TYPE = "taxType";
	// 사업자 상태 상세 {"closedDate", "taxTypeChangedDate", "invoiceAppliedDate", "previousTaxType"}
	public static final String BUSINESS_STATUS_DETAIL = "businessStatusDetail";
	// 나라장터 사업 구분·제조 구분 {"code", "name"}
	public static final String BUSINESS_DIVISION = "businessDivision";
	public static final String MANUFACTURING_DIVISION = "manufacturingDivision";

	// v3 재무(직접 입력·문서 추출). 범위 {"fiscalYear", "consolidation"}
	public static final String OPERATING_INCOME = "operatingIncome";
	public static final String NET_INCOME = "netIncome";

	private ProfileFields() {
	}
}

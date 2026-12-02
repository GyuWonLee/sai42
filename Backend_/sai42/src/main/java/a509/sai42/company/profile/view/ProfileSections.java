package a509.sai42.company.profile.view;

import java.util.List;
import java.util.Set;

import a509.sai42.company.api.ProfileFields;

/**
 * 프로필 조회 화면 섹션(와이어프레임 회사 정보 탭 기준). 섹션마다 항목 순서와, 그 항목을 채우는 공공 출처의
 * 수집 상태 이름(SourceCoverage.source)을 정한다. 여기 없는 키(관심 분야 등)는 조회 응답에 넣지 않는다.
 * 수행 실적은 프로필 항목이 아니라 별도 섹션이다.
 */
enum ProfileSections {

	BASIC(List.of(ProfileFields.COMPANY_NAME, ProfileFields.ENGLISH_NAME, ProfileFields.REPRESENTATIVE_NAME,
		ProfileFields.ESTABLISHED_DATE, ProfileFields.CORPORATE_REGISTRATION_NO, ProfileFields.LISTING_STATUS,
		ProfileFields.COMPANY_SIZE, ProfileFields.HEADQUARTERS_ADDRESS, ProfileFields.HEADQUARTERS_REGION,
		ProfileFields.BRANCH_REGIONS, ProfileFields.HOMEPAGE_URL, ProfileFields.BUSINESS_STATUS,
		ProfileFields.BUSINESS_STATUS_DETAIL, ProfileFields.TAX_TYPE, ProfileFields.BUSINESS_DIVISION,
		ProfileFields.MANUFACTURING_DIVISION), List.of("NTS_BUSINESS_STATUS", "FSC_CORP_OUTLINE", "G2B_VENDOR")),
	WORKFORCE(List.of(ProfileFields.NPS_SUBSCRIBER_COUNT, ProfileFields.EMPLOYEE_COUNT,
		ProfileFields.SW_ENGINEER_COUNT, ProfileFields.QUALIFIED_STAFF_COUNT), List.of("NPS_WORKPLACE", "G2B_VENDOR")),
	PROCUREMENT(List.of(ProfileFields.PROCUREMENT_REGISTRATION, ProfileFields.INDUSTRY_CODES,
		ProfileFields.SUPPLY_PRODUCTS, ProfileFields.SANCTION_STATUS, ProfileFields.LICENSES,
		ProfileFields.CERTIFICATIONS), List.of("G2B_VENDOR", "G2B_SANCTION")),
	FINANCE(List.of(ProfileFields.ANNUAL_REVENUE, ProfileFields.OPERATING_INCOME, ProfileFields.NET_INCOME,
		ProfileFields.TOTAL_ASSETS, ProfileFields.TOTAL_LIABILITIES, ProfileFields.TOTAL_EQUITY,
		ProfileFields.CAPITAL_AMOUNT, ProfileFields.CREDIT_RATING), List.of()),
	// patentCandidates는 v4 이전 확정본을 보여 줄 때만 있다
	PATENTS(List.of(ProfileFields.PATENTS, ProfileFields.PATENT_CANDIDATES), List.of("KIPRIS_PATENT"));

	/**
	 * 공공 출처가 없어 회원 입력(119)·문서 확인(121)으로만 채우는 항목. 값이 없으면 연결 회원에게 NOT_ENTERED로 알리고,
	 * 공개 프로필(관리자 후보)에는 칸 자체를 넣지 않는다.
	 */
	static final Set<String> MEMBER_ONLY = Set.of(ProfileFields.SW_ENGINEER_COUNT,
		ProfileFields.QUALIFIED_STAFF_COUNT, ProfileFields.LICENSES, ProfileFields.CERTIFICATIONS,
		ProfileFields.ANNUAL_REVENUE, ProfileFields.OPERATING_INCOME, ProfileFields.NET_INCOME,
		ProfileFields.TOTAL_ASSETS, ProfileFields.TOTAL_LIABILITIES, ProfileFields.TOTAL_EQUITY,
		ProfileFields.CAPITAL_AMOUNT, ProfileFields.CREDIT_RATING);

	private final List<String> fields;
	private final List<String> sources;

	ProfileSections(List<String> fields, List<String> sources) {
		this.fields = fields;
		this.sources = sources;
	}

	List<String> fields() {
		return fields;
	}

	List<String> sources() {
		return sources;
	}
}

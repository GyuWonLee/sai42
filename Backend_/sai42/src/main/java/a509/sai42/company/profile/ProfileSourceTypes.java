package a509.sai42.company.profile;

import java.util.Map;

/**
 * 프로필 항목의 출처 유형(API 명세 6.9 sourceType). 공공 원천은 041 api_call의 출처·서비스로, 회원 자료는 050 보완 유형으로 정한다.
 */
public final class ProfileSourceTypes {

	public static final String USER_SUPPLEMENT = "USER_SUPPLEMENT";
	public static final String COMPANY_DOCUMENT = "COMPANY_DOCUMENT";

	// 출처(source_system)가 같아도 서비스별로 의미가 다른 경우만 서비스로 나눈다
	private static final Map<String, String> BY_SERVICE = Map.of(
		"UsrInfoService02", "G2B_VENDOR",
		"ScsbidInfoService", "G2B_AWARD",
		"CntrctInfoService", "G2B_CONTRACT");
	private static final Map<String, String> BY_SOURCE = Map.of(
		"NTS", "NTS_BUSINESS_STATUS",
		"FSC", "FSC_CORP_OUTLINE",
		"G2B", "G2B_VENDOR",
		"DART", "DART_COMPANY",
		"NPS", "NPS_WORKPLACE",
		"NTIS", "NTIS_PROJECT",
		"KIPRIS", "KIPRIS_PATENT");

	private ProfileSourceTypes() {
	}

	/**
	 * 공공 원천 관측(049 → 041)의 출처 유형. 모르는 출처는 source_system을 그대로 쓴다.
	 */
	public static String ofApiCall(String sourceSystem, String serviceName) {
		if (serviceName != null && BY_SERVICE.containsKey(serviceName)) {
			return BY_SERVICE.get(serviceName);
		}
		return BY_SOURCE.getOrDefault(sourceSystem, sourceSystem);
	}

	/**
	 * 회원 보완(050)의 출처 유형. 문서 검토로 만든 보완은 기업 문서 출처다.
	 */
	public static String ofSupplement(String supplementType) {
		return "DOCUMENT_REVIEW".equals(supplementType) ? COMPANY_DOCUMENT : USER_SUPPLEMENT;
	}

	public static boolean isMemberSource(String sourceType) {
		return USER_SUPPLEMENT.equals(sourceType) || COMPANY_DOCUMENT.equals(sourceType);
	}
}

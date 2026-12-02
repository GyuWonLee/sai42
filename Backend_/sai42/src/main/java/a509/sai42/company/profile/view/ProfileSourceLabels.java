package a509.sai42.company.profile.view;

import java.util.Map;

import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.profile.ProfileSourceTypes;

/**
 * 출처 유형의 화면 표시 이름. 모르는 출처는 null이다.
 */
public final class ProfileSourceLabels {

	private static final Map<String, String> LABELS = Map.of(
		"NTS_BUSINESS_STATUS", "국세청 사업자등록 상태",
		"FSC_CORP_OUTLINE", "금융위원회 기업기본정보",
		"G2B_VENDOR", "나라장터 조달업체 등록정보",
		"NPS_WORKPLACE", "국민연금 사업장 정보",
		"KIPRIS_PATENT", "KIPRIS 특허",
		ProfileSourceTypes.USER_SUPPLEMENT, "회사 직접 입력",
		ProfileSourceTypes.COMPANY_DOCUMENT, "회사 제출 서류",
		"G2B_AWARD", "나라장터 계약·낙찰 정보",
		"G2B_CONTRACT", "나라장터 계약 정보",
		"NTIS_PROJECT", "NTIS 국가R&D 과제");
	// 제재는 나라장터 사용자정보 서비스(G2B_VENDOR)로 받지만 화면에서는 제재 정보로 구분한다
	private static final String SANCTION_LABEL = "나라장터 부정당업자 제재정보";

	private ProfileSourceLabels() {
	}

	public static String of(String field, String sourceType) {
		if (ProfileFields.SANCTION_STATUS.equals(field) && "G2B_VENDOR".equals(sourceType)) {
			return SANCTION_LABEL;
		}
		return sourceType == null ? null : LABELS.get(sourceType);
	}
}

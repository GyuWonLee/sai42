package a509.sai42.integration.procurement.notice.dto;

import java.util.Map;

/**
 * {@code getBidPblancListInfoLicenseLimit}(면허제한정보조회) 응답 1건.
 *
 * <p>필드는 공식 참고자료 1.2 오퍼레이션 15 응답 메시지 명세 그대로이며 원천 문자열을 보존한다.
 * {@code lcnsLmtNm}은 {@code 면허제한명/코드}, {@code permsnIndstrytyList}는 {@code [업종명/코드],[...]},
 * {@code indstrytyMfrcFldList}는 {@code [순번^주력업종명...],[...]} 형식의 문자열이다. 여기서 쪼개지 않는다
 * (그룹 결합 관계·업종 판정은 공고 도메인·BE3 범위). 값이 없으면 빈 문자열, 요소가 없으면 null이다.</p>
 */
public record LicenseLimitItem(
		String bidNtceNo,
		String bidNtceOrd,
		String lmtGrpNo,
		String lmtSno,
		String lcnsLmtNm,
		String permsnIndstrytyList,
		String rgstDt,
		String bsnsDivNm,
		String indstrytyMfrcFldList
) {

	public static LicenseLimitItem fromElements(Map<String, String> v) {
		return new LicenseLimitItem(v.get("bidNtceNo"), v.get("bidNtceOrd"), v.get("lmtGrpNo"), v.get("lmtSno"),
				v.get("lcnsLmtNm"), v.get("permsnIndstrytyList"), v.get("rgstDt"), v.get("bsnsDivNm"),
				v.get("indstrytyMfrcFldList"));
	}
}

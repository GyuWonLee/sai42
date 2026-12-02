package a509.sai42.integration.procurement.notice.dto;

import java.util.Map;

/**
 * {@code getBidPblancListInfoPrtcptPsblRgn}(참가가능지역정보조회) 응답 1건.
 *
 * <p>필드는 공식 참고자료 1.2 오퍼레이션 16 응답 메시지 명세 그대로이며 원천 문자열을 보존한다.
 * 값이 없으면 빈 문자열, 요소가 없으면 null이다.</p>
 */
public record ParticipableRegionItem(
		String bidNtceNo,
		String bidNtceOrd,
		String lmtSno,
		String prtcptPsblRgnNm,
		String rgstDt,
		String bsnsDivNm
) {

	public static ParticipableRegionItem fromElements(Map<String, String> v) {
		return new ParticipableRegionItem(v.get("bidNtceNo"), v.get("bidNtceOrd"), v.get("lmtSno"),
				v.get("prtcptPsblRgnNm"), v.get("rgstDt"), v.get("bsnsDivNm"));
	}
}

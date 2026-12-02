package a509.sai42.integration.procurement.notice.dto;

import java.util.Map;

/**
 * {@code getBidPblancListInfoServcBsisAmount}(용역 기초금액조회) 응답 1건.
 *
 * <p>필드는 공식 참고자료 1.2 오퍼레이션 7 응답 메시지 명세 그대로다. 값은 원천 문자열을 보존한다:
 * 금액은 원 단위 숫자 문자열, 비율은 부호가 붙을 수 있는 문자열(예: {@code -3}, {@code +3}),
 * 일시는 한국 시간 {@code YYYY-MM-DD HH:MM:SS}, 값이 없으면 빈 문자열이다. 요소 자체가 없으면 null이다.
 * 숫자·일시 변환은 공고 도메인에서 한다.</p>
 */
public record ServiceBaseAmountItem(
		String bidNtceNo,
		String bidNtceOrd,
		String bidClsfcNo,
		String bidNtceNm,
		String bssamt,
		String bssamtOpenDt,
		String rsrvtnPrceRngBgnRate,
		String rsrvtnPrceRngEndRate,
		String evlBssAmt,
		String dfcltydgrCfcnt,
		String etcGnrlexpnsBssRate,
		String gnrlMngcstBssRate,
		String prftBssRate,
		String lbrcstBssRate,
		String sftyMngcst,
		String rtrfundNon,
		String envCnsrvcst,
		String scontrctPayprcePayGrntyFee,
		String mrfnHealthInsrprm,
		String npnInsrprm,
		String rmrk1,
		String rmrk2,
		String odsnLngtrmrcprInsrprm,
		String usefulAmt,
		String inptDt,
		String sftyChckMngcst
) {

	public static ServiceBaseAmountItem fromElements(Map<String, String> v) {
		return new ServiceBaseAmountItem(
				v.get("bidNtceNo"), v.get("bidNtceOrd"), v.get("bidClsfcNo"), v.get("bidNtceNm"),
				v.get("bssamt"), v.get("bssamtOpenDt"), v.get("rsrvtnPrceRngBgnRate"), v.get("rsrvtnPrceRngEndRate"),
				v.get("evlBssAmt"), v.get("dfcltydgrCfcnt"), v.get("etcGnrlexpnsBssRate"), v.get("gnrlMngcstBssRate"),
				v.get("prftBssRate"), v.get("lbrcstBssRate"), v.get("sftyMngcst"), v.get("rtrfundNon"),
				v.get("envCnsrvcst"), v.get("scontrctPayprcePayGrntyFee"), v.get("mrfnHealthInsrprm"),
				v.get("npnInsrprm"), v.get("rmrk1"), v.get("rmrk2"), v.get("odsnLngtrmrcprInsrprm"),
				v.get("usefulAmt"), v.get("inptDt"), v.get("sftyChckMngcst"));
	}

}

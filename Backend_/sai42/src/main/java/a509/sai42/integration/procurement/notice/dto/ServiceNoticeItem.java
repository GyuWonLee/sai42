package a509.sai42.integration.procurement.notice.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * {@code getBidPblancListInfoServc} 응답의 공고 1건({@code response.body.items[]}).
 *
 * <p>모든 값은 원천 응답 문자열 그대로 보존한다. 실제 응답은 값이 없는 항목을 {@code null}이 아닌
 * 빈 문자열({@code ""})로 내려주며(예: {@code bidClseDt}), ERD 정규화 규칙에 따라 NULL과 빈 문자열을 구분해야 하므로
 * 여기서 변환하지 않는다. 일시({@code yyyy-MM-dd HH:mm:ss}, 한국 시간)·금액 변환은 공고 도메인에서 한다.</p>
 *
 * <p>실응답 113개 필드 중 기능명세(NTC-001~004·006·007)와 ERD 공고 버전 매핑에 필요한 필드만 둔다.
 * 나머지는 무시하며, 원문 전체는 {@code ServiceNoticeListResult.rawResponse}로 보존된다.</p>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ServiceNoticeItem(
		// 식별 · 차수 · 공고 종류(NTC-001, NTC-006)
		String bidNtceNo,
		String bidNtceOrd,
		String untyNtceNo,
		String refNo,
		String ntceKindNm,
		String reNtceYn,
		String rgstTyNm,
		String rgstDt,
		String chgDt,
		String chgNtceRsn,

		// 제목 · 분류(NTC-001, NTC-002)
		String bidNtceNm,
		String srvceDivNm,
		String pubPrcrmntLrgClsfcNm,
		String pubPrcrmntMidClsfcNm,
		String pubPrcrmntClsfcNo,
		String pubPrcrmntClsfcNm,

		// 기관
		String ntceInsttCd,
		String ntceInsttNm,
		String dminsttCd,
		String dminsttNm,

		// 계약 · 낙찰 방식
		String bidMethdNm,
		String cntrctCnclsMthdNm,
		String sucsfbidMthdCd,
		String sucsfbidMthdNm,
		String intrbidYn,

		// 일정(NTC-001, NTC-007 대표 마감일 후보)
		String bidNtceDt,
		String bidQlfctRgstDt,
		String bidBeginDt,
		String bidClseDt,
		String opengDt,
		String pqApplDocRcptDt,
		String tpEvalApplClseDt,
		String arsltReqstdocRcptDt,

		// 금액
		String presmptPrce,
		String asignBdgtAmt,
		// 원천 키가 대문자 "VAT"(부가가치세)다. 추정가격·배정예산과 별개 값으로 보존하고 합치거나 대체하지 않는다.
		@JsonProperty("VAT") String vat,

		// 참가 제한 표시(NTC-003)
		String bidPrtcptLmtYn,
		String indstrytyLmtYn,
		String prdctClsfcLmtYn,

		// 공동수급(NTC-003). cmmnSpldmdCnum은 기능명세에 있으나 2026-10-26 실응답에서는 키가 없었다(null 가능).
		String cmmnSpldmdMethdCd,
		String cmmnSpldmdMethdNm,
		String cmmnSpldmdAgrmntClseDt,
		String cmmnSpldmdAgrmntRcptdocMethd,
		String cmmnSpldmdCnum,
		String cmmnSpldmdCorpRgnLmtYn,
		String jntcontrctDutyRgnNm1,
		String jntcontrctDutyRgnNm2,
		String jntcontrctDutyRgnNm3,
		String rgnDutyJntcontrctRt,

		// 원문 · 첨부(NTC-004) — 최대 10개 슬롯
		String bidNtceUrl,
		String bidNtceDtlUrl,
		String stdNtceDocUrl,
		String ntceSpecDocUrl1,
		String ntceSpecDocUrl2,
		String ntceSpecDocUrl3,
		String ntceSpecDocUrl4,
		String ntceSpecDocUrl5,
		String ntceSpecDocUrl6,
		String ntceSpecDocUrl7,
		String ntceSpecDocUrl8,
		String ntceSpecDocUrl9,
		String ntceSpecDocUrl10,
		String ntceSpecFileNm1,
		String ntceSpecFileNm2,
		String ntceSpecFileNm3,
		String ntceSpecFileNm4,
		String ntceSpecFileNm5,
		String ntceSpecFileNm6,
		String ntceSpecFileNm7,
		String ntceSpecFileNm8,
		String ntceSpecFileNm9,
		String ntceSpecFileNm10
) {
}

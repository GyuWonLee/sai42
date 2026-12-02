package a509.sai42.analysis.eligibility.comparison;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 010 v3 비교 칸의 키 없음 / null / {@code NOT_SPECIFIED} / {@code OTHER} 해석.
 * <ul>
 *   <li>키 없음 = 옛 행·계약 위반, null = 해당 없음, {@code NOT_SPECIFIED} = 원문 미지정 확인, {@code OTHER} = 불명·보류(AI 원칙).</li>
 *   <li>BE3: 판정에 필요한 칸이 키 없음·null·{@code OTHER}·모르는 값이면 판정하지 않는다(원문 확인). 기본 규칙은 {@code NOT_SPECIFIED}에만 쓴다.
 *       해당 주제에 필요 없는 칸(인증의 단위·필요값, 실적 건수의 부가세·합산 등)의 null은 그대로 받는다.</li>
 * </ul>
 * 미지원 사유 코드는 칸별로 하나로 둔다(키 없음·null·OTHER를 사유 코드로 나누지 않음). 화면은 모두 "원문 확인"이고, AI 합성 표본 대조
 * ({@code V51SyntheticFinalComparisonTest})가 같은 사유 코드를 기대값으로 쓰기 때문이다.
 */
class ComparisonNullSemanticsTest {

	static final JsonMapper JSON = new JsonMapper();

	static ObjectNode performance() {
		return (ObjectNode) JSON.readTree("""
			{"subject":"PERFORMANCE","operator":"GTE","unit":"KRW","referenceBasis":"NOTICE_DATE","referenceDate":null,
			 "lookback":{"amount":3,"unit":"YEAR"},"performanceDateBasis":"COMPLETION","vatBasis":"INCLUDED",
			 "jointPerformance":"NOT_SPECIFIED","performanceAggregation":"SINGLE_RECORD","jointPerformanceCondition":null,
			 "targetCode":null,"dictionaryVersion":null}""");
	}

	static ObjectNode certification() {
		return (ObjectNode) JSON.readTree("""
			{"subject":"CERTIFICATION","operator":"EXISTS","unit":null,"targetCode":"ISMS","dictionaryVersion":"2026-11-05.v6",
			 "referenceBasis":"NOT_SPECIFIED","referenceDate":null,"lookback":null,"performanceDateBasis":null,"vatBasis":null,
			 "jointPerformance":null,"performanceAggregation":null,"jointPerformanceCondition":null}""");
	}

	static final JsonNode AMOUNT = JSON.readTree("500000000");

	static String reason(ObjectNode comparison, JsonNode requiredValue) {
		var parsed = ComparisonCondition.parse(comparison, requiredValue);
		return parsed.supported() ? "SUPPORTED" : parsed.unsupported();
	}

	@Test
	void 기준_시점은_키_없음_null_OTHER면_판정하지_않고_NOT_SPECIFIED만_기본_규칙을_쓴다() {
		var missing = performance(); missing.remove("referenceBasis");
		var nul = performance(); nul.putNull("referenceBasis");
		var other = performance(); other.put("referenceBasis", "OTHER");
		var notSpecified = performance(); notSpecified.put("referenceBasis", "NOT_SPECIFIED");
		assertThat(reason(missing, AMOUNT)).isEqualTo("REFERENCE_BASIS_UNSUPPORTED");
		assertThat(reason(nul, AMOUNT)).isEqualTo("REFERENCE_BASIS_UNSUPPORTED");
		assertThat(reason(other, AMOUNT)).isEqualTo("REFERENCE_BASIS_UNSUPPORTED");
		assertThat(reason(notSpecified, AMOUNT)).isEqualTo("SUPPORTED");

		// 인증·규모도 같다: null은 "해당 없음"이라 인증 기준일로 쓸 수 없다(AI 11-12: null을 NOT_SPECIFIED로 보정하지 않음)
		var cert = certification(); cert.putNull("referenceBasis");
		assertThat(reason(cert, null)).isEqualTo("REFERENCE_BASIS_UNSUPPORTED");
		assertThat(reason(certification(), null)).isEqualTo("SUPPORTED");
	}

	@Test
	void 구체_날짜는_EXPLICIT_DATE일_때만_쓰고_그_밖의_null은_해당_없음이다() {
		var explicitWithoutDate = performance(); explicitWithoutDate.put("referenceBasis", "EXPLICIT_DATE");
		var explicitWithDate = performance(); explicitWithDate.put("referenceBasis", "EXPLICIT_DATE"); explicitWithDate.put("referenceDate", "2026-11-01");
		assertThat(reason(performance(), AMOUNT)).as("NOTICE_DATE + referenceDate null").isEqualTo("SUPPORTED");
		assertThat(reason(explicitWithoutDate, AMOUNT)).isEqualTo("REFERENCE_BASIS_UNSUPPORTED");
		assertThat(reason(explicitWithDate, AMOUNT)).isEqualTo("SUPPORTED");
	}

	@Test
	void 기간은_키가_있고_null이면_기간_제한_없음이고_키가_없으면_옛_행이다() {
		var nul = performance(); nul.putNull("lookback");
		var missing = performance(); missing.remove("lookback");
		assertThat(reason(nul, AMOUNT)).isEqualTo("SUPPORTED");
		assertThat(ComparisonCondition.parse(nul, AMOUNT).condition().lookback()).isNull();
		assertThat(reason(missing, AMOUNT)).isEqualTo("LOOKBACK_MISSING");
	}

	@Test
	void 실적의_날짜_기준과_공동실적은_null이면_판정하지_않는다() {
		var dateBasis = performance(); dateBasis.putNull("performanceDateBasis");
		var joint = performance(); joint.putNull("jointPerformance");
		var jointOther = performance(); jointOther.put("jointPerformance", "OTHER");
		assertThat(reason(dateBasis, AMOUNT)).isEqualTo("PERFORMANCE_DATE_BASIS_UNSUPPORTED");
		assertThat(reason(joint, AMOUNT)).isEqualTo("JOINT_PERFORMANCE_UNSUPPORTED");
		assertThat(reason(jointOther, AMOUNT)).as("v5.1 공동실적 검사 실패 강등(OTHER, 조건 null)").isEqualTo("JOINT_PERFORMANCE_UNSUPPORTED");
	}

	@Test
	void 부가세와_합산은_금액_실적에만_필수이고_건수_실적의_null은_해당_없음이다() {
		var amountVat = performance(); amountVat.putNull("vatBasis");
		var amountAggregation = performance(); amountAggregation.putNull("performanceAggregation");
		var count = performance(); count.put("unit", "COUNT"); count.putNull("vatBasis"); count.putNull("performanceAggregation");
		assertThat(reason(amountVat, AMOUNT)).isEqualTo("VAT_BASIS_UNSUPPORTED");
		assertThat(reason(amountAggregation, AMOUNT)).isEqualTo("AGGREGATION_UNSUPPORTED");
		assertThat(reason(count, JSON.readTree("3"))).isEqualTo("SUPPORTED");
	}

	@Test
	void 인증_규모는_단위_필요값이_null이어도_되고_대상_코드는_필수다() {
		assertThat(reason(certification(), null)).as("unit·requiredValue null = 단위·수치 비교 없음").isEqualTo("SUPPORTED");
		var noTarget = certification(); noTarget.putNull("targetCode");
		assertThat(reason(noTarget, null)).isEqualTo("CERTIFICATION_TARGET_MISSING");
		var size = certification(); size.put("subject", "COMPANY_SIZE"); size.put("targetCode", "SMALL"); size.putNull("dictionaryVersion");
		assertThat(reason(size, null)).as("사전 버전은 인증에만 해당").isEqualTo("SUPPORTED");
	}

	@Test
	void 비교_칸_자체가_없거나_null이면_옛_행으로_판정하지_않는다() {
		assertThat(reason(null, null)).startsWith("COMPARISON_MISSING");
	}
}

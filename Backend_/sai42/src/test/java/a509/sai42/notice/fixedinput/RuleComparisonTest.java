package a509.sai42.notice.fixedinput;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

/** 010 비교 규격 풀기(BE3 포트 칸 준비, AI v2 계약 모양). */
class RuleComparisonTest {

	private static final JsonMapper JSON = JsonMapper.builder().build();

	@Test
	void 비교_칸과_요구값을_원값_그대로_푼다() {
		RuleComparison c = RuleComparison.of("""
			{"ruleType":"PERFORMANCE","referenceTime":"NOTICE_PUBLISHED_AT","comparison":{"subject":"PERFORMANCE",
			 "operator":"GTE","unit":"COUNT","target":"최근 3년 유사 용역 실적","sourceQuote":"최근 3년 이내 2건 이상"}}""",
			"2", JSON);

		assertThat(c.present()).isTrue();
		assertThat(c).extracting(RuleComparison::subject, RuleComparison::operator, RuleComparison::unit,
				RuleComparison::referenceTime, RuleComparison::target)
			.containsExactly("PERFORMANCE", "GTE", "COUNT", "NOTICE_PUBLISHED_AT", "최근 3년 유사 용역 실적");
		assertThat(c.requiredValue().isNumber()).isTrue();
		assertThat(c.requiredValue().asInt()).isEqualTo(2);
	}

	@Test
	void comparison의_기준_시점이_노드_값보다_앞서고_숫자가_아닌_요구값도_그대로_둔다() {
		RuleComparison c = RuleComparison.of("""
			{"referenceTime":"NODE","comparison":{"subject":"REGION","operator":"IN","unit":null,"referenceTime":"BID_CLOSE",
			 "target":"참가 가능 지역","sourceQuote":"서울·경기"}}""", "[\"서울\",\"경기\"]", JSON);

		assertThat(c.referenceTime()).isEqualTo("BID_CLOSE");
		assertThat(c.unit()).isNull();
		assertThat(c.requiredValue().isArray()).isTrue();
		assertThat(c.requiredValue().size()).isEqualTo(2);
	}

	@Test
	void 비교_칸이_없는_조건은_비어_있다() {
		assertThat(RuleComparison.of(null, null, JSON)).isEqualTo(RuleComparison.NONE);
		assertThat(RuleComparison.of("{\"ruleType\":\"LOGICAL\"}", null, JSON).present()).isFalse();
		// 요구값만 있고 comparison이 없으면 요구값만 준다
		RuleComparison onlyValue = RuleComparison.of("{\"ruleType\":\"OTHER\"}", "\"직접 생산 확인\"", JSON);
		assertThat(onlyValue.present()).isFalse();
		assertThat(onlyValue.requiredValue().asString()).isEqualTo("직접 생산 확인");
	}
}

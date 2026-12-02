package a509.sai42.analysis.worker;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import a509.sai42.analysis.llm.application.AssessmentPromptFactory;

/** 공고 금액을 사업 규모로 3단계 채점 문맥에 싣는 규칙(11-17): 금액 유형별로 옮기고 합치거나 고르지 않는다. */
class OperationalApprovedAssemblerNoticeScaleTest {

	static final Map<String, String> CONTEXT = Map.of("application_role", "PARTICIPATING_COMPANY", "application_scope", "SINGLE", "schema_version", "1");

	@Test
	@DisplayName("금액 유형별 금액·통화를 정렬된 JSON 문자열로 싣고 기존 문맥은 그대로 둔다")
	void 공고_금액을_사업_규모로_싣는다() {
		var context = OperationalApprovedAssembler.withNoticeScale(CONTEXT, List.of(
			new OperationalApprovedAssembler.NoticeAmount("ESTIMATED_PRICE", new BigDecimal("726363636.0000"), "KRW"),
			new OperationalApprovedAssembler.NoticeAmount("ALLOCATED_BUDGET", new BigDecimal("799000000.0000"), "KRW")));

		assertThat(context).containsAllEntriesOf(CONTEXT);
		assertThat(context.get(AssessmentPromptFactory.NOTICE_SCALE_CONTEXT_KEY)).isEqualTo(
			"{\"ALLOCATED_BUDGET\":{\"amount\":\"799000000\",\"currency\":\"KRW\"},\"ESTIMATED_PRICE\":{\"amount\":\"726363636\",\"currency\":\"KRW\"}}");
	}

	@Test
	@DisplayName("금액이 없으면 문맥을 바꾸지 않는다")
	void 금액이_없으면_그대로() {
		assertThat(OperationalApprovedAssembler.withNoticeScale(CONTEXT, List.of())).isEqualTo(CONTEXT);
		assertThat(OperationalApprovedAssembler.withNoticeScale(CONTEXT, null)).isEqualTo(CONTEXT);
	}
}

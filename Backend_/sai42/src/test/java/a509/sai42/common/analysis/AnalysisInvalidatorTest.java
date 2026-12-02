package a509.sai42.common.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;

class AnalysisInvalidatorTest {

	private static final AnalysisInvalidation REQUEST = new AnalysisInvalidation(UUID.randomUUID(),
		"COMPANY_PROFILE_ITEM_DELETED", UUID.randomUUID(),
		new AnalysisInvalidation.Target("COMPANY_PROFILE_ITEM", UUID.randomUUID().toString()), Instant.now());

	@Test
	void 운영_설정에서_분석_무효화_구현이_없으면_건너뛰지_않고_503으로_막는다() {
		AnalysisInvalidator invalidator = new AnalysisInvalidator(
			new StaticListableBeanFactory().getBeanProvider(AnalysisInvalidationGateway.class), true);

		assertThatThrownBy(() -> invalidator.invalidate(REQUEST)).isInstanceOf(BusinessException.class)
			.extracting(e -> ((BusinessException)e).getErrorCode())
			.isEqualTo(CommonErrorCode.ANALYSIS_INVALIDATION_FAILED);
	}

	@Test
	void 로컬_테스트_설정에서_구현이_없으면_건너뛰고_구현이_있으면_항상_부른다() {
		AnalysisInvalidator skipping = new AnalysisInvalidator(
			new StaticListableBeanFactory().getBeanProvider(AnalysisInvalidationGateway.class), false);
		assertThat(skipping.invalidate(REQUEST)).isNull();

		AnalysisInvalidationGateway gateway = request -> new InvalidationResult(request.invalidationId(), 3);
		AnalysisInvalidator calling = new AnalysisInvalidator(
			new StaticListableBeanFactory(Map.of("gateway", gateway)).getBeanProvider(AnalysisInvalidationGateway.class),
			false);
		assertThat(calling.invalidate(REQUEST)).isEqualTo(3);
	}
}

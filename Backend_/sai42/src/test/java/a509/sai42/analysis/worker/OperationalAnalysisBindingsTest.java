package a509.sai42.analysis.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.result.AnalysisResultPersistence;
import a509.sai42.analysis.result.AnalysisResultRepository;
import a509.sai42.common.domain.DataBasis;

/** 운영 Bindings(11-11): 빠진 부품을 이름으로 알리고 유료 호출 전에 보류하며, 보류 사유 코드를 항목 오류로 넘긴다. */
class OperationalAnalysisBindingsTest {

	AnalysisItemOutcomeRepository outcomes = mock(AnalysisItemOutcomeRepository.class);
	AnalysisInputFixingRepository fixing = mock(AnalysisInputFixingRepository.class);
	AnalysisItemClaimRepository.Claim claim = new AnalysisItemClaimRepository.Claim(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
		UUID.randomUUID(), DataBasis.COMPANY_SHARED, 1L, 1L, 1L, 1, "{}", "task-fit-v1");

	OperationalAnalysisBindings bindings() {
		var jdbc = mock(NamedParameterJdbcTemplate.class);
		return new OperationalAnalysisBindings(jdbc, null, null, fixing, null, (catalog, policy, rubric) -> {
			throw new AssertionError("manifest must not be built before the parts are ready");
		}, new OperationalAnalysisBindings.ExecutionVersions("criteria-catalog-v1", "classification-policy-v1", "assessment-rubric-v1"),
			null, null, null, null, new AnalysisResultPersistence(mock(AnalysisResultRepository.class), jdbc), null,
			new AnalysisItemFailureRecorder(outcomes, mock(PlatformTransactionManager.class)), new OperationalAnalysisBindings.Worker("worker-a", 300));
	}

	@Test
	void 빠진_부품은_이름으로_알리고_입력_고정_전에_보류한다() {
		var bindings = bindings();
		assertThat(bindings.missingParts()).containsExactly("BE2_FIXED_INPUT_PORT", "BE2_STRUCTURED_LIMIT_PORT", "INPUT_HASH_ENVELOPE",
			"LLM_LEDGER_WORKER", "GMS_EXTRACTION_CLIENT", "GMS_CHAT_CLIENT", "TASK_FIT_INPUT_BE1_PERFORMANCE_PORT", "TASK_MATCH_CLIENT");
		assertThatThrownBy(bindings::assertReady).hasMessageContaining("INPUT_HASH_ENVELOPE");
		assertThatThrownBy(() -> bindings.prepare(claim)).isInstanceOf(AssessmentFailure.class).hasMessageStartingWith("BINDINGS_NOT_READY");
		verifyNoInteractions(fixing);
		assertThatThrownBy(() -> bindings.taskFitInput(claim, null, null)).hasMessageStartingWith("TASK_FIT_INPUT_NOT_BOUND");
		assertThat(bindings.providesTaskFitStage()).isTrue();
		assertThatThrownBy(() -> bindings.taskFitStage(claim, null)).hasMessageStartingWith("TASK_MATCH_NOT_BOUND");
		assertThat(OperationalAnalysisBindings.taskMatchRequestId(claim)).as("재점유도 같은 9.6 요청 ID")
			.isEqualTo(OperationalAnalysisBindings.taskMatchRequestId(claim));
	}

	@Test
	void 보류는_원인의_사유_코드를_항목_오류로_남긴다() {
		var bindings = bindings();
		var cause = new AssessmentFailure(AssessmentFailure.Stage.PLAN, AssessmentFailure.Kind.PLAN_NOT_READY,
			"NO_OFFICIAL_CRITERIA: the notice has no official evaluation criteria to score");
		bindings.deferred(claim, AnalysisExecutionPipeline.Stage.INFER, cause);
		verify(outcomes).fail(eq(claim), eq(new AnalysisItemOutcomeRepository.Failure("PLAN_NOT_READY", "NO_OFFICIAL_CRITERIA")));
		bindings.deferred(claim, AnalysisExecutionPipeline.Stage.INFER, new IllegalStateException("other"));
		verify(outcomes).fail(eq(claim), eq(new AnalysisItemOutcomeRepository.Failure("PLAN_NOT_READY", "DEFERRED")));
		bindings.failed(claim, AnalysisExecutionPipeline.Stage.INFER, new IllegalStateException("boom"));
		verify(outcomes).fail(any(), eq(new AnalysisItemOutcomeRepository.Failure("INTERNAL_ERROR", "IllegalStateException")));
	}
}

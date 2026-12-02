package a509.sai42.analysis.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import a509.sai42.analysis.llm.config.AssessmentRubricRegistry;
import a509.sai42.analysis.llm.config.Be3LedgerConnection;
import a509.sai42.analysis.llm.config.LlmAssessmentProperties;
import a509.sai42.analysis.llm.config.ThreeStageManifestFactory;
import a509.sai42.analysis.llm.persistence.LlmLedgerCommands;
import a509.sai42.analysis.result.AnalysisResultRepository;
import a509.sai42.analysis.taskfit.integration.TaskMatchClientFactory;

/**
 * 9.6 후처리 복구 스위치({@code sai42.analysis.task-match.postprocess-resume.enabled}, 11-11 설계 v2 §2-6·§2-7):
 * 기본 꺼짐이면 RECOVERY 연결을 건드리지 않고, 켰는데 RECOVERY 연결이 없으면 기동이 실패한다(조용히 꺼진 채 돌지 않는다).
 */
class OperationalAnalysisBindingsConfigurationTest {

	@SuppressWarnings("unchecked")
	final ObjectProvider<Be3LedgerConnection> recoveryConnection = mock(ObjectProvider.class);
	final Be3LedgerConnection worker = mock(Be3LedgerConnection.class);

	@SuppressWarnings("unchecked")
	LlmAnalysisExecutionPipeline.Bindings bindings(boolean postprocessResume) {
		when(worker.jdbc()).thenReturn(mock(JdbcTemplate.class));
		var rubrics = mock(AssessmentRubricRegistry.class, RETURNS_DEEP_STUBS);
		when(rubrics.active().version()).thenReturn("rubric-v1");
		var llm = mock(LlmAssessmentProperties.class);
		when(llm.model()).thenReturn("synthetic-model");
		ObjectProvider<TaskMatchClientFactory> taskMatch = mock(ObjectProvider.class);
		when(taskMatch.getIfAvailable()).thenReturn(mock(TaskMatchClientFactory.class));
		return new OperationalAnalysisBindingsConfiguration().operationalAnalysisBindings(mock(NamedParameterJdbcTemplate.class),
			mock(ObjectProvider.class), mock(ObjectProvider.class), mock(AnalysisInputFixingRepository.class), mock(ObjectProvider.class),
			mock(ThreeStageManifestFactory.class), rubrics, worker, mock(LlmLedgerCommands.class), mock(ObjectProvider.class),
			mock(ObjectProvider.class), mock(AnalysisResultRepository.class), mock(ObjectProvider.class),
			mock(AnalysisItemOutcomeRepository.class), mock(PlatformTransactionManager.class), 1_048_576, "be3-analysis-worker", 300,
			"criteria-catalog-v1", "classification-policy-v1", taskMatch, llm, recoveryConnection, postprocessResume,
			mock(ObjectProvider.class), mock(ObjectProvider.class));
	}

	@Test
	void 스위치가_꺼져_있으면_RECOVERY_연결을_찾지_않는다() {
		assertThat(bindings(false)).isNotNull();
		verify(recoveryConnection, never()).getIfAvailable();
	}

	@Test
	void 스위치를_켰는데_RECOVERY_연결이_없으면_기동이_실패한다() {
		when(recoveryConnection.getIfAvailable()).thenReturn(null);
		assertThatThrownBy(() -> bindings(true)).isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("postprocess-resume.enabled requires the BE3 recovery ledger connection");
	}

	@Test
	void 스위치를_켜고_RECOVERY_연결이_있으면_그_연결의_원장_명령을_쓴다() {
		var recovery = mock(Be3LedgerConnection.class);
		when(recovery.jdbc()).thenReturn(mock(JdbcTemplate.class));
		when(recoveryConnection.getIfAvailable()).thenReturn(recovery);
		assertThat(bindings(true)).isNotNull();
		verify(recovery).jdbc();
	}
}

package a509.sai42.analysis.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import a509.sai42.analysis.eligibility.StructuredEligibilityService;
import a509.sai42.analysis.input.CompanyAnalysisInputAssembler;
import a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource;
import a509.sai42.analysis.input.NoticeFixedInputSource;
import a509.sai42.analysis.input.NoticeStructuredLimitSource;
import a509.sai42.analysis.llm.application.MappedNoticeExtractionApproval;
import a509.sai42.analysis.llm.application.NoticeExtractionApproval;
import a509.sai42.analysis.llm.client.GmsChatCompletionClient;
import a509.sai42.analysis.llm.client.GmsDocumentExtractionClient;
import a509.sai42.analysis.llm.config.AssessmentRubricRegistry;
import a509.sai42.analysis.llm.config.Be3LedgerConnection;
import a509.sai42.analysis.llm.config.LlmAssessmentProperties;
import a509.sai42.analysis.llm.config.ThreeStageManifestFactory;
import a509.sai42.analysis.llm.persistence.LlmLedgerCommands;
import a509.sai42.analysis.result.AnalysisFilterResultRepository;
import a509.sai42.analysis.result.AnalysisResultRepository;
import a509.sai42.analysis.rules.AnalysisRulesRegistry;
import a509.sai42.analysis.taskfit.integration.TaskMatchClientFactory;
import a509.sai42.company.api.CompanyProfileQueryService;

/**
 * 종단 시험 1단계(설계안 5절): 3단계·파이프라인 스위치를 모두 켠 운영 조립이 빠진 부품 없이 뜨는지 본다.
 * 외부 연결(DB·GMS·AI·BE1·BE2)은 대역으로 두고, BE3 설정 클래스가 실제로 만드는 빈만 확인한다.
 * 지금까지 마지막으로 빠져 있던 {@code NoticeExtractionApproval}(추출 승인 조립기, 11-12)과 입력 해시 봉투도 여기서 함께 확인된다.
 */
class OperationalAssemblyWiringTest {

	ApplicationContextRunner runner() {
		var rubrics = mock(AssessmentRubricRegistry.class, RETURNS_DEEP_STUBS);
		when(rubrics.active().version()).thenReturn("rubric/v1");
		var llm = mock(LlmAssessmentProperties.class);
		when(llm.model()).thenReturn("gms-model");
		var worker = mock(Be3LedgerConnection.class);
		when(worker.jdbc()).thenReturn(mock(JdbcTemplate.class));
		return new ApplicationContextRunner()
			.withUserConfiguration(OperationalAnalysisBindingsConfiguration.class, OperationalApprovalConfiguration.class)
			// 운영과 같은 켜짐 속성: GMS 두 클라이언트는 자기 스위치가 켜져야 빈이 된다
			.withPropertyValues("sai42.analysis.llm.three-stage.enabled=true", "sai42.analysis.llm.pipeline.enabled=true",
				"sai42.analysis.llm.enabled=true", "sai42.analysis.llm.extraction.enabled=true")
			.withBean(NamedParameterJdbcTemplate.class, () -> mock(NamedParameterJdbcTemplate.class))
			.withBean(NoticeFixedInputSource.class, () -> mock(NoticeFixedInputSource.class))
			.withBean(NoticeStructuredLimitSource.class, () -> mock(NoticeStructuredLimitSource.class))
			.withBean(NoticeExtractionCandidateMappingSource.class, () -> mock(NoticeExtractionCandidateMappingSource.class))
			.withBean(AnalysisInputFixingRepository.class, () -> mock(AnalysisInputFixingRepository.class))
			.withBean(ThreeStageManifestFactory.class, () -> mock(ThreeStageManifestFactory.class))
			.withBean(AssessmentRubricRegistry.class, () -> rubrics)
			.withBean("be3LedgerWorker", Be3LedgerConnection.class, () -> worker)
			.withBean(LlmLedgerCommands.class, () -> mock(LlmLedgerCommands.class))
			.withBean(GmsDocumentExtractionClient.class, () -> mock(GmsDocumentExtractionClient.class))
			.withBean(GmsChatCompletionClient.class, () -> mock(GmsChatCompletionClient.class))
			.withBean(AnalysisResultRepository.class, () -> mock(AnalysisResultRepository.class))
			.withBean(AnalysisItemOutcomeRepository.class, () -> mock(AnalysisItemOutcomeRepository.class))
			.withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class))
			.withBean(CompanyProfileQueryService.class, () -> mock(CompanyProfileQueryService.class))
			.withBean(StructuredEligibilityService.class, () -> mock(StructuredEligibilityService.class))
			.withBean(CompanyAnalysisInputAssembler.class, () -> mock(CompanyAnalysisInputAssembler.class))
			.withBean(AnalysisRulesRegistry.class, () -> mock(AnalysisRulesRegistry.class))
			.withBean(AnalysisFilterResultRepository.class, () -> mock(AnalysisFilterResultRepository.class))
			.withBean(TaskMatchClientFactory.class, () -> mock(TaskMatchClientFactory.class))
			.withBean(LlmAssessmentProperties.class, () -> llm);
	}

	@Test
	void 스위치를_모두_켠_운영_조립에_빠진_부품이_없다() {
		runner().run(context -> {
			assertThat(context).hasNotFailed();
			var bindings = (OperationalAnalysisBindings) context.getBean(LlmAnalysisExecutionPipeline.Bindings.class);
			assertThat(bindings.missingParts()).as("입력 해시 봉투·9.6 입력·원장·GMS·9.6 모두 연결").isEmpty();
			bindings.assertReady();
			assertThat(context).hasSingleBean(AnalysisInputHashing.class);
			assertThat(context.getBean(AnalysisInputHashing.class)).isInstanceOf(EnvelopeAnalysisInputHashing.class);
			assertThat(context.getBean(NoticeExtractionApproval.class)).as("추출 승인 조립기(③-2)").isInstanceOf(MappedNoticeExtractionApproval.class);
		});
	}

	@Test
	void 스위치를_끄면_운영_조립과_추출_승인은_만들지_않는다() {
		new ApplicationContextRunner().withUserConfiguration(OperationalAnalysisBindingsConfiguration.class, OperationalApprovalConfiguration.class)
			.run(context -> {
				assertThat(context).doesNotHaveBean(LlmAnalysisExecutionPipeline.Bindings.class);
				assertThat(context).doesNotHaveBean(NoticeExtractionApproval.class);
			});
	}
}

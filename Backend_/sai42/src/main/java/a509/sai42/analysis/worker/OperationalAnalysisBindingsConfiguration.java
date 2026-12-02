package a509.sai42.analysis.worker;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import tools.jackson.databind.json.JsonMapper;

import a509.sai42.analysis.input.NoticeFixedInputSource;
import a509.sai42.analysis.input.NoticeStructuredLimitSource;
import a509.sai42.analysis.llm.client.GmsChatCompletionClient;
import a509.sai42.analysis.llm.client.GmsDocumentExtractionClient;
import a509.sai42.analysis.llm.config.AssessmentRubricRegistry;
import a509.sai42.analysis.llm.config.Be3LedgerConnection;
import a509.sai42.analysis.llm.config.ThreeStageManifestFactory;
import a509.sai42.analysis.llm.persistence.LedgerCallAdapter;
import a509.sai42.analysis.llm.persistence.LedgerCallRegistrar;
import a509.sai42.analysis.llm.persistence.LlmLedgerCommands;
import a509.sai42.analysis.result.AnalysisResultPersistence;
import a509.sai42.analysis.result.AnalysisResultRepository;

/**
 * 운영 분석 {@code Bindings}(11-11). 3단계 조립과 LLM 파이프라인이 모두 켜질 때만 만든다(둘 다 기본 꺼짐).
 * 빠진 부품(입력 해시 봉투·9.6 입력 등)이 있어도 빈은 만들고, 워커 가동 전 {@code assertReady()}가 이름을 대며 실패한다.
 */
@Configuration
@ConditionalOnProperty(name = {"sai42.analysis.llm.three-stage.enabled", "sai42.analysis.llm.pipeline.enabled"}, havingValue = "true")
public class OperationalAnalysisBindingsConfiguration {

	/**
	 * 101 입력 해시(전체 고정 봉투 {@code be3-fixed-input/v1}, D1~D5 확정 11-11). 카탈로그 버전은 실행 구성과 같은 값을 쓰고,
	 * 사유 코드 버전은 BE3 사유 코드 목록을 바꿀 때 올린다(바꾸면 같은 입력도 다시 분석).
	 */
	@Bean
	@ConditionalOnMissingBean(AnalysisInputHashing.class)
	AnalysisInputHashing envelopeAnalysisInputHashing(NamedParameterJdbcTemplate jdbc,
		@Value("${sai42.analysis.execution.criteria-catalog-version:criteria-catalog-v1}") String catalogVersion,
		@Value("${sai42.analysis.execution.reason-code-version:be3-reason-codes/v1}") String reasonCodeVersion) {
		return new EnvelopeAnalysisInputHashing(jdbc, new a509.sai42.analysis.input.FixedInputEnvelopeAssembler.Catalog(catalogVersion, reasonCodeVersion));
	}

	/** 9.6 입력 조립(11-11). 파이프라인을 켜면 BE2 고정 입력 포트와 BE1 프로필 조회가 반드시 있어야 한다(없으면 기동 실패). */
	@Bean
	@ConditionalOnMissingBean(OperationalAnalysisBindings.TaskFitInputs.class)
	OperationalAnalysisBindings.TaskFitInputs operationalTaskFitInputs(ObjectProvider<a509.sai42.analysis.notice.ExtractedNoticeInputs> inputs,
		ObjectProvider<NoticeFixedInputSource> fixedInputs, NamedParameterJdbcTemplate jdbc,
		ThreeStageManifestFactory manifests, a509.sai42.company.api.CompanyProfileQueryService profiles,
		a509.sai42.analysis.eligibility.StructuredEligibilityService structured, AnalysisResultRepository results,
		a509.sai42.analysis.rules.AnalysisRulesRegistry rules, a509.sai42.analysis.result.AnalysisFilterResultRepository filterResults,
		AnalysisInputFixingRepository fixing) {
		// 분석이 고정한 묶음으로 읽는다(BE2 채택 묶음이면 BE2 포트, 공고 추출 묶음이면 추출 행, 11-17). 원문 추출 입력이 없는 조립이면 BE2 포트 그대로
		var extracted = inputs.getIfAvailable();
		var port = extracted != null ? extracted.fixedInputs() : fixedInputs.getObject();
		return new OperationalTaskFitInputs(port, new AnalysisFixedRequestLoader(jdbc, manifests::create), profiles, structured,
			new AnalysisResultPersistence(results, jdbc, new a509.sai42.analysis.result.ProfileFieldEvidenceSource(jdbc)), rules, filterResults, fixing::envelopeTasks);
	}

	@Bean
	@ConditionalOnMissingBean(LlmAnalysisExecutionPipeline.Bindings.class)
	LlmAnalysisExecutionPipeline.Bindings operationalAnalysisBindings(NamedParameterJdbcTemplate jdbc,
		ObjectProvider<NoticeFixedInputSource> fixedInputs, ObjectProvider<NoticeStructuredLimitSource> limits,
		AnalysisInputFixingRepository fixing, ObjectProvider<AnalysisInputHashing> hashing, ThreeStageManifestFactory manifests,
		AssessmentRubricRegistry rubrics, @Qualifier("be3LedgerWorker") Be3LedgerConnection worker, LlmLedgerCommands commands,
		ObjectProvider<GmsDocumentExtractionClient> extraction, ObjectProvider<GmsChatCompletionClient> chat,
		AnalysisResultRepository results, ObjectProvider<OperationalAnalysisBindings.TaskFitInputs> taskFitInputs,
		AnalysisItemOutcomeRepository outcomes, PlatformTransactionManager transactions,
		@Value("${sai42.analysis.ledger.response-max-bytes:1048576}") int responseMaxBytes,
		@Value("${sai42.analysis.worker.owner:be3-analysis-worker}") String owner,
		@Value("${sai42.analysis.ledger.lease-seconds:300}") int leaseSeconds,
		@Value("${sai42.analysis.execution.criteria-catalog-version:criteria-catalog-v1}") String catalogVersion,
		@Value("${sai42.analysis.execution.classification-policy-version:classification-policy-v1}") String policyVersion,
		ObjectProvider<a509.sai42.analysis.taskfit.integration.TaskMatchClientFactory> taskMatchFactory,
		a509.sai42.analysis.llm.config.LlmAssessmentProperties llm,
		@Qualifier("be3LedgerRecovery") ObjectProvider<Be3LedgerConnection> recoveryConnection,
		@Value("${sai42.analysis.task-match.postprocess-resume.enabled:false}") boolean postprocessResume,
		ObjectProvider<a509.sai42.analysis.notice.ExtractedNoticeInputs> extractedInputs,
		ObjectProvider<a509.sai42.analysis.notice.NoticeExtractionStage> noticeExtraction) {
		// 스위치(11-17)는 공고 추출 클라이언트가 있을 때만 원문 추출 모드다(ExtractedNoticeInputs가 같은 규칙으로 정한 값).
		// 원문 추출 입력이 없는 조립이면 BE2 채택 모드 그대로다
		var inputs = extractedInputs.getIfAvailable();
		boolean useParsedData = inputs == null || inputs.useParsedData();
		var factory = taskMatchFactory.getIfAvailable();
		// 9.6 후처리 복구(11-11 설계 v2, 기본 꺼짐): 켜면 기존 워커가 RECOVERY 전용 연결로 보관 응답의 검증을 재개하고, 후처리 대기 항목을
		// 1·2·4·8·16·30분 간격(최대 6회)으로 다시 대기열에 올린다. RECOVERY 연결(sai42.analysis-recovery.enabled)이 없으면 켜지 않는다
		var recovery = postprocessResume ? recoveryConnection.getIfAvailable() : null;
		if (postprocessResume && recovery == null) {
			throw new IllegalStateException("sai42.analysis.task-match.postprocess-resume.enabled requires the BE3 recovery ledger connection");
		}
		// 9.6 실행 구성(원장에 남김): 계약 버전과 모델. AI 주소·토큰은 비밀·배치 값이라 넣지 않는다
		var taskMatch = factory == null ? null : new OperationalAnalysisBindings.TaskMatch(factory,
			java.util.Map.of("stage", "TASK_MATCH", "contract", "task-match-1.2", "model", llm.model()),
			recovery == null ? null : new LlmLedgerCommands(recovery.jdbc()));
		var retry = recovery == null ? null : AnalysisItemFailureRecorder.PostprocessRetry.defaults(leaseSeconds);
		// 고정 입력 포트(11-17): 새 분석의 현재 입력은 스위치로(BE2 채택 또는 공고 추출), 고정한 묶음은 묶음 ID로 고른다.
		// BE2 포트가 없고 BE2 채택 모드면 지금처럼 빠진 부품으로 보고한다
		var port = inputs == null ? fixedInputs.getIfAvailable()
			: fixedInputs.getIfAvailable() == null && useParsedData ? null : inputs.fixedInputs();
		var source = new OperationalAnalysisBindings.SourceExtraction(useParsedData, noticeExtraction.getIfAvailable());
		return new OperationalAnalysisBindings(jdbc, port, limits.getIfAvailable(), fixing, hashing.getIfAvailable(),
			manifests::create,
			new OperationalAnalysisBindings.ExecutionVersions(catalogVersion, policyVersion, rubrics.active().version()),
			new LedgerCallAdapter(commands, responseMaxBytes), new LedgerCallRegistrar(worker.jdbc(), new JsonMapper()),
			extraction.getIfAvailable(), chat.getIfAvailable(), new AnalysisResultPersistence(results, jdbc, new a509.sai42.analysis.result.ProfileFieldEvidenceSource(jdbc)), taskFitInputs.getIfAvailable(),
			new AnalysisItemFailureRecorder(outcomes, transactions, retry), new OperationalAnalysisBindings.Worker(owner, leaseSeconds), taskMatch,
			source);
	}
}

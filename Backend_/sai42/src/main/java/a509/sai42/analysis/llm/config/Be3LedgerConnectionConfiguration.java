package a509.sai42.analysis.llm.config;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import a509.sai42.analysis.llm.persistence.AssessmentArtifactStore;
import a509.sai42.analysis.llm.persistence.AssessmentExecutionRepository;
import a509.sai42.analysis.llm.persistence.AssessmentWireStore;
import a509.sai42.analysis.llm.persistence.DocumentExtractionRepository;
import a509.sai42.analysis.llm.persistence.LedgerArtifactRefs;
import a509.sai42.analysis.llm.persistence.LedgerOnlyExtractionRepository;
import a509.sai42.analysis.llm.persistence.LoggedExecutionRecords;
import a509.sai42.analysis.llm.persistence.ManifestScopedScoringPlans;
import a509.sai42.analysis.llm.persistence.ScoringPlanRepository;
import a509.sai42.analysis.llm.persistence.LedgerOnlyWireStore;
import a509.sai42.analysis.llm.persistence.LlmLedgerCommands;
import a509.sai42.analysis.worker.AnalysisItemRecoveryRepository;

/**
 * BE3 LLM 원장 전용 연결(인프라 확정 11-11). 기능 스위치가 켜질 때만 연결을 만든다.
 * <ul>
 *   <li>worker: LLM 파이프라인({@code sai42.analysis.llm.pipeline.enabled})이 켜지면. 원장 명령({@link LlmLedgerCommands})이 쓴다.</li>
 *   <li>recovery: 재시작 복구({@code sai42.analysis-recovery.enabled})가 켜지면. 복구 저장소가 쓴다
 *       ({@code sp_be3_requeue_expired_analysis_item}은 RECOVERY 주체만 실행할 수 있다).</li>
 *   <li>cost-approval: UNKNOWN 유료 호출 비용 승인({@code sai42.analysis.llm.cost-approval.enabled})이 켜지면.
 *       승인 절차는 팀 결정 대기라 지금은 연결만 둔다.</li>
 * </ul>
 */
@Configuration
@EnableConfigurationProperties(Be3LedgerConnectionProperties.class)
public class Be3LedgerConnectionConfiguration {

	@Bean(destroyMethod = "close")
	@ConditionalOnProperty(name = "sai42.analysis.llm.pipeline.enabled", havingValue = "true")
	Be3LedgerConnection be3LedgerWorker(Be3LedgerConnectionProperties properties) {
		return Be3LedgerConnection.open(Be3LedgerConnection.Kind.WORKER, properties.worker());
	}

	@Bean
	@ConditionalOnProperty(name = "sai42.analysis.llm.pipeline.enabled", havingValue = "true")
	LlmLedgerCommands be3LedgerCommands(@Qualifier("be3LedgerWorker") Be3LedgerConnection worker) {
		return new LlmLedgerCommands(worker.jdbc());
	}

	/** 채점 계획: worker 원장 연결로 등록·조회하고 분석마다 그 실행 구성을 받는다(11-11). */
	@Bean
	@ConditionalOnMissingBean(ScoringPlanRepository.class)
	@ConditionalOnProperty(name = "sai42.analysis.llm.pipeline.enabled", havingValue = "true")
	ScoringPlanRepository be3ScoringPlans(@Qualifier("be3LedgerWorker") Be3LedgerConnection worker) {
		return new ManifestScopedScoringPlans(worker.jdbc(), new tools.jackson.databind.json.JsonMapper());
	}

	/** 추출 저장소: 운영은 원장 경로만 쓰므로 불리면 멈춘다(11-11). */
	@Bean
	@ConditionalOnMissingBean(DocumentExtractionRepository.class)
	@ConditionalOnProperty(name = "sai42.analysis.llm.three-stage.enabled", havingValue = "true")
	DocumentExtractionRepository be3LedgerOnlyExtractions() {
		return new LedgerOnlyExtractionRepository();
	}

	/** 산출물: 본문은 원장 CALL 행에 있으므로 참조만 돌려준다(11-11). */
	@Bean
	@ConditionalOnMissingBean(AssessmentArtifactStore.class)
	@ConditionalOnProperty(name = "sai42.analysis.llm.three-stage.enabled", havingValue = "true")
	AssessmentArtifactStore be3LedgerArtifactRefs() {
		return new LedgerArtifactRefs();
	}

	/** 실행 기록: 원장이 권위 있는 기록이고 표는 제안 단계라 로그로만 남긴다(11-11). */
	@Bean
	@ConditionalOnMissingBean(AssessmentExecutionRepository.class)
	@ConditionalOnProperty(name = "sai42.analysis.llm.three-stage.enabled", havingValue = "true")
	AssessmentExecutionRepository be3LoggedExecutionRecords() {
		return new LoggedExecutionRecords();
	}

	@Bean(destroyMethod = "close")
	@ConditionalOnProperty(name = "sai42.analysis-recovery.enabled", havingValue = "true")
	Be3LedgerConnection be3LedgerRecovery(Be3LedgerConnectionProperties properties) {
		return Be3LedgerConnection.open(Be3LedgerConnection.Kind.RECOVERY, properties.recovery());
	}

	@Bean
	@ConditionalOnProperty(name = "sai42.analysis-recovery.enabled", havingValue = "true")
	AnalysisItemRecoveryRepository analysisItemRecoveryRepository(@Qualifier("be3LedgerRecovery") Be3LedgerConnection recovery) {
		return new AnalysisItemRecoveryRepository(recovery.named());
	}

	/**
	 * GMS 클라이언트가 요구하는 기본 전송 기록 저장소(11-11). 원장을 거치지 않는 직접 호출을 송신 전에 거절한다.
	 * 운영 분석은 분석 시도마다 원장 경로로만 보낸다({@code LedgerRecordedChatCalls}, 추출은 {@code recordedExtraction}).
	 */
	@Bean
	@ConditionalOnMissingBean(AssessmentWireStore.class)
	@ConditionalOnProperty(name = "sai42.analysis.llm.enabled", havingValue = "true")
	AssessmentWireStore ledgerOnlyWireStore() {
		return new LedgerOnlyWireStore();
	}

	@Bean(destroyMethod = "close")
	@ConditionalOnProperty(name = "sai42.analysis.llm.cost-approval.enabled", havingValue = "true")
	Be3LedgerConnection be3LedgerCostApproval(Be3LedgerConnectionProperties properties) {
		return Be3LedgerConnection.open(Be3LedgerConnection.Kind.COST_APPROVAL, properties.costApproval());
	}
}

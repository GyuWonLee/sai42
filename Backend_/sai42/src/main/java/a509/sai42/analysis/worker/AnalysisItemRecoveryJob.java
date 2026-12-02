package a509.sai42.analysis.worker;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 재시작 복구 실행자(§2). 기본 꺼짐: {@code SAI42_ANALYSISRECOVERY_ENABLED}(= {@code sai42.analysis-recovery.enabled}) 개방은 BE3가 정한다.
 * 유료 호출을 하지 않는다. 송신 중·불명 원장이 있는 항목은 보류로 남기고(비용 승인 또는 원장 정리 대기), 무료 재큐잉 한도를 넘으면 FAILED로 닫는다.
 * 로그에는 항목 ID와 결과 코드만 남긴다.
 */
@Component
@ConditionalOnProperty(name = "sai42.analysis-recovery.enabled", havingValue = "true")
public class AnalysisItemRecoveryJob {

	private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AnalysisItemRecoveryJob.class);

	private final AnalysisItemRecoveryRepository recovery;
	private final int batchSize;
	private final int maxAttempts;
	private final int backoffSeconds;
	private final int legacyGraceSeconds;

	public AnalysisItemRecoveryJob(AnalysisItemRecoveryRepository recovery,
		@Value("${sai42.analysis-recovery.batch-size:20}") int batchSize,
		@Value("${sai42.analysis-recovery.max-attempts:3}") int maxAttempts,
		@Value("${sai42.analysis-recovery.backoff-seconds:60}") int backoffSeconds,
		@Value("${sai42.analysis-recovery.legacy-grace-seconds:300}") int legacyGraceSeconds) {
		if (batchSize < 1 || batchSize > 100 || maxAttempts < 1 || maxAttempts > 10) {
			throw new IllegalArgumentException("Recovery batch/max attempts out of range");
		}
		this.recovery = recovery;
		this.batchSize = batchSize;
		this.maxAttempts = maxAttempts;
		this.backoffSeconds = backoffSeconds;
		this.legacyGraceSeconds = legacyGraceSeconds;
	}

	@Scheduled(fixedDelayString = "${sai42.analysis-recovery.poll-interval:PT60S}")
	public void poll() {
		for (var candidate : recovery.expired(batchSize, legacyGraceSeconds)) {
			try {
				var outcome = recovery.requeue(candidate, maxAttempts, backoffSeconds, legacyGraceSeconds);
				log.info("analysis_item_recovery itemId={} attempt={} outcome={}", candidate.itemId(), candidate.attempt(), outcome);
			} catch (RuntimeException failure) {
				log.error("analysis_item_recovery_failed itemId={} attempt={}", candidate.itemId(), candidate.attempt());
			}
		}
	}
}

package a509.sai42.user.retention;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import a509.sai42.user.retention.RetentionPurgeRepository.Purged;

/**
 * 매일 한 번 보유 기간이 지난 동의 기록(탈퇴 후 1년)·운영 처리 기록(1년)을 지운다(약관 2026-11-11 시행, 개인정보 처리방침 보유 기간).
 * 배치 크기씩 반복하고, 두 표 모두 배치보다 적게 지워지면 멈춘다. 한 번에 너무 오래 돌지 않게 반복 횟수에도 상한을 둔다(남으면 다음 날).
 * 실패는 경고 로그만 남기고 다음 날 다시 한다.
 */
@Component
class RetentionPurgeJob {

	// 한 번 실행에서 부르는 최대 횟수(배치 1000이면 표마다 최대 10만 행)
	static final int MAX_ROUNDS = 100;

	private static final Logger log = LoggerFactory.getLogger(RetentionPurgeJob.class);

	private final RetentionPurgeRepository purges;
	private final boolean enabled;
	private final int batchSize;

	RetentionPurgeJob(RetentionPurgeRepository purges, @Value("${sai42.retention.purge.enabled:true}") boolean enabled,
		@Value("${sai42.retention.purge.batch-size:1000}") int batchSize) {
		this.purges = purges;
		this.enabled = enabled;
		this.batchSize = batchSize;
	}

	@Scheduled(cron = "${sai42.retention.purge.cron:0 20 4 * * *}", zone = "Asia/Seoul")
	void scheduled() {
		try {
			purgeExpired();
		} catch (RuntimeException e) {
			log.warn("보유 기간 지난 기록 파기 실패(다음 날 다시) cause={}", e.getClass().getSimpleName());
		}
	}

	/** @return 이번에 지운 수. 꺼져 있으면 0 */
	Purged purgeExpired() {
		if (!enabled) {
			return new Purged(0, 0);
		}
		int consentEvents = 0, auditLogs = 0;
		for (int round = 0; round < MAX_ROUNDS; round++) {
			Purged purged = purges.purge(batchSize);
			consentEvents += purged.consentEvents();
			auditLogs += purged.auditLogs();
			if (purged.consentEvents() < batchSize && purged.auditLogs() < batchSize) {
				break;
			}
		}
		if (consentEvents > 0 || auditLogs > 0) {
			log.info("보유 기간 지난 기록 파기 consentEvents={} auditLogs={}", consentEvents, auditLogs);
		}
		return new Purged(consentEvents, auditLogs);
	}
}

package a509.sai42.common.idempotency;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 보관 기한이 지난 멱등 키 정리(ERD 142 ix_idem_expiry). 한 번에 batch만큼 지우고, 남으면 다음 주기에 이어서 지운다.
 */
@Component
class IdempotencyCleanupJob {

	private static final Logger log = LoggerFactory.getLogger(IdempotencyCleanupJob.class);
	private static final int BATCH_SIZE = 1000;

	private final IdempotencyService idempotencyService;

	IdempotencyCleanupJob(IdempotencyService idempotencyService) {
		this.idempotencyService = idempotencyService;
	}

	@Scheduled(fixedDelayString = "${sai42.idempotency.cleanup-interval:1h}")
	void purgeExpired() {
		int deleted = idempotencyService.purgeExpired(BATCH_SIZE);
		if (deleted > 0) {
			log.info("만료 멱등 키 정리 count={}", deleted);
		}
	}
}

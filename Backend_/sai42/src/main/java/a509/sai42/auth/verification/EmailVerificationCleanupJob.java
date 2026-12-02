package a509.sai42.auth.verification;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 절대 수명(30분)이 지난 가입 인증 challenge 정리. 한 번에 batch만큼 지우고 남으면 다음 주기에 이어서 지운다.
 */
@Component
class EmailVerificationCleanupJob {

	private static final Logger log = LoggerFactory.getLogger(EmailVerificationCleanupJob.class);
	private static final int BATCH_SIZE = 1000;

	private final EmailVerificationService service;

	EmailVerificationCleanupJob(EmailVerificationService service) {
		this.service = service;
	}

	@Scheduled(fixedDelayString = "${sai42.auth.email-verification.cleanup-interval:10m}")
	void purgeExpired() {
		int deleted = service.purgeExpired(BATCH_SIZE);
		if (deleted > 0) {
			log.info("만료 가입 인증 정리 count={}", deleted);
		}
	}
}

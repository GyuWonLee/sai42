package a509.sai42.company.affiliation;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Limit;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 제출 기한({@link AffiliationDeadlines})이 지난 소속 확인 요청을 EXPIRED로 닫는다(API 명세 4.2·6.6).
 * 재제출 요청 뒤 다시 내지 않은 요청의 보관 서류가 계속 남지 않게 한다. 요청마다 따로 처리해 하나가 실패해도 나머지는 계속한다.
 */
@Component
class AffiliationExpiryJob {

	private static final Logger log = LoggerFactory.getLogger(AffiliationExpiryJob.class);
	private static final int BATCH_SIZE = 50;

	private final CompanyAffiliationRequestRepository requests;
	private final AffiliationVerificationService verifications;
	private final AffiliationDeadlines deadlines;
	private final Clock clock;

	AffiliationExpiryJob(CompanyAffiliationRequestRepository requests, AffiliationVerificationService verifications,
		AffiliationDeadlines deadlines, Clock clock) {
		this.requests = requests;
		this.verifications = verifications;
		this.deadlines = deadlines;
		this.clock = clock;
	}

	@Scheduled(fixedDelayString = "${sai42.affiliation.expiry-interval:1h}")
	void run() {
		int expired = expireDue();
		if (expired > 0) {
			log.info("제출 기한이 지난 소속 확인 요청 만료 expired={}", expired);
		}
	}

	/**
	 * 한 번에 최대 {@value #BATCH_SIZE}건.
	 *
	 * @return 만료한 요청 수
	 */
	int expireDue() {
		Instant now = clock.instant();
		int expired = 0;
		for (UUID id : requests.findOverdueIds(deadlines.documentsRequiredBefore(now),
			deadlines.resubmissionRequestedBefore(now), Limit.of(BATCH_SIZE))) {
			try {
				if (verifications.expireIfDue(id)) {
					expired++;
				}
			} catch (RuntimeException e) {
				log.warn("소속 확인 요청을 만료하지 못했습니다(다음 실행에서 다시): requestId={} cause={}", id,
					e.getClass().getSimpleName());
			}
		}
		return expired;
	}
}

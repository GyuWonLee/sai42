package a509.sai42.company.abandonment;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.company.abandonment.CompanyAbandonmentRepository.Pending;

/**
 * 보관 기간이 지난 정리 대기 기업을 주기마다 정리한다. 기업마다 별도 트랜잭션이고, 실패한 기업은 되돌린 뒤 시도 수·오류 종류를
 * 남기고 재시도 간격 뒤 다시 한다(운영에서 분석 무효화 연결 전이면 계속 대기). 테스트는 {@link #runOnce()}를 직접 호출한다.
 */
@Component
public class CompanyAbandonmentCleanupJob {

	private static final Logger log = LoggerFactory.getLogger(CompanyAbandonmentCleanupJob.class);

	private final CompanyAbandonmentRepository abandonments;
	private final CompanyAbandonmentCleanup cleanup;
	private final CompanyAbandonmentProperties properties;
	private final TransactionTemplate transactions;
	private final Clock clock;

	public CompanyAbandonmentCleanupJob(CompanyAbandonmentRepository abandonments, CompanyAbandonmentCleanup cleanup,
		CompanyAbandonmentProperties properties, TransactionTemplate transactions, Clock clock) {
		this.abandonments = abandonments;
		this.cleanup = cleanup;
		this.properties = properties;
		this.transactions = transactions;
		this.clock = clock;
	}

	@Scheduled(fixedDelayString = "${sai42.company.abandonment.interval:1h}")
	public void runOnce() {
		Instant now = now();
		List<Pending> due = transactions.execute(status -> abandonments.claimDue(now,
			now.minus(properties.retention()), now.plus(properties.lease()), properties.batchSize()));
		for (Pending pending : due) {
			try {
				transactions.executeWithoutResult(status -> cleanup.cleanUp(pending.companyId(), now()));
			} catch (RuntimeException e) {
				String error = e instanceof BusinessException business ? business.getErrorCode().code()
					: e.getClass().getSimpleName();
				log.warn("이탈 기업 자료 정리 실패(다음 주기에 다시) cleanupId={} error={}", pending.id(), error);
				transactions.executeWithoutResult(status -> abandonments.recordFailure(pending.id(), error,
					now().plus(properties.retryBackoff())));
			}
		}
	}

	private Instant now() {
		return clock.instant().truncatedTo(ChronoUnit.MICROS);
	}
}

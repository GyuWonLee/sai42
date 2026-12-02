package a509.sai42.company.document.processing;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.function.BooleanSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 처리 작업(파싱·추출)이 함께 쓰는 짧은 쓰기 트랜잭션과 현재 시각. 점유를 잃어 쓰지 못하면 다른 작업이 이어서 처리한다.
 */
@Component
class ProcessingWrites {

	private static final Logger log = LoggerFactory.getLogger(ProcessingWrites.class);

	private final TransactionTemplate transactions;
	private final Clock clock;

	ProcessingWrites(TransactionTemplate transactions, Clock clock) {
		this.transactions = transactions;
		this.clock = clock;
	}

	/**
	 * @return 썼으면 true. 점유를 잃었으면 false
	 */
	boolean write(BooleanSupplier statement) {
		boolean written = Boolean.TRUE.equals(transactions.execute(status -> statement.getAsBoolean()));
		if (!written) {
			log.info("기업 문서 처리 시도의 점유를 잃어 기록하지 않았습니다(다른 작업이 이어서 처리)");
		}
		return written;
	}

	Instant now() {
		return clock.instant().truncatedTo(ChronoUnit.MICROS);
	}
}

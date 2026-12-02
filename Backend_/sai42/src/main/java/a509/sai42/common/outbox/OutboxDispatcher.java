package a509.sai42.common.outbox;

import java.lang.management.ManagementFactory;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.logging.MdcKeys;
import a509.sai42.common.logging.MdcScope;

/**
 * outbox 공통 발송기(API 명세 10.3, ERD 138·139). 테이블·엔티티는 각 모듈이 갖고 발송 흐름은 이 클래스를 상속해 쓴다.
 *
 * 1. 선점: 짧은 트랜잭션에서 QUEUED·재시도 시각 도래 행을 FOR UPDATE SKIP LOCKED로 잡아 DELIVERING + lease를 기록하고 커밋한다.
 * 2. 호출: 트랜잭션 밖에서 deliver()를 호출한다. 재분석 접수는 `reanalysis` 모듈의 별도 트랜잭션에서 커밋된다.
 * 3. 결과: 새 트랜잭션에서 lease_token이 내 것일 때만 기록한다. 다르면(회수돼 다른 인스턴스가 가져감) 버린다.
 *    실패는 시도 횟수를 세고 상한이면 FAILED, 받는 쪽 미준비({@link OutboxNotReadyException})는 세지 않고 QUEUED로 기다린다.
 *    같은 dispatchRequestId 재전송은 `reanalysis` 모듈이 DUPLICATE로 처리하므로 안전하다.
 *
 * <pre>
 * &#64;Component
 * class CompanyOutboxDispatcher extends OutboxDispatcher {
 *     CompanyOutboxDispatcher(OutboxSupport support, ReanalysisRequestService reanalysis) {
 *         super(support, "company_outbox_events");
 *         ...
 *     }
 *     &#64;Override protected OutboxDelivery deliver(OutboxMessage message) { ...재분석 접수 호출... }
 *     &#64;Scheduled(fixedDelayString = "${sai42.outbox.dispatch-interval:5s}") void dispatch() { dispatchBatch(); }
 *     &#64;Scheduled(fixedDelayString = "${sai42.outbox.recover-interval:60s}") void recover() { recoverExpiredLeases(); }
 * }
 * </pre>
 */
public abstract class OutboxDispatcher {

	private static final Logger log = LoggerFactory.getLogger(OutboxDispatcher.class);
	private static final Pattern TABLE_NAME = Pattern.compile("^[a-z][a-z0-9_]{0,62}$");
	private static final int MAX_ERROR_LENGTH = 2000;
	// 미준비 기록의 last_error 머리말. 뒤에 "<코드>: <원인>"이 온다(판단은 isNotReady로만)
	private static final String NOT_READY_PREFIX = "NOT_READY ";
	private static final Duration NOT_READY_WARNING_AGE = Duration.ofHours(24);
	// UPDATE ... FROM picked에서 id가 겹치므로 outbox 별칭을 붙인다.
	private static final String RETURNING_COLUMNS = """
		outbox.id, outbox.producer, outbox.event_type, outbox.aggregate_type, outbox.aggregate_id, outbox.company_id,
		outbox.opportunity_id, outbox.data_basis, outbox.requested_by_user_id, outbox.trigger_type, outbox.change_type,
		outbox.source_profile_version, outbox.source_notice_version_no, outbox.payload_json::text AS payload_json,
		outbox.occurred_at, outbox.attempt_count, outbox.max_attempts, outbox.lease_token""";

	private final OutboxSupport support;
	private final JdbcTemplate jdbcTemplate;
	private final TransactionTemplate newTransaction;
	private final String table;
	private final String leaseOwner;
	// 준비 전 대기 로그를 한 번만 남긴다(준비되면 다시 대기할 때 또 남긴다)
	private volatile boolean waiting;

	protected OutboxDispatcher(OutboxSupport support, String table) {
		this.support = support;
		this.jdbcTemplate = support.jdbcTemplate();
		this.newTransaction = new TransactionTemplate(support.transactionManager());
		this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
		this.table = requireTableName(table);
		this.leaseOwner = ManagementFactory.getRuntimeMXBean().getName() + "/" + table;
	}

	/**
	 * 재분석 접수를 호출한다. 실패하면 예외를 던진다(재시도 대상, 시도 횟수를 센다).
	 * 받는 쪽이 아직 준비 전이면 {@link OutboxNotReadyException}을 던진다(횟수를 세지 않고 기다린다).
	 */
	protected abstract OutboxDelivery deliver(OutboxMessage message);

	/**
	 * 받는 쪽(재분석 접수)이 준비됐는지. false면 행을 선점하지 않아 QUEUED·시도 횟수가 그대로 남는다.
	 */
	protected boolean isReady() {
		return true;
	}

	/**
	 * 선점 대상 행의 추가 SQL 조건(고정 문자열, 사용자 입력 금지). 기본은 조건 없음({@code TRUE}).
	 * 받는 쪽이 아직 받지 못하는 종류의 행을 QUEUED로 남겨 두는 데 쓴다(예: 받는 쪽 접수 API가 아직 운영에 없을 때).
	 */
	protected String claimCondition() {
		return "TRUE";
	}

	/**
	 * 한 번 선점해 발송하고 처리한 행 수를 돌려준다. 스케줄러에서 호출한다.
	 */
	public int dispatchBatch() {
		if (TransactionSynchronizationManager.isActualTransactionActive()) {
			throw new IllegalStateException("outbox 발송은 트랜잭션 밖에서 실행해야 합니다.");
		}
		if (!isReady()) {
			if (!waiting) {
				log.info("outbox 발송 대기(접수 쪽 준비 전, 행은 QUEUED 유지) table={}", table);
				waiting = true;
			}
			return 0;
		}
		waiting = false;
		List<OutboxMessage> messages = claim();
		for (OutboxMessage message : messages) {
			dispatch(message);
		}
		return messages.size();
	}

	/**
	 * lease가 만료된 DELIVERING 행을 QUEUED로 되돌린다. 실패 횟수는 늘리지 않는다.
	 */
	public int recoverExpiredLeases() {
		Integer recovered = newTransaction.execute(status -> jdbcTemplate.update("""
				UPDATE %s
				SET delivery_status = 'QUEUED', lease_owner = NULL, lease_token = NULL, lease_expires_at = NULL
				WHERE delivery_status = 'DELIVERING' AND lease_expires_at < ?
				""".formatted(table), Timestamp.from(now())));
		int count = recovered == null ? 0 : recovered;
		if (count > 0) {
			log.warn("outbox lease 만료 회수 table={} count={}", table, count);
		}
		return count;
	}

	List<OutboxMessage> claim() {
		Instant now = now();
		List<OutboxMessage> claimed = newTransaction.execute(status -> jdbcTemplate.query("""
				WITH picked AS (
				    SELECT id FROM %1$s
				    WHERE delivery_status = 'QUEUED' AND (next_retry_at IS NULL OR next_retry_at <= ?) AND (%3$s)
				    ORDER BY created_at
				    LIMIT ?
				    FOR UPDATE SKIP LOCKED
				)
				UPDATE %1$s AS outbox
				SET delivery_status = 'DELIVERING', lease_owner = ?, lease_token = gen_random_uuid(), lease_expires_at = ?
				FROM picked
				WHERE outbox.id = picked.id
				RETURNING %2$s
				""".formatted(table, RETURNING_COLUMNS, claimCondition()),
			this::mapMessage,
			Timestamp.from(now), support.properties().batchSize(), leaseOwner,
			Timestamp.from(now.plus(support.properties().lease()))));
		return claimed == null ? List.of() : claimed;
	}

	private void dispatch(OutboxMessage message) {
		try (MdcScope scope = MdcScope.with(MdcKeys.EVENT_ID, message.id())
			.and(MdcKeys.DISPATCH_REQUEST_ID, message.id())) {
			OutboxDelivery delivery;
			try {
				delivery = deliver(message);
			} catch (RuntimeException e) {
				OutboxNotReadyException notReady = OutboxNotReadyException.find(e);
				if (notReady != null) {
					recordNotReady(message, notReady);
				} else {
					recordFailure(message, e);
				}
				return;
			}
			recordSuccess(message, delivery);
		}
	}

	private void recordSuccess(OutboxMessage message, OutboxDelivery delivery) {
		Integer updated = newTransaction.execute(status -> jdbcTemplate.update("""
				UPDATE %s
				SET delivery_status = 'DELIVERED', analysis_job_id = ?, disposition = ?, delivered_at = ?,
				    lease_owner = NULL, lease_token = NULL, lease_expires_at = NULL
				WHERE id = ? AND lease_token = ? AND delivery_status = 'DELIVERING'
				""".formatted(table),
			delivery.analysisJobId(), delivery.disposition(), Timestamp.from(now()), message.id(),
			message.leaseToken()));
		if (updated == null || updated == 0) {
			log.info("outbox 결과 폐기: lease가 회수됨 table={}", table);
			return;
		}
		log.info("outbox 전달 완료 table={} analysisJobId={} disposition={}", table, delivery.analysisJobId(),
			delivery.disposition());
	}

	private void recordFailure(OutboxMessage message, RuntimeException e) {
		int failedAttempts = message.attemptCount() + 1;
		boolean exhausted = failedAttempts >= message.maxAttempts();
		String error = truncate(support.masker().maskText(e.getClass().getSimpleName() + ": " + e.getMessage()));
		Instant nextRetryAt = exhausted ? null : now().plus(support.properties().backoffAfter(failedAttempts));
		Integer updated = newTransaction.execute(status -> jdbcTemplate.update("""
				UPDATE %s
				SET attempt_count = attempt_count + 1, last_error = ?, next_retry_at = ?,
				    delivery_status = ?, lease_owner = NULL, lease_token = NULL, lease_expires_at = NULL
				WHERE id = ? AND lease_token = ? AND delivery_status = 'DELIVERING'
				""".formatted(table),
			error, nextRetryAt == null ? null : Timestamp.from(nextRetryAt), exhausted ? "FAILED" : "QUEUED",
			message.id(), message.leaseToken()));
		if (updated == null || updated == 0) {
			log.info("outbox 실패 기록 폐기: lease가 회수됨 table={}", table);
			return;
		}
		if (exhausted) {
			// 운영 경고(API 명세 10.3): 재시도 한도 초과, 운영 재처리 대상
			log.error("outbox 재시도 한도 초과 table={} attempts={} error={}", table, failedAttempts, error);
		} else {
			log.warn("outbox 전달 실패 table={} attempts={} nextRetryAt={} error={}", table, failedAttempts,
				nextRetryAt, error);
		}
	}

	/**
	 * 받는 쪽이 아직 준비 전이라 거절했다. 실패로 세지 않고(attempt_count 그대로) QUEUED로 되돌린다. 다음 시도는 이벤트 나이
	 * (occurred_at, outbox 기록과 같은 트랜잭션에 정한 시각)만큼 뒤(하한 backoffBase, 상한 backoffMax)라 오래 기다릴수록 간격이
	 * 늘어난다. 24시간을 넘으면 운영 경고를 남긴다.
	 */
	private void recordNotReady(OutboxMessage message, OutboxNotReadyException e) {
		String error = truncate(support.masker().maskText(NOT_READY_PREFIX + e.getMessage()));
		Instant now = now();
		Duration age = Duration.between(message.occurredAt(), now);
		Instant nextRetryAt = now.plus(support.properties().notReadyWait(age));
		Integer updated = newTransaction.execute(status -> jdbcTemplate.update("""
				UPDATE %s
				SET last_error = ?, next_retry_at = ?,
				    delivery_status = 'QUEUED', lease_owner = NULL, lease_token = NULL, lease_expires_at = NULL
				WHERE id = ? AND lease_token = ? AND delivery_status = 'DELIVERING'
				""".formatted(table),
			error, Timestamp.from(nextRetryAt), message.id(), message.leaseToken()));
		if (updated == null || updated == 0) {
			log.info("outbox 미준비 기록 폐기: lease가 회수됨 table={}", table);
			return;
		}
		if (age.compareTo(NOT_READY_WARNING_AGE) > 0) {
			// 운영 경고(API 명세 10.3): 원천이 하루 넘게 준비되지 않음. 실패로 닫지 않고 계속 기다린다
			log.warn("outbox 준비 안 됨 24시간 초과 table={} reason={} ageHours={} nextRetryAt={}", table, e.reason(),
				age.toHours(), nextRetryAt);
		} else {
			log.info("outbox 준비 안 됨, 대기 table={} reason={} ageSeconds={} nextRetryAt={}", table, e.reason(),
				age.toSeconds(), nextRetryAt);
		}
	}

	/**
	 * last_error가 미준비 대기 기록인지(공통 발송기가 남긴 형식 "NOT_READY &lt;코드&gt;: &lt;원인&gt;"). 운영 목록 표시에 쓴다.
	 */
	public static boolean isNotReady(String lastError) {
		return lastError != null && lastError.startsWith(NOT_READY_PREFIX);
	}

	/**
	 * 테이블 이름 검사(소문자·숫자·밑줄, 63자 이하). SQL에 이름을 넣는 공용 경로가 같이 쓴다.
	 */
	static String requireTableName(String table) {
		if (table == null || !TABLE_NAME.matcher(table).matches()) {
			throw new IllegalArgumentException("잘못된 outbox 테이블 이름: " + table);
		}
		return table;
	}

	private OutboxMessage mapMessage(ResultSet rs, int rowNum) throws SQLException {
		return new OutboxMessage(
			rs.getObject("id", UUID.class),
			rs.getString("producer"),
			rs.getString("event_type"),
			rs.getString("aggregate_type"),
			rs.getObject("aggregate_id", UUID.class),
			rs.getObject("company_id", UUID.class),
			rs.getObject("opportunity_id", UUID.class),
			rs.getString("data_basis"),
			rs.getObject("requested_by_user_id", UUID.class),
			rs.getString("trigger_type"),
			rs.getString("change_type"),
			(Long)rs.getObject("source_profile_version"),
			(Long)rs.getObject("source_notice_version_no"),
			rs.getString("payload_json"),
			rs.getTimestamp("occurred_at").toInstant(),
			rs.getInt("attempt_count"),
			rs.getInt("max_attempts"),
			rs.getObject("lease_token", UUID.class));
	}

	private Instant now() {
		return Instant.now(support.clock()).truncatedTo(ChronoUnit.MICROS);
	}

	private static String truncate(String value) {
		return value.length() <= MAX_ERROR_LENGTH ? value : value.substring(0, MAX_ERROR_LENGTH);
	}
}

package a509.sai42.common.idempotency;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.idempotency.ClaimResult.Claim;
import a509.sai42.common.idempotency.ClaimResult.Claimed;
import a509.sai42.common.idempotency.ClaimResult.Replay;

/**
 * 멱등 키 처리(API 명세 3.7, ERD 142).
 *
 * 1. claim: 업무 처리·외부 파일 저장 전에 별도 트랜잭션으로 PROCESSING을 커밋해 동시 요청 중 하나만 통과시킨다.
 * 2. complete: 업무 트랜잭션 안에서 호출한다. lease_token·version이 내 것일 때만 COMPLETED로 바꾸고, 아니면 업무까지 롤백한다.
 * 3. fail: 업무 실패 시 별도 트랜잭션으로 FAILED 처리해 같은 키로 다시 시도할 수 있게 한다. 내 lease일 때만 반영한다.
 *
 * 보통은 IdempotencyExecutor로 감싸 쓴다.
 */
@Service
@EnableConfigurationProperties(IdempotencyService.IdempotencyProperties.class)
public class IdempotencyService {

	private static final Duration RETENTION = Duration.ofHours(24);

	private final JdbcTemplate jdbcTemplate;
	private final TransactionTemplate newTransaction;
	private final IdempotencyProperties properties;
	private final Clock clock;

	public IdempotencyService(JdbcTemplate jdbcTemplate, PlatformTransactionManager transactionManager,
		IdempotencyProperties properties, Clock clock) {
		this.jdbcTemplate = jdbcTemplate;
		this.newTransaction = new TransactionTemplate(transactionManager);
		this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
		this.properties = properties;
		this.clock = clock;
	}

	public ClaimResult claim(IdempotencyScope scope, String requestHash) {
		return newTransaction.execute(status -> {
			Instant now = now();
			UUID recordId = IdGenerator.newId();
			UUID leaseToken = UUID.randomUUID();
			int inserted = jdbcTemplate.update("""
					INSERT INTO idempotency_keys (id, caller_id, http_method, normalized_path, idempotency_key,
					                              request_hash, operation_status, lease_token, lease_expires_at)
					VALUES (?, ?, ?, ?, ?, ?, 'PROCESSING', ?, ?)
					ON CONFLICT (caller_id, http_method, normalized_path, idempotency_key) DO NOTHING
					""",
				recordId, scope.callerId(), scope.httpMethod(), scope.normalizedPath(), scope.key(), requestHash,
				leaseToken, Timestamp.from(now.plus(properties.lease())));
			if (inserted == 1) {
				return new Claimed(new Claim(recordId, leaseToken, 0));
			}
			return resolveExisting(scope, requestHash, now);
		});
	}

	@Transactional(propagation = Propagation.MANDATORY)
	public void complete(Claim claim, String resourceType, UUID resourceId, int responseStatus) {
		finish(claim, resourceType, resourceId, responseStatus, false);
	}

	/**
	 * 비동기 업무(문서 처리 등)를 접수한 경우. 실제 업무가 끝날 때 markAsyncFinished로 보관 기한을 정한다(ERD 142).
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public void completeAsync(Claim claim, String resourceType, UUID resourceId, int responseStatus) {
		finish(claim, resourceType, resourceId, responseStatus, true);
	}

	// 실패한 키도 같은 키 재시도를 위해 보관 기간만큼 남기고, 이후 정리 대상이 된다.
	public void fail(Claim claim) {
		newTransaction.executeWithoutResult(status -> jdbcTemplate.update("""
				UPDATE idempotency_keys
				SET operation_status = 'FAILED', expires_at = ?, lease_token = NULL, lease_expires_at = NULL,
				    version = version + 1
				WHERE id = ? AND operation_status = 'PROCESSING' AND lease_token = ? AND version = ?
				""", Timestamp.from(now().plus(RETENTION)), claim.recordId(), claim.leaseToken(), claim.version()));
	}

	/**
	 * 비동기 업무 종료 이벤트와 같은 트랜잭션에서 호출한다. 종료 시각부터 최소 24시간 보관한다.
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public void markAsyncFinished(String resourceType, UUID resourceId, Instant finishedAt) {
		jdbcTemplate.update("""
				UPDATE idempotency_keys
				SET expires_at = GREATEST(?, completed_at) + interval '24 hours'
				WHERE resource_type = ? AND resource_id = ? AND operation_status = 'COMPLETED' AND expires_at IS NULL
				""", Timestamp.from(finishedAt), resourceType, resourceId);
	}

	/**
	 * 보관 기한이 지난 키를 지운다. 정리 스케줄러(IdempotencyCleanupJob)가 호출한다.
	 * - COMPLETED·FAILED: expires_at이 지난 행. 비동기 업무가 끝나지 않은 COMPLETED는 expires_at이 NULL이라 지우지 않는다(ERD 142).
	 * - PROCESSING: lease가 만료된 지 보관 기간이 지난 행. 완료 기록은 업무와 함께 커밋되므로 업무도 커밋되지 않은 상태다.
	 */
	public int purgeExpired(int batchSize) {
		Instant now = now();
		Integer deleted = newTransaction.execute(status -> jdbcTemplate.update("""
				DELETE FROM idempotency_keys
				WHERE id IN (
				    SELECT id FROM idempotency_keys
				    WHERE expires_at < ?
				       OR (operation_status = 'PROCESSING' AND lease_expires_at < ?)
				    LIMIT ?
				)
				""", Timestamp.from(now), Timestamp.from(now.minus(RETENTION)), batchSize));
		return deleted == null ? 0 : deleted;
	}

	private ClaimResult resolveExisting(IdempotencyScope scope, String requestHash, Instant now) {
		List<ExistingKey> rows = jdbcTemplate.query("""
				SELECT id, request_hash, operation_status, resource_type, resource_id, response_status,
				       expires_at, lease_expires_at, version
				FROM idempotency_keys
				WHERE caller_id = ? AND http_method = ? AND normalized_path = ? AND idempotency_key = ?
				FOR UPDATE
				""",
			(rs, rowNum) -> new ExistingKey(
				rs.getObject("id", UUID.class),
				rs.getString("request_hash"),
				rs.getString("operation_status"),
				rs.getString("resource_type"),
				rs.getObject("resource_id", UUID.class),
				(Integer)rs.getObject("response_status"),
				toInstant(rs.getTimestamp("expires_at")),
				toInstant(rs.getTimestamp("lease_expires_at")),
				rs.getLong("version")),
			scope.callerId(), scope.httpMethod(), scope.normalizedPath(), scope.key());
		ExistingKey existing = rows.getFirst();

		// 보관 기한이 지난 키는 정리 전이라도 없는 키로 보고 새 요청으로 선점한다(본문이 달라도 된다).
		if (existing.expiresAt() != null && !existing.expiresAt().isAfter(now)) {
			return reclaim(existing, requestHash, now);
		}
		if (!existing.requestHash().equals(requestHash)) {
			throw new BusinessException(CommonErrorCode.IDEMPOTENCY_KEY_REUSED);
		}
		if ("COMPLETED".equals(existing.status())) {
			return new Replay(existing.resourceType(), existing.resourceId(), existing.responseStatus());
		}
		boolean leaseActive = existing.leaseExpiresAt() != null && existing.leaseExpiresAt().isAfter(now);
		if ("PROCESSING".equals(existing.status()) && leaseActive) {
			throw new BusinessException(CommonErrorCode.DUPLICATE_REQUEST, "같은 요청을 처리하고 있습니다. 잠시 후 다시 시도해 주세요.");
		}
		// FAILED 또는 lease가 만료된 PROCESSING. 완료 기록은 업무 트랜잭션과 함께 커밋되므로
		// PROCESSING으로 남았다면 업무가 커밋되지 않은 것이다. 새 lease로 다시 선점한다.
		// 이전 요청이 아직 실행 중이어도 lease_token이 바뀌어 그쪽 complete는 거절된다.
		return reclaim(existing, requestHash, now);
	}

	private Claimed reclaim(ExistingKey existing, String requestHash, Instant now) {
		UUID leaseToken = UUID.randomUUID();
		jdbcTemplate.update("""
				UPDATE idempotency_keys
				SET operation_status = 'PROCESSING', request_hash = ?, resource_type = NULL, resource_id = NULL,
				    response_status = NULL, completed_at = NULL, expires_at = NULL,
				    lease_token = ?, lease_expires_at = ?, version = version + 1
				WHERE id = ? AND version = ?
				""", requestHash, leaseToken, Timestamp.from(now.plus(properties.lease())), existing.id(),
			existing.version());
		return new Claimed(new Claim(existing.id(), leaseToken, existing.version() + 1));
	}

	private void finish(Claim claim, String resourceType, UUID resourceId, int responseStatus, boolean async) {
		Instant now = now();
		int updated = jdbcTemplate.update("""
				UPDATE idempotency_keys
				SET operation_status = 'COMPLETED', resource_type = ?, resource_id = ?, response_status = ?,
				    completed_at = ?, expires_at = ?, lease_token = NULL, lease_expires_at = NULL, version = version + 1
				WHERE id = ? AND operation_status = 'PROCESSING' AND lease_token = ? AND version = ?
				""",
			resourceType, resourceId, responseStatus, Timestamp.from(now),
			async ? null : Timestamp.from(now.plus(RETENTION)),
			claim.recordId(), claim.leaseToken(), claim.version());
		if (updated != 1) {
			// lease가 만료돼 다른 요청이 가져갔다. 예외로 업무 저장까지 롤백한다.
			throw new BusinessException(CommonErrorCode.DUPLICATE_REQUEST, "요청 처리 시간이 초과되었습니다. 다시 시도해 주세요.");
		}
	}

	private Instant now() {
		return Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
	}

	private static Instant toInstant(Timestamp timestamp) {
		return timestamp == null ? null : timestamp.toInstant();
	}

	private record ExistingKey(UUID id, String requestHash, String status, String resourceType, UUID resourceId,
		Integer responseStatus, Instant expiresAt, Instant leaseExpiresAt, long version) {
	}

	/**
	 * @param lease 선점 유지 시간. 업무 트랜잭션(파일 저장 포함) 최대 시간보다 길게 잡는다.
	 */
	@ConfigurationProperties(prefix = "sai42.idempotency")
	public record IdempotencyProperties(Duration lease) {

		public IdempotencyProperties {
			lease = lease == null ? Duration.ofMinutes(2) : lease;
		}
	}
}

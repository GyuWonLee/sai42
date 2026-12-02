package a509.sai42.common.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.idempotency.ClaimResult.Claim;
import a509.sai42.common.idempotency.ClaimResult.Claimed;
import a509.sai42.common.idempotency.ClaimResult.Replay;
import a509.sai42.support.IntegrationTest;

@IntegrationTest
class IdempotencyServiceTest {

	private static final String HASH = "hash-a";

	@Autowired
	IdempotencyService service;

	@Autowired
	IdempotencyExecutor executor;

	@Autowired
	JdbcTemplate jdbcTemplate;

	@Autowired
	TransactionTemplate transactionTemplate;

	@Test
	void 처리_중인_같은_키는_409_DUPLICATE_REQUEST다() {
		IdempotencyScope scope = newScope();
		assertThat(service.claim(scope, HASH)).isInstanceOf(Claimed.class);

		assertThatThrownBy(() -> service.claim(scope, HASH))
			.isInstanceOfSatisfying(BusinessException.class,
				e -> assertThat(e.getErrorCode()).isEqualTo(CommonErrorCode.DUPLICATE_REQUEST));
	}

	@Test
	void 동시에_같은_키로_요청하면_하나만_선점한다() throws Exception {
		IdempotencyScope scope = newScope();
		int threads = 8;
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		CountDownLatch ready = new CountDownLatch(1);
		List<Future<Boolean>> futures = new ArrayList<>();
		for (int i = 0; i < threads; i++) {
			Callable<Boolean> task = () -> {
				ready.await();
				try {
					return service.claim(scope, HASH) instanceof Claimed;
				} catch (BusinessException e) {
					return false;
				}
			};
			futures.add(pool.submit(task));
		}
		ready.countDown();

		long claimed = 0;
		for (Future<Boolean> future : futures) {
			if (future.get()) {
				claimed++;
			}
		}
		pool.shutdown();
		assertThat(claimed).isEqualTo(1);
	}

	@Test
	void 완료된_키를_같은_본문으로_다시_보내면_리소스_ID를_돌려준다() {
		IdempotencyScope scope = newScope();
		Claim claim = claimed(scope);
		UUID resourceId = UUID.randomUUID();
		transactionTemplate.executeWithoutResult(status -> service.complete(claim, "COMPANY_DOCUMENT", resourceId, 202));

		ClaimResult result = service.claim(scope, HASH);

		assertThat(result).isEqualTo(new Replay("COMPANY_DOCUMENT", resourceId, 202));
		assertThat(jdbcTemplate.queryForObject(
			"SELECT expires_at >= completed_at + interval '24 hours' FROM idempotency_keys WHERE id = ?",
			Boolean.class, claim.recordId())).isTrue();
	}

	@Test
	void 같은_키를_다른_본문에_쓰면_409_IDEMPOTENCY_KEY_REUSED다() {
		IdempotencyScope scope = newScope();
		Claim claim = claimed(scope);
		transactionTemplate.executeWithoutResult(status -> service.complete(claim, "USER", UUID.randomUUID(), 201));

		assertThatThrownBy(() -> service.claim(scope, "hash-b"))
			.isInstanceOfSatisfying(BusinessException.class,
				e -> assertThat(e.getErrorCode()).isEqualTo(CommonErrorCode.IDEMPOTENCY_KEY_REUSED));
	}

	@Test
	void lease가_만료돼_다른_요청이_가져가면_이전_요청의_완료와_업무_저장은_롤백된다() {
		IdempotencyScope scope = newScope();
		Claim first = claimed(scope);
		expireLease(first);
		Claim second = claimed(scope);

		UUID businessId = UUID.randomUUID();
		assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
			insertBusinessRow(businessId);
			service.complete(first, "TEST", businessId, 201);
		})).isInstanceOf(BusinessException.class);

		assertThat(businessRowExists(businessId)).isFalse();
		transactionTemplate.executeWithoutResult(status -> service.complete(second, "TEST", UUID.randomUUID(), 201));
	}

	@Test
	void 업무가_실패하면_FAILED가_되고_같은_키로_다시_시도할_수_있다() {
		IdempotencyScope scope = newScope();

		assertThatThrownBy(() -> executor.execute(scope, HASH,
			claim -> {
				throw new IllegalStateException("업무 실패");
			},
			replay -> "replay")).isInstanceOf(IllegalStateException.class);
		assertThat(status(scope)).isEqualTo("FAILED");

		String result = executor.execute(scope, HASH,
			claim -> transactionTemplate.execute(status -> {
				service.complete(claim, "TEST", UUID.randomUUID(), 201);
				return "created";
			}),
			replay -> "replay");
		assertThat(result).isEqualTo("created");
		String replayed = executor.execute(scope, HASH, claim -> "created-again", replay -> "replay");
		assertThat(replayed).isEqualTo("replay");
	}

	@Test
	void 비동기_업무는_종료_후에_보관_기한을_정한다() {
		IdempotencyScope scope = newScope();
		Claim claim = claimed(scope);
		UUID jobId = UUID.randomUUID();
		transactionTemplate.executeWithoutResult(status -> service.completeAsync(claim, "DOCUMENT_JOB", jobId, 202));
		assertThat(expiresAt(claim)).isNull();

		transactionTemplate.executeWithoutResult(
			status -> service.markAsyncFinished("DOCUMENT_JOB", jobId, Instant.now()));

		assertThat(expiresAt(claim)).isNotNull();
	}

	@Test
	void 보관_기한이_지난_완료_키는_Replay하지_않고_새_요청으로_선점한다() {
		IdempotencyScope scope = newScope();
		Claim claim = claimed(scope);
		transactionTemplate.executeWithoutResult(status -> service.complete(claim, "TEST", UUID.randomUUID(), 201));
		expireRetention(claim);

		ClaimResult result = service.claim(scope, "hash-new-body");

		assertThat(result).isInstanceOf(Claimed.class);
		Map<String, Object> row = jdbcTemplate.queryForMap(
			"SELECT operation_status, request_hash, resource_id, expires_at FROM idempotency_keys WHERE id = ?",
			claim.recordId());
		assertThat(row.get("operation_status")).isEqualTo("PROCESSING");
		assertThat(row.get("request_hash")).isEqualTo("hash-new-body");
		assertThat(row.get("resource_id")).isNull();
		assertThat(row.get("expires_at")).isNull();
	}

	@Test
	void 정리_작업은_보관_기한이_지난_키만_지운다() {
		Claim expiredCompleted = claimed(newScope());
		transactionTemplate.executeWithoutResult(
			status -> service.complete(expiredCompleted, "TEST", UUID.randomUUID(), 201));
		expireRetention(expiredCompleted);

		Claim expiredFailed = claimed(newScope());
		service.fail(expiredFailed);
		expireRetention(expiredFailed);

		Claim fresh = claimed(newScope());
		transactionTemplate.executeWithoutResult(status -> service.complete(fresh, "TEST", UUID.randomUUID(), 201));

		Claim asyncRunning = claimed(newScope());
		transactionTemplate.executeWithoutResult(
			status -> service.completeAsync(asyncRunning, "JOB", UUID.randomUUID(), 202));

		service.purgeExpired(1000);

		assertThat(exists(expiredCompleted)).isFalse();
		assertThat(exists(expiredFailed)).isFalse();
		assertThat(exists(fresh)).isTrue();
		assertThat(exists(asyncRunning)).isTrue();
	}

	@Test
	void 트랜잭션_안에서_실행기를_호출하면_거절한다() {
		assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(
			status -> executor.execute(newScope(), HASH, claim -> "x", replay -> "y")))
			.isInstanceOf(IllegalStateException.class);
	}

	@Test
	void 멱등_키_형식이_틀리면_400이다() {
		assertThatThrownBy(() -> IdempotencyScope.of(UUID.randomUUID(), "post", "/api/v1/auth/signup", "short"))
			.isInstanceOfSatisfying(BusinessException.class,
				e -> assertThat(e.getErrorCode()).isEqualTo(CommonErrorCode.INVALID_REQUEST));

		IdempotencyScope scope = IdempotencyScope.of(UUID.randomUUID(), "post",
			"/api/v1//companies/1/documents/?x=1", UUID.randomUUID().toString());
		assertThat(scope.httpMethod()).isEqualTo("POST");
		assertThat(scope.normalizedPath()).isEqualTo("/api/v1/companies/1/documents");
	}

	private IdempotencyScope newScope() {
		return IdempotencyScope.of(UUID.randomUUID(), "POST", "/api/v1/companies/c1/documents",
			UUID.randomUUID().toString());
	}

	private Claim claimed(IdempotencyScope scope) {
		ClaimResult result = service.claim(scope, HASH);
		assertThat(result).isInstanceOf(Claimed.class);
		return ((Claimed)result).claim();
	}

	private void expireLease(Claim claim) {
		jdbcTemplate.update("UPDATE idempotency_keys SET lease_expires_at = now() - interval '1 minute' WHERE id = ?",
			claim.recordId());
	}

	// 완료 후 24시간이 지난 상태를 만든다(CHECK: expires_at >= completed_at + 24h).
	private void expireRetention(Claim claim) {
		jdbcTemplate.update("""
				UPDATE idempotency_keys
				SET completed_at = CASE WHEN completed_at IS NULL THEN NULL ELSE now() - interval '2 days' END,
				    expires_at = now() - interval '1 hour'
				WHERE id = ?
				""", claim.recordId());
	}

	private boolean exists(Claim claim) {
		return jdbcTemplate.queryForObject("SELECT count(*) FROM idempotency_keys WHERE id = ?", Integer.class,
			claim.recordId()) > 0;
	}

	private String status(IdempotencyScope scope) {
		return jdbcTemplate.queryForObject("""
				SELECT operation_status FROM idempotency_keys
				WHERE caller_id = ? AND http_method = ? AND normalized_path = ? AND idempotency_key = ?
				""", String.class, scope.callerId(), scope.httpMethod(), scope.normalizedPath(), scope.key());
	}

	private Object expiresAt(Claim claim) {
		return jdbcTemplate.queryForObject("SELECT expires_at FROM idempotency_keys WHERE id = ?", Object.class,
			claim.recordId());
	}

	private void insertBusinessRow(UUID id) {
		jdbcTemplate.update("INSERT INTO test_base_entity (id, name) VALUES (?, 'business')", id);
	}

	private boolean businessRowExists(UUID id) {
		return jdbcTemplate.queryForObject("SELECT count(*) FROM test_base_entity WHERE id = ?", Integer.class, id) > 0;
	}
}

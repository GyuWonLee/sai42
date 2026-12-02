package a509.sai42.common.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.support.IntegrationTest;

@IntegrationTest
class OutboxDispatcherTest {

	private static final String TABLE = "test_outbox_events";

	@Autowired
	OutboxSupport support;

	@Autowired
	JdbcTemplate jdbcTemplate;

	@Autowired
	TransactionTemplate transactionTemplate;

	@Autowired
	OutboxRequeue requeue;

	@BeforeEach
	void setUp() {
		jdbcTemplate.update("DELETE FROM " + TABLE);
	}

	@Test
	void 전달에_성공하면_DELIVERED와_analysisJobId_disposition을_기록한다() {
		UUID id = insertEvent(8);
		UUID jobId = UUID.randomUUID();
		TestDispatcher dispatcher = new TestDispatcher(support, message -> new OutboxDelivery(jobId, "CREATED"));

		assertThat(dispatcher.dispatchBatch()).isEqualTo(1);

		Map<String, Object> row = row(id);
		assertThat(row.get("delivery_status")).isEqualTo("DELIVERED");
		assertThat(row.get("analysis_job_id")).isEqualTo(jobId);
		assertThat(row.get("disposition")).isEqualTo("CREATED");
		assertThat(row.get("lease_token")).isNull();
		assertThat(dispatcher.delivered).containsExactly(id);
	}

	@Test
	void 실패하면_재시도_시각을_정해_QUEUED로_돌리고_그_전에는_다시_가져가지_않는다() {
		UUID id = insertEvent(8);
		TestDispatcher dispatcher = new TestDispatcher(support, message -> {
			throw new IllegalStateException("재분석 timeout serviceKey=secret");
		});

		dispatcher.dispatchBatch();

		Map<String, Object> row = row(id);
		assertThat(row.get("delivery_status")).isEqualTo("QUEUED");
		assertThat(row.get("attempt_count")).isEqualTo(1);
		assertThat(row.get("next_retry_at")).isNotNull();
		assertThat(row.get("last_error").toString()).contains("serviceKey=****").doesNotContain("secret");
		assertThat(dispatcher.dispatchBatch()).isZero();
	}

	@Test
	void 재시도_한도를_넘으면_FAILED가_된다() {
		UUID id = insertEvent(1);
		TestDispatcher dispatcher = new TestDispatcher(support, message -> {
			throw new IllegalStateException("down");
		});

		dispatcher.dispatchBatch();

		Map<String, Object> row = row(id);
		assertThat(row.get("delivery_status")).isEqualTo("FAILED");
		assertThat(row.get("next_retry_at")).isNull();
	}

	@Test
	void 받는_쪽이_준비_전이면_시도_횟수를_세지_않고_이벤트_나이만큼_기다린다() {
		UUID id = insertEvent(8);
		TestDispatcher dispatcher = notReady(OutboxNotReadyException.Reason.PROFILE_NOT_FINALIZED,
			"target profile version is behind the source");

		Instant before = Instant.now();
		dispatcher.dispatchBatch();
		Instant after = Instant.now();

		Map<String, Object> row = row(id);
		assertThat(row.get("delivery_status")).isEqualTo("QUEUED");
		assertThat(row.get("attempt_count")).isEqualTo(0);
		assertThat(row.get("lease_token")).isNull();
		assertThat(row.get("last_error"))
			.isEqualTo("NOT_READY PROFILE_NOT_FINALIZED: target profile version is behind the source");
		assertThat(OutboxDispatcher.isNotReady((String) row.get("last_error"))).isTrue();
		assertThat(OutboxDispatcher.isNotReady("IllegalStateException: down")).isFalse();
		// 막 만든 행은 하한(10초). DB·앱 시계 차이를 1초 허용한다
		assertThat(nextRetryAt(id)).isBetween(before.plusSeconds(9), after.plusSeconds(11));
		assertThat(dispatcher.dispatchBatch()).isZero();
	}

	@Test
	void 미준비_대기는_이벤트_나이만큼_늘고_30분을_넘지_않는다() {
		UUID young = insertEvent(8);
		UUID old = insertEvent(8);
		jdbcTemplate.update("UPDATE " + TABLE + " SET occurred_at = now() - interval '10 minutes' WHERE id = ?", young);
		jdbcTemplate.update("UPDATE " + TABLE + " SET occurred_at = now() - interval '30 hours' WHERE id = ?", old);
		TestDispatcher dispatcher = notReady(OutboxNotReadyException.Reason.NOTICE_NOT_FINALIZED, "not finalized");

		Instant before = Instant.now();
		assertThat(dispatcher.dispatchBatch()).isEqualTo(2);
		Instant after = Instant.now();

		assertThat(nextRetryAt(young)).isBetween(before.plus(Duration.ofMinutes(10)).minusSeconds(2),
			after.plus(Duration.ofMinutes(10)).plusSeconds(2));
		assertThat(nextRetryAt(old)).isBetween(before.plus(Duration.ofMinutes(30)).minusSeconds(1),
			after.plus(Duration.ofMinutes(30)).plusSeconds(1));
		assertThat(row(old).get("delivery_status")).isEqualTo("QUEUED");
	}

	@Test
	void 시도_한도_직전에_미준비가_와도_FAILED가_되지_않고_감싼_예외도_미준비로_본다() {
		UUID id = insertEvent(8);
		jdbcTemplate.update("UPDATE " + TABLE + " SET attempt_count = 7, last_error = 'x' WHERE id = ?", id);
		TestDispatcher dispatcher = new TestDispatcher(support, message -> {
			throw new IllegalStateException("gateway",
				new OutboxNotReadyException(OutboxNotReadyException.Reason.CLASSIFICATION_NOT_READY, "not classified"));
		});

		dispatcher.dispatchBatch();

		Map<String, Object> row = row(id);
		assertThat(row.get("delivery_status")).isEqualTo("QUEUED");
		assertThat(row.get("attempt_count")).isEqualTo(7);
		assertThat(row.get("last_error")).isEqualTo("NOT_READY CLASSIFICATION_NOT_READY: not classified");
	}

	@Test
	void 미준비라도_lease를_잃었으면_기록을_버린다() {
		UUID id = insertEvent(8);
		TestDispatcher other = new TestDispatcher(support, message -> new OutboxDelivery(UUID.randomUUID(), "CREATED"));
		OutboxMessage[] takenOver = new OutboxMessage[1];
		TestDispatcher slow = new TestDispatcher(support, message -> {
			jdbcTemplate.update("UPDATE " + TABLE + " SET lease_expires_at = ? WHERE id = ?",
				Timestamp.from(Instant.now().minus(Duration.ofMinutes(5))), id);
			other.recoverExpiredLeases();
			takenOver[0] = other.claim().getFirst();
			throw new OutboxNotReadyException(OutboxNotReadyException.Reason.NOTICE_NOT_FINALIZED, "late");
		});

		slow.dispatchBatch();

		Map<String, Object> row = row(id);
		assertThat(row.get("delivery_status")).isEqualTo("DELIVERING");
		assertThat(row.get("last_error")).isNull();
		assertThat(row.get("lease_token")).isEqualTo(takenOver[0].leaseToken());
	}

	@Test
	void FAILED만_다시_대기로_되돌리고_시도_횟수는_0_마지막_오류는_남긴다() {
		UUID failed = insertEvent(1);
		new TestDispatcher(support, message -> {
			throw new IllegalStateException("down");
		}).dispatchBatch();
		UUID queued = insertEvent(8);

		assertThat(requeue.requeueFailed(TABLE, failed)).get()
			.satisfies(result -> {
				assertThat(result.previousAttemptCount()).isEqualTo(1);
				assertThat(result.lastError()).isEqualTo("IllegalStateException: down");
			});
		Map<String, Object> row = row(failed);
		assertThat(row.get("delivery_status")).isEqualTo("QUEUED");
		assertThat(row.get("attempt_count")).isEqualTo(0);
		assertThat(row.get("next_retry_at")).isNull();
		assertThat(row.get("last_error")).isEqualTo("IllegalStateException: down");

		assertThat(requeue.requeueFailed(TABLE, failed)).isEmpty();
		assertThat(requeue.requeueFailed(TABLE, queued)).isEmpty();
		assertThat(requeue.requeueFailed(TABLE, UUID.randomUUID())).isEmpty();
		// @Repository라 스프링 DB 예외로 바뀌어 나온다. 원인은 이름 검사
		assertThatThrownBy(() -> requeue.requeueFailed("events; DROP TABLE users", failed))
			.hasRootCauseInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 발송기_두_개가_동시에_돌아도_한_행은_한_번만_전달한다() throws Exception {
		for (int i = 0; i < 30; i++) {
			insertEvent(8);
		}
		Map<UUID, AtomicInteger> deliveries = new ConcurrentHashMap<>();
		Function<OutboxMessage, OutboxDelivery> behavior = message -> {
			deliveries.computeIfAbsent(message.id(), key -> new AtomicInteger()).incrementAndGet();
			return new OutboxDelivery(UUID.randomUUID(), "CREATED");
		};
		TestDispatcher first = new TestDispatcher(support, behavior);
		TestDispatcher second = new TestDispatcher(support, behavior);

		ExecutorService pool = Executors.newFixedThreadPool(2);
		CountDownLatch ready = new CountDownLatch(1);
		Future<?> a = pool.submit(() -> drain(first, ready));
		Future<?> b = pool.submit(() -> drain(second, ready));
		ready.countDown();
		a.get();
		b.get();
		pool.shutdown();

		assertThat(deliveries).hasSize(30);
		assertThat(deliveries.values()).allMatch(count -> count.get() == 1);
		assertThat(jdbcTemplate.queryForObject(
			"SELECT count(*) FROM " + TABLE + " WHERE delivery_status = 'DELIVERED'", Integer.class)).isEqualTo(30);
	}

	@Test
	void lease가_만료돼_회수된_행은_다른_발송기가_가져가고_이전_발송기의_결과는_버린다() {
		UUID id = insertEvent(8);
		UUID staleJobId = UUID.randomUUID();
		TestDispatcher other = new TestDispatcher(support, message -> new OutboxDelivery(UUID.randomUUID(), "CREATED"));
		OutboxMessage[] takenOver = new OutboxMessage[1];
		TestDispatcher slow = new TestDispatcher(support, message -> {
			// 호출이 길어져 lease가 만료되고, 회수 후 다른 발송기가 같은 행을 가져간 상황
			jdbcTemplate.update("UPDATE " + TABLE + " SET lease_expires_at = ? WHERE id = ?",
				Timestamp.from(Instant.now().minus(Duration.ofMinutes(5))), id);
			assertThat(other.recoverExpiredLeases()).isEqualTo(1);
			takenOver[0] = other.claim().getFirst();
			return new OutboxDelivery(staleJobId, "CREATED");
		});

		slow.dispatchBatch();

		Map<String, Object> row = row(id);
		assertThat(row.get("delivery_status")).isEqualTo("DELIVERING");
		assertThat(row.get("analysis_job_id")).isNull();
		assertThat(row.get("lease_token")).isEqualTo(takenOver[0].leaseToken());
	}

	@Test
	void 트랜잭션_안에서는_발송하지_않는다() {
		TestDispatcher dispatcher = new TestDispatcher(support, message -> new OutboxDelivery(UUID.randomUUID(), "CREATED"));

		assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> dispatcher.dispatchBatch()))
			.isInstanceOf(IllegalStateException.class);
	}

	@Test
	void 잘못된_테이블_이름은_거절한다() {
		assertThatThrownBy(() -> new TestDispatcher(support, "events; DROP TABLE users", message -> null))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 재시도_대기는_두_배씩_늘고_상한을_넘지_않는다() {
		OutboxProperties properties = new OutboxProperties(10, Duration.ofSeconds(60), Duration.ofSeconds(10),
			Duration.ofMinutes(1));

		assertThat(properties.backoffAfter(1)).isEqualTo(Duration.ofSeconds(10));
		assertThat(properties.backoffAfter(2)).isEqualTo(Duration.ofSeconds(20));
		assertThat(properties.backoffAfter(3)).isEqualTo(Duration.ofSeconds(40));
		assertThat(properties.backoffAfter(4)).isEqualTo(Duration.ofMinutes(1));
		assertThat(properties.backoffAfter(100)).isEqualTo(Duration.ofMinutes(1));
		// 미준비 대기: 이벤트 나이, 하한 10초·상한 1분
		assertThat(properties.notReadyWait(Duration.ofSeconds(-3))).isEqualTo(Duration.ofSeconds(10));
		assertThat(properties.notReadyWait(Duration.ofSeconds(25))).isEqualTo(Duration.ofSeconds(25));
		assertThat(properties.notReadyWait(Duration.ofHours(5))).isEqualTo(Duration.ofMinutes(1));
	}

	private void drain(TestDispatcher dispatcher, CountDownLatch ready) {
		try {
			ready.await();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return;
		}
		while (dispatcher.dispatchBatch() > 0) {
			// 남은 행이 없을 때까지 반복
		}
	}

	private UUID insertEvent(int maxAttempts) {
		UUID id = IdGenerator.newId();
		jdbcTemplate.update("""
				INSERT INTO test_outbox_events (id, producer, event_type, aggregate_type, aggregate_id, company_id,
				                                data_basis, trigger_type, change_type, payload_json, occurred_at,
				                                max_attempts)
				VALUES (?, 'BE1', 'company.profile.changed.v1', 'COMPANY_PROFILE', ?, ?, 'COMPANY_SHARED',
				        'COMPANY_PROFILE_CHANGED', 'MODIFIED', '{"companyId":"x"}'::jsonb, now(), ?)
				""", id, UUID.randomUUID(), UUID.randomUUID(), maxAttempts);
		return id;
	}

	private TestDispatcher notReady(OutboxNotReadyException.Reason reason, String detail) {
		return new TestDispatcher(support, message -> {
			throw new OutboxNotReadyException(reason, detail);
		});
	}

	private Instant nextRetryAt(UUID id) {
		return jdbcTemplate.queryForObject("SELECT next_retry_at FROM " + TABLE + " WHERE id = ?", Timestamp.class, id)
			.toInstant();
	}

	private Map<String, Object> row(UUID id) {
		return jdbcTemplate.queryForMap("SELECT * FROM " + TABLE + " WHERE id = ?", id);
	}

	static class TestDispatcher extends OutboxDispatcher {

		final Set<UUID> delivered = ConcurrentHashMap.newKeySet();
		private final Function<OutboxMessage, OutboxDelivery> behavior;

		TestDispatcher(OutboxSupport support, Function<OutboxMessage, OutboxDelivery> behavior) {
			this(support, TABLE, behavior);
		}

		TestDispatcher(OutboxSupport support, String table, Function<OutboxMessage, OutboxDelivery> behavior) {
			super(support, table);
			this.behavior = behavior;
		}

		@Override
		protected OutboxDelivery deliver(OutboxMessage message) {
			OutboxDelivery delivery = behavior.apply(message);
			delivered.add(message.id());
			return delivery;
		}
	}
}

package a509.sai42.notice.collection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.notice.collection.NoticeCollectionCriteria.StopRule;
import a509.sai42.notice.collection.NoticeSyncJobService.EnqueueCommand;
import a509.sai42.notice.collection.NoticeSyncJobService.FailOutcome;
import a509.sai42.support.IntegrationTest;
import a509.sai42.support.MutableClock;
import tools.jackson.databind.json.JsonMapper;

@IntegrationTest
@Import(MutableClock.Config.class)
class NoticeSyncJobServiceTest {

	private static final Duration LEASE = Duration.ofMinutes(5);
	private static final Duration RETRY = Duration.ofMinutes(10);

	@Autowired
	NoticeSyncJobService service;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	JsonMapper jsonMapper;

	@Autowired
	MutableClock clock;

	// 테스트마다 다른 도메인을 써서 같은 DB의 다른 테스트 작업을 선점하지 않는다
	String domain;

	@BeforeEach
	void setUp() {
		clock.reset();
		domain = "NOTICE_TEST_" + UUID.randomUUID();
	}

	@Test
	void 등록하면_ERD_구조의_완료_기준과_첫_진행_위치로_대기한다() {
		UUID id = service.enqueue(command("key-" + UUID.randomUUID(), 3)).jobId();

		Map<String, Object> row = row(id);
		assertThat(row.get("job_type")).isEqualTo("NOTICE");
		assertThat(row.get("source_system")).isEqualTo("G2B");
		assertThat(row.get("company_source_connection_id")).isNull();
		assertThat(row.get("job_status")).isEqualTo("QUEUED");
		assertThat(row.get("collection_complete")).isEqualTo(false);
		assertThat(row.get("completion_evidence_json")).isNull();

		Map<String, Object> checkpoint = json(row.get("checkpoint_json"));
		assertThat(checkpoint).containsEntry("schema_version", 1).containsEntry("committed_pages", 0)
			.containsEntry("committed_records", 0).containsEntry("last_committed_api_call_id", null)
			.containsEntry("source_snapshot_token", null).containsEntry("committed_at", null)
			.containsEntry("position", Map.of("mode", "PAGE", "next_page_no", 1));
		Map<String, Object> criteria = json(row.get("completion_criteria_json"));
		assertThat(checkpoint.get("request_fingerprint"))
			.isEqualTo(service.fingerprint(json(row.get("scope_json")), criteria));
		assertThat(criteria).containsEntry("schema_version", 1).containsEntry("policy_version", "test-policy")
			.containsEntry("adapter_version", "v1").containsEntry("stop_rule", "DOCUMENTED_EMPTY_PAGE")
			.containsEntry("mandatory_record_validation", true).containsEntry("require_outbox_registration", true);
	}

	@Test
	void 같은_멱등_키는_내용이_같을_때만_기존_작업을_돌려준다() {
		String key = "key-" + UUID.randomUUID();
		var first = service.enqueue(command(key, 3));
		var again = service.enqueue(command(key, 3));

		assertThat(again.created()).isFalse();
		assertThat(again.jobId()).isEqualTo(first.jobId());
		assertThatThrownBy(() -> service.enqueue(command(key, 4))).isInstanceOf(BusinessException.class);
	}

	@Test
	void COMPANY_작업이_쓴_멱등_키는_NOTICE로_재사용할_수_없다() {
		String key = "key-" + UUID.randomUUID();
		insertCompanyJob(key, "QUEUED");

		assertThatThrownBy(() -> service.enqueue(command(key, 3))).isInstanceOf(BusinessException.class);
	}

	@Test
	void 동시에_선점해도_한_작업은_한_작업자만_가져간다() throws Exception {
		UUID id = service.enqueue(command("key-" + UUID.randomUUID(), 3)).jobId();
		int workers = 8;
		CountDownLatch ready = new CountDownLatch(workers);
		CountDownLatch go = new CountDownLatch(1);
		ExecutorService pool = Executors.newFixedThreadPool(workers);
		List<Future<List<NoticeSyncJob>>> results = new ArrayList<>();
		try {
			for (int i = 0; i < workers; i++) {
				String owner = "worker-" + i;
				results.add(pool.submit((Callable<List<NoticeSyncJob>>) () -> {
					ready.countDown();
					go.await();
					return service.claim(domain, owner, 1, LEASE);
				}));
			}
			ready.await();
			go.countDown();
			List<NoticeSyncJob> claimed = new ArrayList<>();
			for (Future<List<NoticeSyncJob>> result : results) {
				claimed.addAll(result.get());
			}
			assertThat(claimed).extracting(NoticeSyncJob::id).containsExactly(id);
		} finally {
			pool.shutdownNow();
		}
		assertThat(row(id).get("attempt_count")).isEqualTo(1);
	}

	@Test
	void 선점하면_시도_수와_점유가_생기고_진행_위치를_돌려준다() {
		UUID id = service.enqueue(command("key-" + UUID.randomUUID(), 3)).jobId();

		NoticeSyncJob job = service.claim(domain, "worker", 5, LEASE).getFirst();

		assertThat(job.id()).isEqualTo(id);
		assertThat(job.attemptCount()).isEqualTo(1);
		assertThat(job.nextPageNo()).isEqualTo(1);
		assertThat(job.criteria().stopRule()).isEqualTo(StopRule.DOCUMENTED_EMPTY_PAGE);
		assertThat(job.leaseExpiresAt()).isEqualTo(clock.instant().plus(LEASE));
		assertThat(row(id).get("job_status")).isEqualTo("PROCESSING");
		assertThat(service.claim(domain, "other", 5, LEASE)).isEmpty();
	}

	@Test
	void 점유_갱신은_현재_토큰이고_만료_전일_때만_된다() {
		service.enqueue(command("key-" + UUID.randomUUID(), 3));
		NoticeSyncJob job = service.claim(domain, "worker", 1, LEASE).getFirst();

		assertThat(service.renewLease(job.id(), UUID.randomUUID(), LEASE)).isFalse();
		clock.advance(Duration.ofMinutes(1));
		assertThat(service.renewLease(job.id(), job.leaseToken(), LEASE)).isTrue();
		assertThat(row(job.id()).get("lease_expires_at")).isEqualTo(
			java.sql.Timestamp.from(clock.instant().plus(LEASE)));

		clock.advance(LEASE.plusSeconds(1));
		assertThat(service.renewLease(job.id(), job.leaseToken(), LEASE)).isFalse();
	}

	@Test
	void 만료_회수_뒤에는_이전_점유의_갱신과_실패_기록이_거절된다() {
		service.enqueue(command("key-" + UUID.randomUUID(), 3));
		NoticeSyncJob first = service.claim(domain, "worker-1", 1, LEASE).getFirst();
		clock.advance(LEASE.plusSeconds(1));
		service.recoverExpiredLeases();
		NoticeSyncJob second = service.claim(domain, "worker-2", 1, LEASE).getFirst();

		assertThat(second.id()).isEqualTo(first.id());
		assertThat(second.leaseToken()).isNotEqualTo(first.leaseToken());
		assertThat(service.renewLease(first.id(), first.leaseToken(), LEASE)).isFalse();
		assertThat(service.fail(first.id(), first.leaseToken(), "OLD", "이전 점유", true, RETRY))
			.isEqualTo(FailOutcome.LEASE_REJECTED);
		assertThat(service.renewLease(second.id(), second.leaseToken(), LEASE)).isTrue();
		assertThat(row(first.id()).get("lease_owner")).isEqualTo("worker-2");
	}

	@Test
	void 만료_회수는_진행_위치를_보존하고_시도_수가_남으면_QUEUED_아니면_FAILED다() {
		UUID retryable = service.enqueue(command("key-" + UUID.randomUUID(), 2)).jobId();
		UUID exhausted = service.enqueue(command("key-" + UUID.randomUUID(), 1)).jobId();
		String retryableCheckpoint = checkpoint(retryable);
		String exhaustedCheckpoint = checkpoint(exhausted);
		service.claim(domain, "worker", 2, LEASE);
		clock.advance(LEASE);

		service.recoverExpiredLeases();

		Map<String, Object> requeued = row(retryable);
		assertThat(requeued.get("job_status")).isEqualTo("QUEUED");
		assertThat(requeued.get("error_code")).isEqualTo("LEASE_EXPIRED");
		assertThat(requeued.get("lease_token")).isNull();
		assertThat(requeued.get("collection_complete")).isEqualTo(false);
		assertThat(checkpoint(retryable)).isEqualTo(retryableCheckpoint);
		Map<String, Object> failed = row(exhausted);
		assertThat(failed.get("job_status")).isEqualTo("FAILED");
		assertThat(failed.get("completed_at")).isNotNull();
		assertThat(failed.get("collection_complete")).isEqualTo(false);
		assertThat(checkpoint(exhausted)).isEqualTo(exhaustedCheckpoint);
	}

	@Test
	void 실패_기록은_진행_위치를_보존하고_재시도_가능하면_대기_시간_뒤_다시_선점된다() {
		UUID id = service.enqueue(command("key-" + UUID.randomUUID(), 2)).jobId();
		String before = checkpoint(id);
		NoticeSyncJob job = service.claim(domain, "worker", 1, LEASE).getFirst();

		assertThat(service.fail(job.id(), job.leaseToken(), "TRANSPORT_ERROR", "연결 실패", true, RETRY))
			.isEqualTo(FailOutcome.REQUEUED);

		Map<String, Object> row = row(id);
		assertThat(row.get("job_status")).isEqualTo("QUEUED");
		assertThat(row.get("next_retry_at")).isEqualTo(java.sql.Timestamp.from(clock.instant().plus(RETRY)));
		assertThat(row.get("error_code")).isEqualTo("TRANSPORT_ERROR");
		assertThat(row.get("collection_complete")).isEqualTo(false);
		assertThat(checkpoint(id)).isEqualTo(before);
		assertThat(service.claim(domain, "worker", 1, LEASE)).isEmpty();

		clock.advance(RETRY);
		NoticeSyncJob retried = service.claim(domain, "worker", 1, LEASE).getFirst();
		assertThat(retried.attemptCount()).isEqualTo(2);

		assertThat(service.fail(retried.id(), retried.leaseToken(), "TRANSPORT_ERROR", "연결 실패", true, RETRY))
			.isEqualTo(FailOutcome.FAILED);
		assertThat(row(id).get("job_status")).isEqualTo("FAILED");
		assertThat(checkpoint(id)).isEqualTo(before);
	}

	@Test
	void 재시도할_수_없는_실패는_시도_수가_남아도_FAILED다() {
		UUID id = service.enqueue(command("key-" + UUID.randomUUID(), 3)).jobId();
		NoticeSyncJob job = service.claim(domain, "worker", 1, LEASE).getFirst();

		assertThat(service.fail(job.id(), job.leaseToken(), "PROVIDER_ERROR", "원천 오류", false, RETRY))
			.isEqualTo(FailOutcome.FAILED);
		assertThat(row(id).get("collection_complete")).isEqualTo(false);
	}

	@Test
	void COMPANY_작업은_선점_갱신_실패_회수_대상이_아니다() {
		UUID queued = insertCompanyJob("company-" + UUID.randomUUID(), "QUEUED");
		UUID processing = insertCompanyJob("company-" + UUID.randomUUID(), "PROCESSING");
		UUID token = (UUID) row(processing).get("lease_token");
		clock.advance(LEASE.multipliedBy(10));

		assertThat(service.claim(domain, "worker", 10, LEASE)).isEmpty();
		service.recoverExpiredLeases();
		assertThat(service.renewLease(processing, token, LEASE)).isFalse();
		assertThat(service.fail(processing, token, "X", "x", true, RETRY)).isEqualTo(FailOutcome.LEASE_REJECTED);

		assertThat(row(queued).get("job_status")).isEqualTo("QUEUED");
		assertThat(row(queued).get("attempt_count")).isEqualTo(0);
		Map<String, Object> untouched = row(processing);
		assertThat(untouched.get("job_status")).isEqualTo("PROCESSING");
		assertThat(untouched.get("lease_token")).isEqualTo(token);
		assertThat(untouched.get("error_code")).isNull();
	}

	@Test
	void 페이지_커밋은_현재_점유이고_기대_진행_위치가_같을_때만_전진한다() {
		UUID id = service.enqueue(command("key-" + UUID.randomUUID(), 3)).jobId();
		NoticeSyncJob job = service.claim(domain, "worker", 1, LEASE).getFirst();
		Map<String, Object> next = new java.util.LinkedHashMap<>(job.checkpoint());
		next.put("committed_pages", 1);
		next.put("committed_records", 2);
		next.put("position", Map.of("mode", "PAGE", "next_page_no", 2));
		next.put("last_committed_api_call_id", null);
		next.put("committed_at", clock.instant().toString());

		assertThat(service.commitPage(id, UUID.randomUUID(), job.checkpoint(), next, LEASE)).isFalse();
		assertThat(service.commitPage(id, job.leaseToken(), next, next, LEASE)).isFalse();
		assertThat(service.commitPage(id, job.leaseToken(), job.checkpoint(), next, LEASE)).isTrue();

		Map<String, Object> checkpoint = json(row(id).get("checkpoint_json"));
		assertThat(checkpoint).containsEntry("schema_version", 1).containsEntry("committed_pages", 1)
			.containsEntry("committed_records", 2).containsEntry("position", Map.of("mode", "PAGE", "next_page_no", 2));
		assertThat(job.withCheckpoint(next).nextPageNo()).isEqualTo(2);
		// 이미 전진한 뒤 같은 기대값으로는 다시 전진하지 않는다
		assertThat(service.commitPage(id, job.leaseToken(), job.checkpoint(), next, LEASE)).isFalse();
		assertThat(row(id).get("collection_complete")).isEqualTo(false);
	}

	@Test
	void 만료된_점유로는_페이지_커밋이_거절된다() {
		UUID id = service.enqueue(command("key-" + UUID.randomUUID(), 3)).jobId();
		NoticeSyncJob job = service.claim(domain, "worker", 1, LEASE).getFirst();
		String before = checkpoint(id);
		clock.advance(LEASE.plusSeconds(1));

		assertThat(service.commitPage(id, job.leaseToken(), job.checkpoint(), job.checkpoint(), LEASE)).isFalse();
		assertThat(checkpoint(id)).isEqualTo(before);
	}

	@Test
	void 완료는_현재_점유일_때만_SUCCEEDED와_완료_증거를_원자적으로_기록한다() {
		UUID id = service.enqueue(command("key-" + UUID.randomUUID(), 3)).jobId();
		NoticeSyncJob job = service.claim(domain, "worker", 1, LEASE).getFirst();
		UUID terminalCall = UUID.randomUUID();
		CollectionCompletionEvidence evidence = new CollectionCompletionEvidence(clock.instant(), terminalCall,
			"DOCUMENTED_EMPTY_PAGE", 3, 5, 5L, 0, 0, true);

		assertThat(service.complete(id, UUID.randomUUID(), evidence)).isFalse();
		assertThat(row(id).get("collection_complete")).isEqualTo(false);
		assertThat(service.complete(id, job.leaseToken(), evidence)).isTrue();

		Map<String, Object> row = row(id);
		assertThat(row.get("job_status")).isEqualTo("SUCCEEDED");
		assertThat(row.get("collection_complete")).isEqualTo(true);
		assertThat(row.get("completed_at")).isNotNull();
		assertThat(row.get("lease_token")).isNull();
		Map<String, Object> saved = json(row.get("completion_evidence_json"));
		assertThat(saved).containsEntry("schema_version", 1).containsEntry("terminal_api_call_id", terminalCall.toString())
			.containsEntry("terminal_reason", "DOCUMENTED_EMPTY_PAGE").containsEntry("committed_pages", 3)
			.containsEntry("committed_records", 5).containsEntry("unresolved_record_count", 0)
			.containsEntry("pending_db_write_count", 0).containsEntry("required_outbox_registered", true)
			.containsEntry("source_total_count", 5);
		// 완료 뒤에는 같은 토큰으로도 다시 바꾸지 못한다
		assertThat(service.complete(id, job.leaseToken(), evidence)).isFalse();
		assertThat(service.claim(domain, "worker", 1, LEASE)).isEmpty();
	}

	@Test
	void 미처리_레코드나_미등록_outbox가_남은_증거는_완료_증거가_될_수_없다() {
		Instant now = clock.instant();
		UUID call = UUID.randomUUID();
		assertThatThrownBy(() -> new CollectionCompletionEvidence(now, call, "x", 1, 1, null, 1, 0, true))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new CollectionCompletionEvidence(now, call, "x", 1, 1, null, 0, 2, true))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new CollectionCompletionEvidence(now, call, "x", 1, 1, null, 0, 0, false))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 완료_기준의_원천은_G2B여야_한다() {
		assertThatThrownBy(() -> new EnqueueCommand(domain, Map.of(), criteria("DART"), "k", 1))
			.isInstanceOf(IllegalArgumentException.class);
	}

	private EnqueueCommand command(String key, int maxAttempts) {
		return new EnqueueCommand(domain, Map.of("kind", "service-notice-list"), criteria("G2B"), key, maxAttempts);
	}

	static NoticeCollectionCriteria criteria(String sourceSystem) {
		return new NoticeCollectionCriteria("test-policy", sourceSystem, "BidPublicInfoService",
			"getBidPblancListInfoServc", "v1", Instant.parse("2026-10-25T15:00:00Z"),
			Instant.parse("2026-10-26T02:14:59Z"), "test-partition", StopRule.DOCUMENTED_EMPTY_PAGE);
	}

	private Map<String, Object> row(UUID id) {
		return jdbc.queryForMap("SELECT * FROM external_api_sync_jobs WHERE id = ?", id);
	}

	private String checkpoint(UUID id) {
		return jdbc.queryForObject("SELECT checkpoint_json::text FROM external_api_sync_jobs WHERE id = ?",
			String.class, id);
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> json(Object pgObject) {
		return jsonMapper.readValue(pgObject.toString(), Map.class);
	}

	// COMPANY 작업은 같은 도메인 코드로 만들어 job_type 조건만으로 갈리는지 본다
	private UUID insertCompanyJob(String key, String status) {
		UUID company = IdGenerator.newId();
		String brn = String.format("%010d", Math.floorMod(UUID.randomUUID().getMostSignificantBits(), 10_000_000_000L));
		jdbc.update("INSERT INTO companies (id, business_registration_no, company_status) VALUES (?, ?, 'ACTIVE')",
			company, brn);
		UUID connection = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO company_source_connections (id, company_id, source_system, domain_code, connection_status,
				                                        collection_scope_json)
				VALUES (?, ?, 'DART', 'COMPANY_OUTLINE', 'ACTIVE', '{}'::jsonb)
				""", connection, company);
		UUID id = IdGenerator.newId();
		boolean processing = "PROCESSING".equals(status);
		Instant now = clock.instant();
		jdbc.update("""
				INSERT INTO external_api_sync_jobs (id, company_source_connection_id, job_type, source_system, domain_code,
				                                    scope_json, idempotency_key, job_status, attempt_count, max_attempts,
				                                    requested_at, started_at, collection_complete, checkpoint_json,
				                                    completion_criteria_json, lease_owner, lease_token, lease_expires_at)
				VALUES (?, ?, 'COMPANY', 'DART', ?, '{}'::jsonb, ?, ?, ?, 3, ?, ?, false, '{"schema_version":1}'::jsonb,
				        '{"schema_version":1}'::jsonb, ?, ?, ?)
				""", id, connection, domain, key, status, processing ? 1 : 0, java.sql.Timestamp.from(now),
			processing ? java.sql.Timestamp.from(now) : null, processing ? "be1-worker" : null,
			processing ? UUID.randomUUID() : null, processing ? java.sql.Timestamp.from(now.plus(LEASE)) : null);
		return id;
	}
}

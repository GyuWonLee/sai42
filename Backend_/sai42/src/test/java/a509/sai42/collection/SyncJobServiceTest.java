package a509.sai42.collection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.collection.SourceCollector.Completed;
import a509.sai42.collection.SourceCollector.Failed;
import a509.sai42.collection.SourceCollector.LeaseLost;
import a509.sai42.collection.SyncJobService.EnqueueCommand;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.company.CompanyRepository;
import a509.sai42.support.IntegrationTest;

/**
 * 기업 수집 작업(ERD 047)·기업 출처 연결(046). service-rules 151~163.
 * 다른 테스트의 작업과 섞이지 않도록 기업마다 새로 만들고, 가져가기는 이 테스트가 만든 작업만 대상으로 확인한다.
 */
@IntegrationTest
class SyncJobServiceTest {

	@Autowired
	SyncJobService jobs;

	@Autowired
	CollectionProperties properties;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	CompanyRepository companies;

	@Autowired
	TransactionTemplate transactionTemplate;

	private UUID companyId;

	@BeforeEach
	void setUp() {
		// 이전 테스트가 남긴 대기 작업이 가져가기에 섞이지 않게 정리한다
		// 요청·시작 시각은 앱 시계라 DB now()보다 조금 앞설 수 있다
		jdbc.update("UPDATE external_api_sync_jobs SET job_status = 'CANCELLED', "
			+ "completed_at = GREATEST(now(), requested_at, started_at), "
			+ "lease_owner = NULL, lease_token = NULL, lease_expires_at = NULL "
			+ "WHERE job_type = 'COMPANY' AND job_status IN ('QUEUED', 'PROCESSING')");
		companyId = createCompany();
	}

	@Test
	void 같은_멱등_키는_작업을_하나만_만들고_내용이_다르면_거절한다() {
		EnqueueCommand command = command("NTS", "BUSINESS_STATUS", "key-" + UUID.randomUUID());

		var first = jobs.enqueue(command);
		var again = jobs.enqueue(command);

		assertThat(first.created()).isTrue();
		assertThat(again.created()).isFalse();
		assertThat(again.jobId()).isEqualTo(first.jobId());
		assertThat(jdbc.queryForObject("SELECT count(*) FROM company_source_connections WHERE company_id = ?",
			Integer.class, companyId)).isEqualTo(1);
		assertThatThrownBy(() -> jobs.enqueue(new EnqueueCommand(companyId, "NTS", "BUSINESS_STATUS",
			Map.of("bizno", "0000000000"), Map.of(), command.idempotencyKey())))
			.isInstanceOfSatisfying(BusinessException.class,
				e -> assertThat(e.getErrorCode()).isEqualTo(CommonErrorCode.IDEMPOTENCY_KEY_REUSED));
	}

	@Test
	void 가져가면_PROCESSING이고_시도_수가_오르며_점유_토큰이_생긴다() {
		UUID jobId = jobs.enqueue(command("NTS", "BUSINESS_STATUS", "key-" + UUID.randomUUID())).jobId();

		List<SyncJob> claimed = jobs.claim("worker-a", 10);

		assertThat(claimed).extracting(SyncJob::id).containsExactly(jobId);
		SyncJob job = claimed.getFirst();
		assertThat(job.companyId()).isEqualTo(companyId);
		assertThat(job.scope()).containsEntry("bizno", "1234567890");
		assertThat(job.checkpoint()).isEmpty();
		assertThat(job.attemptCount()).isEqualTo(1);
		assertThat(job.leaseToken()).isNotNull();
		assertThat(row(jobId)).containsEntry("job_status", "PROCESSING").containsEntry("lease_owner", "worker-a");
		assertThat(jdbc.queryForObject("SELECT last_attempt_at FROM company_source_connections WHERE id = ?",
			Object.class, job.connectionId())).isNotNull();
		assertThat(jobs.claim("worker-b", 10)).isEmpty();
	}

	@Test
	void 두_작업자가_동시에_가져가도_한쪽만_잡는다() {
		jobs.enqueue(command("NTS", "BUSINESS_STATUS", "key-" + UUID.randomUUID()));

		List<List<SyncJob>> results = Collections.synchronizedList(new ArrayList<>());
		CompletableFuture.allOf(
			CompletableFuture.runAsync(() -> results.add(jobs.claim("worker-a", 10))),
			CompletableFuture.runAsync(() -> results.add(jobs.claim("worker-b", 10)))).join();

		assertThat(results.stream().mapToInt(List::size).sum()).isEqualTo(1);
	}

	@Test
	void 진행_위치는_점유_토큰과_이전_위치가_맞을_때만_옮긴다() {
		jobs.enqueue(command("G2B", "AWARD", "key-" + UUID.randomUUID()));
		SyncJob job = jobs.claim("worker-a", 1).getFirst();

		assertThat(jobs.saveCheckpoint(job.id(), job.leaseToken(), Map.of(), Map.of("period", "2024-01"))).isTrue();
		// 이전 위치가 다르면 거절(다른 작업자가 그사이 옮김)
		assertThat(jobs.saveCheckpoint(job.id(), job.leaseToken(), Map.of(), Map.of("period", "2024-02"))).isFalse();
		assertThat(jobs.saveCheckpoint(job.id(), UUID.randomUUID(), Map.of("period", "2024-01"),
			Map.of("period", "2024-02"))).isFalse();
		assertThat(jobs.saveCheckpoint(job.id(), job.leaseToken(), Map.of("period", "2024-01"),
			Map.of("period", "2024-02"))).isTrue();
		assertThat(jdbc.queryForObject("SELECT checkpoint_json ->> 'period' FROM external_api_sync_jobs WHERE id = ?",
			String.class, job.id())).isEqualTo("2024-02");
	}

	@Test
	void 완료는_증거와_함께_SUCCEEDED이고_연결의_최근_성공을_기록한다() {
		jobs.enqueue(command("NTS", "BUSINESS_STATUS", "key-" + UUID.randomUUID()));
		SyncJob job = jobs.claim("worker-a", 1).getFirst();

		assertThat(jobs.complete(job.id(), UUID.randomUUID(), Map.of("returned", 1))).isFalse();
		assertThat(jobs.complete(job.id(), job.leaseToken(), Map.of("returned", 1))).isTrue();

		assertThat(row(job.id())).containsEntry("job_status", "SUCCEEDED").containsEntry("collection_complete", true)
			.containsEntry("lease_token", null);
		assertThat(jdbc.queryForMap("""
			SELECT connection_status, last_success_at IS NOT NULL AS succeeded FROM company_source_connections WHERE id = ?
			""", job.connectionId())).containsEntry("connection_status", "ACTIVE").containsEntry("succeeded", true);
		// 끝난 작업은 다시 실패로 덮지 못한다
		assertThat(jobs.fail(job.id(), job.leaseToken(), "LATE", "늦은 실패", true)).isFalse();
	}

	@Test
	void 재시도_가능한_실패는_대기_후_다시_가져가고_횟수를_넘으면_FAILED다() {
		jobs.enqueue(command("NTS", "BUSINESS_STATUS", "key-" + UUID.randomUUID()));
		SyncJob job = jobs.claim("worker-a", 1).getFirst();

		assertThat(jobs.fail(job.id(), job.leaseToken(), "TIMEOUT", "시간 초과", true)).isTrue();
		assertThat(row(job.id())).containsEntry("job_status", "QUEUED").containsEntry("error_code", "TIMEOUT");
		assertThat(jdbc.queryForObject("SELECT next_retry_at > now() FROM external_api_sync_jobs WHERE id = ?",
			Boolean.class, job.id())).isTrue();
		// 대기 시각 전에는 가져가지 않는다
		assertThat(jobs.claim("worker-a", 1)).isEmpty();

		// 마지막 시도까지 실패
		jdbc.update("UPDATE external_api_sync_jobs SET next_retry_at = now() - interval '1 second', attempt_count = ? "
			+ "WHERE id = ?", properties.maxAttempts() - 1, job.id());
		SyncJob last = jobs.claim("worker-a", 1).getFirst();
		assertThat(last.attemptCount()).isEqualTo(properties.maxAttempts());
		assertThat(jobs.fail(last.id(), last.leaseToken(), "TIMEOUT", "시간 초과", true)).isTrue();

		assertThat(row(job.id())).containsEntry("job_status", "FAILED");
		assertThat(jdbc.queryForObject("SELECT connection_status FROM company_source_connections WHERE id = ?",
			String.class, job.connectionId())).isEqualTo("ERROR");
	}

	@Test
	void 재시도할_수_없는_실패는_바로_FAILED다() {
		jobs.enqueue(command("NTS", "BUSINESS_STATUS", "key-" + UUID.randomUUID()));
		SyncJob job = jobs.claim("worker-a", 1).getFirst();

		jobs.fail(job.id(), job.leaseToken(), "PROVIDER_ERROR", "잘못된 요청", false);

		assertThat(row(job.id())).containsEntry("job_status", "FAILED");
	}

	@Test
	void 점유_시간이_지난_작업은_되돌려_다시_가져갈_수_있다() {
		jobs.enqueue(command("NTS", "BUSINESS_STATUS", "key-" + UUID.randomUUID()));
		SyncJob job = jobs.claim("worker-a", 1).getFirst();
		jdbc.update("UPDATE external_api_sync_jobs SET lease_expires_at = now() - interval '1 second' WHERE id = ?",
			job.id());

		assertThat(jobs.recoverExpiredLeases()).isEqualTo(1);
		assertThat(row(job.id())).containsEntry("job_status", "QUEUED")
			.containsEntry("error_code", SyncJobService.LEASE_EXPIRED);
		SyncJob again = jobs.claim("worker-b", 1).getFirst();
		assertThat(again.attemptCount()).isEqualTo(2);
		// 이전 작업자의 토큰으로는 완료할 수 없다
		assertThat(jobs.complete(job.id(), job.leaseToken(), Map.of())).isFalse();
	}

	@Test
	void 점유_회수는_공고_수집_작업을_건드리지_않는다() {
		UUID noticeJob = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO external_api_sync_jobs (id, job_type, source_system, domain_code, scope_json, idempotency_key,
			    job_status, attempt_count, max_attempts, requested_at, started_at, lease_owner, lease_token,
			    lease_expires_at, collection_complete, checkpoint_json, completion_criteria_json)
			VALUES (?, 'NOTICE', 'G2B', 'BID_NOTICE', '{}'::jsonb, ?, 'PROCESSING', 1, 5, now(), now(), 'be2-worker',
			        gen_random_uuid(), now() - interval '1 second', false, '{"schema_version":1}'::jsonb,
			        '{"schema_version":1}'::jsonb)
			""", noticeJob, "notice-" + noticeJob);

		jobs.recoverExpiredLeases();

		assertThat(row(noticeJob)).containsEntry("job_status", "PROCESSING").containsEntry("lease_owner", "be2-worker");
		// 요청·시작 시각은 앱 시계라 DB now()보다 조금 앞설 수 있다
		jdbc.update("UPDATE external_api_sync_jobs SET job_status = 'CANCELLED', "
			+ "completed_at = GREATEST(now(), requested_at, started_at), lease_owner = NULL, "
			+ "lease_token = NULL, lease_expires_at = NULL WHERE id = ?", noticeJob);
	}

	@Test
	void 작업자는_맞는_수집기에_넘기고_결과를_기록한다() {
		UUID done = jobs.enqueue(command("NTS", "BUSINESS_STATUS", "key-" + UUID.randomUUID())).jobId();
		UUID retry = jobs.enqueue(command("G2B", "AWARD", "key-" + UUID.randomUUID())).jobId();
		UUID crash = jobs.enqueue(command("NTIS", "PROJECT", "key-" + UUID.randomUUID())).jobId();
		UUID missing = jobs.enqueue(command("KIPRIS", "PATENT", "key-" + UUID.randomUUID())).jobId();
		SyncJobWorker worker = new SyncJobWorker(jobs, properties, List.of(
			collector("NTS", "BUSINESS_STATUS", (job, progress) -> {
				progress.save(Map.of("page", 1));
				return new Completed(Map.of("returned", 1));
			}),
			collector("G2B", "AWARD", (job, progress) -> new Failed("TIMEOUT", "시간 초과", true)),
			collector("NTIS", "PROJECT", (job, progress) -> {
				throw new IllegalStateException("파싱 실패");
			})), transactionTemplate);

		assertThat(worker.runOnce()).isEqualTo(4);

		assertThat(row(done)).containsEntry("job_status", "SUCCEEDED");
		assertThat(jdbc.queryForObject("SELECT checkpoint_json ->> 'page' FROM external_api_sync_jobs WHERE id = ?",
			String.class, done)).isEqualTo("1");
		assertThat(row(retry)).containsEntry("job_status", "QUEUED").containsEntry("error_code", "TIMEOUT");
		assertThat(row(crash)).containsEntry("job_status", "QUEUED")
			.containsEntry("error_code", SyncJobWorker.COLLECTOR_ERROR);
		assertThat(row(missing)).containsEntry("job_status", "FAILED")
			.containsEntry("error_code", SyncJobWorker.NO_COLLECTOR);
	}

	@Test
	void 작업자는_한_건씩_가져가_앞_작업이_도는_동안_뒤_작업에_점유를_걸지_않는다() {
		UUID first = jobs.enqueue(command("G2B", "AWARD", "key-" + UUID.randomUUID())).jobId();
		UUID second = jobs.enqueue(command("NTS", "BUSINESS_STATUS", "key-" + UUID.randomUUID())).jobId();
		List<Map<String, Object>> secondWhileFirstRuns = new CopyOnWriteArrayList<>();
		SyncJobWorker worker = new SyncJobWorker(jobs, properties, List.of(
			collector("G2B", "AWARD", (job, progress) -> {
				secondWhileFirstRuns.add(row(second));
				return new Completed(Map.of());
			}),
			collector("NTS", "BUSINESS_STATUS", (job, progress) -> new Completed(Map.of()))), transactionTemplate);

		assertThat(worker.runOnce()).isEqualTo(2);

		assertThat(secondWhileFirstRuns).singleElement().satisfies(seen -> assertThat(seen)
			.containsEntry("job_status", "QUEUED").containsEntry("lease_owner", null)
			.containsEntry("lease_token", null));
		assertThat(row(first)).containsEntry("job_status", "SUCCEEDED");
		assertThat(row(second)).containsEntry("job_status", "SUCCEEDED");
	}

	@Test
	void 점유를_가진_작업만_적재하고_점유를_잃은_작업은_아무것도_쓰지_않는다() {
		UUID kept = jobs.enqueue(command("NTS", "BUSINESS_STATUS", "key-" + UUID.randomUUID())).jobId();
		UUID replaced = jobs.enqueue(command("FSC", "CORP_OUTLINE", "key-" + UUID.randomUUID())).jobId();
		UUID expired = jobs.enqueue(command("G2B", "VENDOR", "key-" + UUID.randomUUID())).jobId();
		List<UUID> written = new CopyOnWriteArrayList<>();
		SyncJobWorker worker = new SyncJobWorker(jobs, properties, List.of(
			collector("NTS", "BUSINESS_STATUS", (job, progress) -> progress.store(() -> { written.add(job.id()); })
				? new Completed(Map.of("returned", 1)) : new LeaseLost()),
			// 외부 응답을 기다리는 사이 다른 작업자가 점유 토큰을 바꿨다
			collector("FSC", "CORP_OUTLINE", (job, progress) -> {
				jdbc.update("UPDATE external_api_sync_jobs SET lease_token = ? WHERE id = ?", UUID.randomUUID(),
					job.id());
				return progress.store(() -> { written.add(job.id()); }) ? new Completed(Map.of()) : new LeaseLost();
			}),
			// 점유 시간이 지났다(회수 전)
			collector("G2B", "VENDOR", (job, progress) -> {
				jdbc.update("UPDATE external_api_sync_jobs SET lease_expires_at = now() - interval '1 minute' "
					+ "WHERE id = ?", job.id());
				return progress.store(() -> { written.add(job.id()); }) ? new Completed(Map.of()) : new LeaseLost();
			})), transactionTemplate);

		worker.runOnce();

		assertThat(written).containsExactly(kept);
		assertThat(row(kept)).containsEntry("job_status", "SUCCEEDED");
		assertThat(row(replaced)).containsEntry("job_status", "PROCESSING");
		assertThat(row(expired)).containsEntry("job_status", "PROCESSING");
		jdbc.update("UPDATE external_api_sync_jobs SET job_status = 'CANCELLED', "
			+ "completed_at = GREATEST(now(), requested_at, started_at), lease_owner = NULL, lease_token = NULL, "
			+ "lease_expires_at = NULL WHERE id IN (?, ?)", replaced, expired);
	}

	@Test
	void 재시도_대기_시간은_실패마다_2배이고_상한이_있다() {
		CollectionProperties config = new CollectionProperties(5, Duration.ofMinutes(5), 5, Duration.ofSeconds(30),
			Duration.ofMinutes(2));

		assertThat(config.backoffAfter(1)).isEqualTo(Duration.ofSeconds(30));
		assertThat(config.backoffAfter(2)).isEqualTo(Duration.ofSeconds(60));
		assertThat(config.backoffAfter(5)).isEqualTo(Duration.ofMinutes(2));
	}

	// helpers

	private EnqueueCommand command(String source, String domain, String key) {
		return new EnqueueCommand(companyId, source, domain, Map.of("bizno", "1234567890"),
			Map.of("periodFrom", "2023-01-01"), key);
	}

	private Map<String, Object> row(UUID jobId) {
		return jdbc.queryForMap("""
			SELECT job_status, error_code, lease_owner, lease_token, collection_complete
			FROM external_api_sync_jobs WHERE id = ?
			""", jobId);
	}

	private static SourceCollector collector(String source, String domain, Body body) {
		return new SourceCollector() {
			@Override
			public String sourceSystem() {
				return source;
			}

			@Override
			public String domainCode() {
				return domain;
			}

			@Override
			public Outcome collect(SyncJob job, Progress progress) {
				return body.collect(job, progress);
			}
		};
	}

	@FunctionalInterface
	private interface Body {

		SourceCollector.Outcome collect(SyncJob job, SourceCollector.Progress progress);
	}

	private UUID createCompany() {
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		transactionTemplate.executeWithoutResult(status -> companies.insertIfAbsent(IdGenerator.newId(), brn, "테스트"));
		return companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
	}
}

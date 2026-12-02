package a509.sai42.company.profile.sync;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.collection.SyncJobService;
import a509.sai42.collection.SyncJobService.EnqueueCommand;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 공개 정보 정기 갱신. 테스트 DB에는 다른 테스트의 기업도 있으므로 상한을 크게 둔 서비스로 돌리고, 이 기업의 작업만 본다.
 * 테스트 환경에 수집기가 켜진 출처는 국세청·금융위·나라장터·국민연금이다(NTIS·KIPRIS는 키가 없어 작업이 생기지 않음).
 */
@IntegrationTest
class ProfileRefreshServiceTest {

	@Autowired
	ProfileRefreshRepository repository;

	@Autowired
	ProfileSyncService syncs;

	@Autowired
	SyncJobService jobs;

	@Autowired
	CompanyRepository companies;

	@Autowired
	UserRepository users;

	@Autowired
	MembershipCommandService membershipCommands;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate transactionTemplate;

	@Autowired
	Clock clock;

	private ProfileRefreshService service;

	@BeforeEach
	void setUp() {
		cancelActiveJobs();
		service = new ProfileRefreshService(repository, syncs, new ProfileRefreshProperties(100_000, null, 0),
			clock);
	}

	// 다른 테스트의 작업자가 이 테스트가 만든 작업을 집지 않게 한다
	@AfterEach
	void tearDown() {
		cancelActiveJobs();
	}

	@Test
	void 주기가_된_도메인만_다시_수집하고_같은_날_다시_돌아도_작업을_더_만들지_않는다() {
		UUID companyId = companyWithMember();
		Instant now = clock.instant();
		succeeded(companyId, "NTS", "BUSINESS_STATUS", now.minus(8, ChronoUnit.DAYS));
		succeeded(companyId, "G2B", "SANCTION", now.minus(2, ChronoUnit.DAYS));
		succeeded(companyId, "G2B", "VENDOR", now.minus(10, ChronoUnit.DAYS));
		succeeded(companyId, "G2B", "AWARD", now.minus(31, ChronoUnit.DAYS));
		succeeded(companyId, "FSC", "CORP_OUTLINE", now.minus(91, ChronoUnit.DAYS));
		// 오늘 받은 국민연금은 날짜와 관계없이 이번 달 다시 받지 않는다
		succeeded(companyId, "NPS", "WORKPLACE", now);

		service.refreshDue();

		assertThat(activeDomains(companyId)).containsExactlyInAnyOrder("NTS/BUSINESS_STATUS", "G2B/AWARD",
			"FSC/CORP_OUTLINE");
		assertThat(jdbc.queryForList("""
			SELECT DISTINCT j.scope_json ->> 'trigger' FROM external_api_sync_jobs j
			JOIN company_source_connections c ON c.id = j.company_source_connection_id
			WHERE c.company_id = ? AND j.job_status = 'QUEUED'
			""", String.class, companyId)).containsExactly("SCHEDULED");

		// 같은 날 다시 돌면(재시작 등) 수집 중이라 건너뛰고, 작업이 끝났어도 날짜가 든 멱등 키라 새로 만들지 않는다
		service.refreshDue();
		assertThat(activeDomains(companyId)).hasSize(3);
		jdbc.update("""
			UPDATE external_api_sync_jobs SET job_status = 'FAILED', completed_at = GREATEST(now(), requested_at),
			    attempt_count = 1, started_at = requested_at, error_code = 'TEST'
			WHERE job_status = 'QUEUED' AND company_source_connection_id IN (
			    SELECT id FROM company_source_connections WHERE company_id = ?)
			""", companyId);
		long before = jobCount(companyId);
		ProfileRefreshService.RunReport report = service.refreshDue();
		assertThat(jobCount(companyId)).isEqualTo(before);
		assertThat(report.failed()).isZero();
	}

	@Test
	void 연결_회원이_없는_기업과_수집_중인_기업은_건너뛴다() {
		UUID noMember = company();
		UUID busy = companyWithMember();
		jobs.enqueue(new EnqueueCommand(busy, "NTS", "BUSINESS_STATUS", Map.of("bizno", "0000000000"), Map.of(),
			"test:" + UUID.randomUUID()));

		service.refreshDue();

		assertThat(jobCount(noMember)).isZero();
		assertThat(activeDomains(busy)).containsExactly("NTS/BUSINESS_STATUS");
	}

	@Test
	void 수집한_적_없는_도메인은_바로_수집한다() {
		UUID companyId = companyWithMember();

		service.refreshDue();

		assertThat(activeDomains(companyId)).contains("NTS/BUSINESS_STATUS", "FSC/CORP_OUTLINE", "G2B/VENDOR",
			"G2B/SANCTION", "G2B/AWARD");
	}

	private UUID companyWithMember() {
		UUID companyId = company();
		UUID adminId = users.save(User.signUp("user-" + UUID.randomUUID() + "@sai42.co.kr", "관리자",
			"{bcrypt}not-used", Instant.now())).getId();
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.confirmFirstAdmin(adminId, companyId, Instant.now()));
		return companyId;
	}

	private UUID company() {
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		transactionTemplate.executeWithoutResult(status -> companies.insertIfAbsent(IdGenerator.newId(), brn, "테스트"));
		return companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
	}

	// 성공한 수집 1건(046 last_success_at은 수집 성공 때 SyncJobService가 채우는 값)
	private void succeeded(UUID companyId, String source, String domain, Instant at) {
		UUID jobId = jobs.enqueue(new EnqueueCommand(companyId, source, domain, Map.of("bizno", "0000000000"),
			Map.of(), "test:" + UUID.randomUUID())).jobId();
		jdbc.update("""
			UPDATE external_api_sync_jobs SET job_status = 'SUCCEEDED', attempt_count = 1, started_at = requested_at,
			    completed_at = GREATEST(now(), requested_at), collection_complete = true,
			    completion_evidence_json = '{"schema_version":1}'::jsonb
			WHERE id = ?
			""", jobId);
		jdbc.update("""
			UPDATE company_source_connections SET last_success_at = ?
			WHERE company_id = ? AND source_system = ? AND domain_code = ?
			""", Timestamp.from(at), companyId, source, domain);
	}

	private List<String> activeDomains(UUID companyId) {
		return jdbc.queryForList("""
			SELECT c.source_system || '/' || c.domain_code FROM external_api_sync_jobs j
			JOIN company_source_connections c ON c.id = j.company_source_connection_id
			WHERE c.company_id = ? AND j.job_status IN ('QUEUED', 'PROCESSING')
			""", String.class, companyId);
	}

	private long jobCount(UUID companyId) {
		return jdbc.queryForObject("""
			SELECT count(*) FROM external_api_sync_jobs j
			JOIN company_source_connections c ON c.id = j.company_source_connection_id WHERE c.company_id = ?
			""", Long.class, companyId);
	}

	private void cancelActiveJobs() {
		jdbc.update("UPDATE external_api_sync_jobs SET job_status = 'CANCELLED', "
			+ "completed_at = GREATEST(now(), requested_at, started_at), "
			+ "lease_owner = NULL, lease_token = NULL, lease_expires_at = NULL "
			+ "WHERE job_type = 'COMPANY' AND job_status IN ('QUEUED', 'PROCESSING')");
	}
}

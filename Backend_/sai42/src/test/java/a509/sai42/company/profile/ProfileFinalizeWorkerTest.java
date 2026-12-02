package a509.sai42.company.profile;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.collection.SyncJobService;
import a509.sai42.collection.SyncJobService.EnqueueCommand;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.profile.collect.SourceRecords;
import a509.sai42.company.profile.collect.SourceRecords.Observation;
import a509.sai42.company.profile.collect.SourceRecords.Source;
import a509.sai42.integration.support.ApiCallRecorder;
import a509.sai42.integration.support.ApiCallRequest;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 수집 후 프로필 자동 확정과 재분석 요청 기록(ERD 138, API 10.1). 작업 완료 시각은 대기 시간(10초)보다 앞으로 둔다.
 */
@IntegrationTest
class ProfileFinalizeWorkerTest {

	@Autowired
	ProfileFinalizeWorker worker;

	@Autowired
	SourceRecords records;

	@Autowired
	SyncJobService syncJobs;

	@Autowired
	ApiCallRecorder apiCallRecorder;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	CompanyRepository companies;

	@Autowired
	UserRepository users;

	@Autowired
	TransactionTemplate transactionTemplate;

	@Autowired
	JsonMapper jsonMapper;

	@Autowired
	ProfileChangeOutbox profileChanges;

	private UUID companyId;

	@BeforeEach
	void setUp() {
		companyId = createCompany();
		UUID callId = apiCallRecorder.start(ApiCallRequest.of("FSC", "GetCorpBasicInfoService_V2", "getCorpOutline_V2",
			Map.of(), Map.of()));
		records.observe(Observation.verified(new Source(companyId, callId, "FSC", "getCorpOutline_V2"),
			ProfileFields.COMPANY_NAME, "주식회사 사이", null, LocalDate.parse("2026-10-30"), "/items/0", "/corpNm"));
	}

	@Test
	void 빠른_출처가_끝나고_대기_시간이_지나면_확정하고_후보가_있으면_재분석_요청을_남긴다() {
		addMember("ADMIN_CANDIDATE", "AFFILIATION_REQUIRED");
		job("NTS", "BUSINESS_STATUS", "SUCCEEDED", "2000-01-01T00:00:00Z");
		job("FSC", "CORP_OUTLINE", "SUCCEEDED", "2000-01-01T00:00:01Z");

		// 완료 시각이 가장 이른 기업부터 묶음에 들어간다
		assertThat(worker.runOnce()).isPositive();

		assertThat(revisions()).containsExactly("PUBLIC_ONLY");
		List<Map<String, Object>> events = events();
		assertThat(events).hasSize(1);
		Map<String, Object> event = events.getFirst();
		assertThat(event).containsEntry("event_type", "company.profile.changed.v1")
			.containsEntry("trigger_type", "COMPANY_PROFILE_CHANGED").containsEntry("change_type", "ADDED")
			.containsEntry("data_basis", "PUBLIC_ONLY").containsEntry("delivery_status", "QUEUED")
			.containsEntry("aggregate_type", "COMPANY_PROFILE").containsEntry("source_profile_version", 1L);
		JsonNode payload = jsonMapper.readTree(event.get("payload").toString());
		assertThat(payload.get("dispatchRequestId").asString()).isEqualTo(event.get("id").toString());
		assertThat(payload.get("companyId").asString()).isEqualTo(companyId.toString());
		assertThat(payload.get("changedResource").get("type").asString()).isEqualTo("COMPANY_PROFILE");
		assertThat(payload.get("changedResource").get("id").asString())
			.isEqualTo(event.get("aggregate_id").toString());
		assertThat(payload.get("changedResource").get("version").asLong()).isEqualTo(1);
		assertThat(payload.get("sourceVersions").get("companyProfileVersion").asLong()).isEqualTo(1);
		assertThat(payload.get("affectedNoticeIds").isEmpty()).isTrue();
		assertThat(payload.get("sourceVersions").get("noticeVersionId").isNull()).isTrue();
		assertThat(payload.get("requestedAt").asString()).endsWith("Z");
	}

	@Test
	void 확정_때_후보가_없던_기업에_후보가_생기면_최신_공개_버전을_한_번만_요청한다() {
		// 관리자 권한 회수 등으로 관리자가 없어진 기업: 확정 당시에는 연결 회원만 있어 공개 범위를 보내지 않았다
		addMember("MEMBER", "CONNECTED");
		job("NTS", "BUSINESS_STATUS", "SUCCEEDED", "2000-01-01T00:00:00Z");
		assertThat(worker.finalizeIfDue(companyId)).isTrue();
		assertThat(events()).extracting(event -> event.get("data_basis")).containsExactly("COMPANY_SHARED");
		UUID candidate = addMember("ADMIN_CANDIDATE", "AFFILIATION_REQUIRED");

		UUID dispatch = recordForNewCandidate(candidate);

		assertThat(dispatch).isNotNull();
		Map<String, Object> event = jdbc.queryForMap("""
			SELECT data_basis, change_type, requested_by_user_id, aggregate_id FROM company_outbox_events WHERE id = ?
			""", dispatch);
		assertThat(event).containsEntry("data_basis", "PUBLIC_ONLY").containsEntry("change_type", "ADDED")
			.containsEntry("requested_by_user_id", candidate);
		assertThat(event.get("aggregate_id")).isEqualTo(jdbc.queryForObject("""
			SELECT id FROM company_profile_revisions WHERE company_id = ? AND data_basis = 'PUBLIC_ONLY'
			""", UUID.class, companyId));
		// 같은 버전으로 다시 후보가 생겨도 다시 보내지 않는다
		UUID another = addMember("ADMIN_CANDIDATE", "AFFILIATION_REQUIRED");
		UUID again = recordForNewCandidate(another);
		assertThat(again).isNull();
		assertThat(events()).hasSize(2);
	}

	@Test
	void 확정_전에_후보가_생기면_요청하지_않는다() {
		UUID candidate = addMember("ADMIN_CANDIDATE", "AFFILIATION_REQUIRED");

		UUID dispatch = recordForNewCandidate(candidate);
		assertThat(dispatch).isNull();
		assertThat(events()).isEmpty();
	}

	@Test
	void 빠른_출처가_진행_중이거나_대기_시간_전이면_확정하지_않는다() {
		job("NTS", "BUSINESS_STATUS", "SUCCEEDED", "2000-01-01T00:00:00Z");
		job("G2B", "VENDOR", "QUEUED", null);

		assertThat(worker.finalizeIfDue(companyId)).isFalse();

		jdbc.update("UPDATE external_api_sync_jobs SET job_status = 'CANCELLED' WHERE job_status = 'QUEUED' AND id IN "
			+ "(SELECT j.id FROM external_api_sync_jobs j JOIN company_source_connections c "
			+ "ON c.id = j.company_source_connection_id WHERE c.company_id = ?)", companyId);
		job("FSC", "CORP_OUTLINE", "SUCCEEDED", Instant.now().toString());
		assertThat(worker.finalizeIfDue(companyId)).isFalse();
		assertThat(revisions()).isEmpty();
	}

	@Test
	void 느린_출처는_빠른_출처가_끝난_뒤라면_진행_중이어도_확정한다() {
		job("NTS", "BUSINESS_STATUS", "SUCCEEDED", "2000-01-01T00:00:00Z");
		job("G2B", "AWARD", "QUEUED", null);

		assertThat(worker.finalizeIfDue(companyId)).isTrue();
		assertThat(worker.finalizeIfDue(companyId)).isFalse();
	}

	@Test
	void 확정_뒤_끝난_작업이_있으면_다음_버전을_만들고_내용이_같으면_재분석_요청을_남기지_않는다() {
		addMember("ADMIN_CANDIDATE", "AFFILIATION_REQUIRED");
		job("NTS", "BUSINESS_STATUS", "SUCCEEDED", "2000-01-01T00:00:00Z");
		assertThat(worker.finalizeIfDue(companyId)).isTrue();
		backdateRevisions();

		// 같은 출처를 다시 수집해 내용이 같다(수집 시각만 다름)
		job("NTS", "BUSINESS_STATUS", "SUCCEEDED", "2001-01-01T00:00:00Z");
		assertThat(worker.finalizeIfDue(companyId)).isTrue();
		assertThat(revisions()).containsExactly("PUBLIC_ONLY", "PUBLIC_ONLY");
		assertThat(events()).extracting(event -> event.get("change_type")).containsExactly("ADDED");
		backdateRevisions();

		// 새 출처가 끝나 수집 상태가 바뀌면 MODIFIED
		job("FSC", "CORP_OUTLINE", "SUCCEEDED", "2002-01-01T00:00:00Z");
		assertThat(worker.finalizeIfDue(companyId)).isTrue();
		assertThat(events()).extracting(event -> event.get("change_type")).containsExactly("ADDED", "MODIFIED");
		assertThat(events()).extracting(event -> event.get("source_profile_version")).containsExactly(1L, 3L);
	}

	@Test
	void 공개_범위는_후보가_없으면_보내지_않고_연결_회원이_있으면_회원_범위만_보낸다() {
		addMember("MEMBER", "CONNECTED");
		job("NTS", "BUSINESS_STATUS", "SUCCEEDED", "2000-01-01T00:00:00Z");

		assertThat(worker.finalizeIfDue(companyId)).isTrue();

		assertThat(revisions()).containsExactly("PUBLIC_ONLY", "COMPANY_SHARED");
		assertThat(events()).extracting(event -> event.get("data_basis")).containsExactly("COMPANY_SHARED");
		assertThat(events()).extracting(event -> event.get("change_type")).containsExactly("ADDED");
	}

	@Test
	void 같은_기업을_동시에_확정해도_한_번만_확정한다() throws Exception {
		job("NTS", "BUSINESS_STATUS", "SUCCEEDED", "2000-01-01T00:00:00Z");
		CountDownLatch start = new CountDownLatch(1);
		Callable<Boolean> task = () -> {
			start.await();
			return worker.finalizeIfDue(companyId);
		};
		ExecutorService executor = Executors.newFixedThreadPool(2);
		try {
			Future<Boolean> first = executor.submit(task);
			Future<Boolean> second = executor.submit(task);
			start.countDown();
			assertThat(List.of(first.get(), second.get())).containsExactlyInAnyOrder(true, false);
		} finally {
			executor.shutdownNow();
		}
		assertThat(revisions()).hasSize(1);
	}

	// fixtures

	private void job(String sourceSystem, String domain, String status, String completedAt) {
		UUID jobId = syncJobs.enqueue(new EnqueueCommand(companyId, sourceSystem, domain, Map.of(), Map.of(),
			"test:" + UUID.randomUUID())).jobId();
		if ("QUEUED".equals(status)) {
			return;
		}
		jdbc.update("""
			UPDATE external_api_sync_jobs
			SET job_status = ?, attempt_count = 1, requested_at = CAST(? AS timestamptz),
			    started_at = CAST(? AS timestamptz), completed_at = CAST(? AS timestamptz),
			    collection_complete = true, completion_evidence_json = '{"schema_version":1}'::jsonb
			WHERE id = ?
			""", status, completedAt, completedAt, completedAt, jobId);
	}

	// 확정 시각(basis_at)을 과거로 옮겨, 그 뒤에 끝난 작업을 만들 수 있게 한다
	private void backdateRevisions() {
		jdbc.update("UPDATE company_profile_revisions SET basis_at = '2000-06-01T00:00:00Z' WHERE company_id = ? "
			+ "AND basis_at > '2000-06-01T00:00:00Z' AND revision_no = 1", companyId);
		jdbc.update("UPDATE company_profile_revisions SET basis_at = '2001-06-01T00:00:00Z' WHERE company_id = ? "
			+ "AND revision_no = 2", companyId);
	}

	private List<String> revisions() {
		return jdbc.queryForList("""
			SELECT data_basis FROM company_profile_revisions WHERE company_id = ? AND profile_status = 'FINALIZED'
			ORDER BY revision_no
			""", String.class, companyId);
	}

	private List<Map<String, Object>> events() {
		return jdbc.queryForList("""
			SELECT id, event_type, trigger_type, change_type, data_basis, delivery_status, aggregate_type,
			       aggregate_id, source_profile_version, payload_json::text AS payload
			FROM company_outbox_events WHERE company_id = ?
			ORDER BY source_profile_version
			""", companyId);
	}

	// 가입과 같은 트랜잭션 안에서 부르는 것처럼 호출한다
	private UUID recordForNewCandidate(UUID candidate) {
		return transactionTemplate.execute(status ->
			profileChanges.recordForNewCandidate(companyId, candidate, Instant.now()));
	}

	private UUID addMember(String role, String connectionStatus) {
		UUID userId = users.save(User.signUp("member-" + UUID.randomUUID() + "@sai42.co.kr", "회원",
			"{bcrypt}not-used", Instant.now())).getId();
		jdbc.update("""
			INSERT INTO company_members (id, user_id, company_id, company_role, connection_status, joined_at)
			VALUES (?, ?, ?, ?, ?, CASE WHEN CAST(? AS text) = 'CONNECTED' THEN now() END)
			""", IdGenerator.newId(), userId, companyId, role, connectionStatus, connectionStatus);
		return userId;
	}

	private UUID createCompany() {
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		transactionTemplate.executeWithoutResult(status -> companies.insertIfAbsent(IdGenerator.newId(), brn, "테스트"));
		return companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
	}
}

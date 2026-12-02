package a509.sai42.company.profile.sync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import com.jayway.jsonpath.JsonPath;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 기업 프로필 수집 요청·상태(API 명세 6.10). 실제 수집기(NTS·FSC·G2B 업체·제재·낙찰·NPS)가 있는 출처만 작업이 생기고
 * 수집기가 없는 출처(NTIS·KIPRIS)는 SKIPPED다.
 * 작업자는 돌리지 않고(스케줄 꺼짐) 상태 계산은 작업 행을 직접 바꿔 확인한다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class ProfileSyncApiTest {

	private static final String PATH = "/api/v1/companies/{companyId}/profile-syncs";

	@Autowired
	MockMvc mockMvc;

	@Autowired
	ProfileSyncService profileSyncService;

	@Autowired
	UserRepository users;

	@Autowired
	CompanyRepository companies;

	@Autowired
	MembershipCommandService membershipCommands;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate transactionTemplate;

	private UUID companyId;
	private UUID adminId;

	@BeforeEach
	void setUp() {
		companyId = createCompany();
		adminId = createUser("admin");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.confirmFirstAdmin(adminId, companyId, Instant.now()));
	}

	// 요청

	@Test
	void 관리자_요청은_수집기가_있는_도메인만_작업을_만들고_나머지_출처는_SKIPPED다() throws Exception {
		String body = request(adminId, "{\"mode\":\"REFRESH\"}")
			.andExpect(status().isAccepted())
			.andExpect(jsonPath("$.data.syncId").isString())
			.andExpect(jsonPath("$.data.mode").value("REFRESH"))
			.andExpect(jsonPath("$.data.jobStatus").value("QUEUED"))
			.andExpect(jsonPath("$.data.requestedAt").isString())
			.andExpect(jsonPath("$.data.sourceStatuses.length()").value(7))
			.andExpect(jsonPath("$.data.sourceStatuses[0].source").value("NTS"))
			.andExpect(jsonPath("$.data.sourceStatuses[0].status").value("QUEUED"))
			.andExpect(jsonPath("$.data.sourceStatuses[0].reason").doesNotExist())
			.andExpect(jsonPath("$.data.sourceStatuses[1].source").value("FSC"))
			.andExpect(jsonPath("$.data.sourceStatuses[1].status").value("QUEUED"))
			.andExpect(jsonPath("$.data.sourceStatuses[2].source").value("G2B"))
			.andExpect(jsonPath("$.data.sourceStatuses[2].status").value("QUEUED"))
			.andExpect(jsonPath("$.data.sourceStatuses[3].source").value("NPS"))
			.andExpect(jsonPath("$.data.sourceStatuses[3].status").value("QUEUED"))
			.andExpect(jsonPath("$.data.sourceStatuses[4].source").value("NTIS"))
			.andExpect(jsonPath("$.data.sourceStatuses[4].status").value("SKIPPED"))
			.andExpect(jsonPath("$.data.sourceStatuses[4].reason").value("SOURCE_DISABLED"))
			.andExpect(jsonPath("$.data.sourceStatuses[6].source").value("DART"))
			.andExpect(jsonPath("$.data.sourceStatuses[6].reason").value("SOURCE_EXCLUDED"))
			.andReturn().getResponse().getContentAsString();

		String syncId = JsonPath.read(body, "$.data.syncId");
		List<Map<String, Object>> jobs = jobRows(syncId);
		assertThat(jobs).extracting(job -> job.get("source_system") + "/" + job.get("domain_code"))
			.containsExactlyInAnyOrder("NTS/BUSINESS_STATUS", "FSC/CORP_OUTLINE", "G2B/VENDOR", "G2B/SANCTION",
				"G2B/AWARD", "NPS/WORKPLACE");
		assertThat(jobs).allSatisfy(job -> assertThat(job.get("scope").toString())
			.contains("\"mode\": \"REFRESH\"", "\"bizno\": \"" + brn() + "\""));
	}

	@Test
	void 요청한_출처만_수집한다() throws Exception {
		request(adminId, "{\"mode\":\"INITIAL_BUILD\",\"sources\":[\"DART\",\"NTS\"]}")
			.andExpect(status().isAccepted())
			.andExpect(jsonPath("$.data.sourceStatuses.length()").value(2))
			.andExpect(jsonPath("$.data.sourceStatuses[0].source").value("NTS"))
			.andExpect(jsonPath("$.data.sourceStatuses[1].source").value("DART"))
			.andExpect(jsonPath("$.data.sourceStatuses[1].status").value("SKIPPED"));

		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM external_api_sync_jobs j
			JOIN company_source_connections c ON c.id = j.company_source_connection_id WHERE c.company_id = ?
			""", Integer.class, companyId)).isEqualTo(1);
	}

	@Test
	void 진행_중인_수집이_있으면_새로_만들지_않고_같은_수집을_돌려준다() throws Exception {
		String first = syncIdOf(request(adminId, "{\"mode\":\"INITIAL_BUILD\"}"));
		String again = syncIdOf(request(adminId, "{\"mode\":\"REFRESH\",\"sources\":[\"NTS\"]}")
			.andExpect(status().isAccepted())
			.andExpect(jsonPath("$.data.mode").value("INITIAL_BUILD")));

		assertThat(again).isEqualTo(first);
		assertThat(jobRows(first)).hasSize(6);
	}

	@Test
	void 동시에_요청해도_수집은_한_번만_등록한다() {
		var a = CompletableFuture.supplyAsync(() ->
			profileSyncService.request(adminId, companyId, ProfileSyncMode.REFRESH, null));
		var b = CompletableFuture.supplyAsync(() ->
			profileSyncService.request(adminId, companyId, ProfileSyncMode.REFRESH, null));

		UUID first = a.join().syncId();
		assertThat(b.join().syncId()).isEqualTo(first);
		assertThat(jobRows(first.toString())).hasSize(6);
	}

	@Test
	void 끝난_수집_뒤에는_새_수집을_만든다() throws Exception {
		String first = syncIdOf(request(adminId, "{\"mode\":\"INITIAL_BUILD\"}"));
		finish(first, "NTS", "SUCCEEDED");
		finish(first, "FSC", "SUCCEEDED");
		finish(first, "G2B", "SUCCEEDED");
		finish(first, "NPS", "SUCCEEDED");

		String second = syncIdOf(request(adminId, "{\"mode\":\"REFRESH\"}"));

		assertThat(second).isNotEqualTo(first);
	}

	@Test
	void 모르는_출처나_수집하지_않는_출처만_요청하면_422다() throws Exception {
		request(adminId, "{\"mode\":\"REFRESH\",\"sources\":[\"NTS\",\"ABC\"]}")
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
			.andExpect(jsonPath("$.error.fieldErrors[0].field").value("sources"));
		request(adminId, "{\"mode\":\"REFRESH\",\"sources\":[\"DART\"]}")
			.andExpect(status().isUnprocessableContent());
	}

	@Test
	void 켜진_출처가_없으면_503이고_작업을_만들지_않는다() throws Exception {
		request(adminId, "{\"mode\":\"REFRESH\",\"sources\":[\"NTIS\",\"KIPRIS\"]}")
			.andExpect(status().isServiceUnavailable())
			.andExpect(jsonPath("$.error.code").value("TEMPORARILY_UNAVAILABLE"));

		assertThat(jdbc.queryForObject("SELECT count(*) FROM company_source_connections WHERE company_id = ?",
			Integer.class, companyId)).isZero();
	}

	@Test
	void 관리자가_아니면_요청할_수_없다() throws Exception {
		UUID member = createUser("member");
		insertMember(member, companyId);
		UUID pending = createUser("pending");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.requestToJoin(pending, companyId, false, Instant.now()));
		UUID otherCompany = createCompany();
		UUID candidate = createUser("candidate");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.registerAdminCandidate(candidate, otherCompany));

		request(member, "{\"mode\":\"REFRESH\"}").andExpect(status().isForbidden());
		request(pending, "{\"mode\":\"REFRESH\"}").andExpect(status().isForbidden());
		as(candidate, post(PATH, otherCompany).contentType(MediaType.APPLICATION_JSON)
			.content("{\"mode\":\"REFRESH\"}")).andExpect(status().isForbidden());
	}

	// 상태

	@Test
	void 상태는_작업을_합쳐_계산한다() throws Exception {
		String syncId = syncIdOf(request(adminId, "{\"mode\":\"INITIAL_BUILD\"}"));

		finish(syncId, "NTS", "SUCCEEDED");
		syncStatus(adminId, syncId)
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.jobStatus").value("PROCESSING"))
			.andExpect(jsonPath("$.data.sourceStatuses[0].status").value("SUCCEEDED"))
			.andExpect(jsonPath("$.data.sourceStatuses[0].startedAt").isString())
			.andExpect(jsonPath("$.data.sourceStatuses[0].completedAt").isString())
			.andExpect(jsonPath("$.data.sourceStatuses[2].status").value("QUEUED"))
			.andExpect(jsonPath("$.data.sourceStatuses[2].completedAt").doesNotExist());

		finish(syncId, "FSC", "SUCCEEDED");
		finishDomain(syncId, "G2B", "VENDOR", "SUCCEEDED");
		finishDomain(syncId, "G2B", "AWARD", "FAILED");
		finishDomain(syncId, "G2B", "SANCTION", "SUCCEEDED");
		finish(syncId, "NPS", "SUCCEEDED");
		syncStatus(adminId, syncId)
			.andExpect(jsonPath("$.data.jobStatus").value("PARTIAL"))
			.andExpect(jsonPath("$.data.sourceStatuses[2].status").value("PARTIAL"))
			.andExpect(jsonPath("$.data.sourceStatuses[3].status").value("SUCCEEDED"))
			.andExpect(jsonPath("$.data.sourceStatuses[4].status").value("SKIPPED"));
	}

	@Test
	void 모두_실패하면_FAILED다() throws Exception {
		String syncId = syncIdOf(request(adminId, "{\"mode\":\"INITIAL_BUILD\",\"sources\":[\"NTS\"]}"));
		finish(syncId, "NTS", "FAILED");

		syncStatus(adminId, syncId).andExpect(jsonPath("$.data.jobStatus").value("FAILED"));
	}

	@Test
	void 상태는_회원과_관리자_후보가_보고_가입_승인_대기는_못_본다() throws Exception {
		String syncId = syncIdOf(request(adminId, "{\"mode\":\"INITIAL_BUILD\"}"));
		UUID member = createUser("member");
		insertMember(member, companyId);
		UUID pending = createUser("pending");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.requestToJoin(pending, companyId, false, Instant.now()));

		syncStatus(member, syncId).andExpect(status().isOk());
		syncStatus(pending, syncId)
			.andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("COMPANY_ACCESS_DENIED"));

		UUID otherCompany = createCompany();
		UUID candidate = createUser("candidate");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.registerAdminCandidate(candidate, otherCompany));
		// 후보만 있는 기업은 관리자가 없어 가입 때처럼 최초 수집을 직접 등록한다
		UUID candidateSyncId = transactionTemplate.execute(status ->
			profileSyncService.startInitialBuild(otherCompany).orElseThrow().syncId());
		as(candidate, get(PATH + "/{syncId}", otherCompany, candidateSyncId))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.mode").value("INITIAL_BUILD"));
	}

	@Test
	void 다른_기업의_syncId나_없는_syncId는_404다() throws Exception {
		String syncId = syncIdOf(request(adminId, "{\"mode\":\"INITIAL_BUILD\"}"));
		UUID otherCompany = createCompany();
		UUID otherAdmin = createUser("other-admin");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.confirmFirstAdmin(otherAdmin, otherCompany, Instant.now()));

		as(otherAdmin, get(PATH + "/{syncId}", otherCompany, syncId))
			.andExpect(status().isNotFound())
			.andExpect(jsonPath("$.error.code").value("RESOURCE_NOT_FOUND"));
		syncStatus(adminId, UUID.randomUUID().toString()).andExpect(status().isNotFound());
	}

	private ResultActions request(UUID userId, String body) throws Exception {
		return as(userId, post(PATH, companyId).contentType(MediaType.APPLICATION_JSON).content(body));
	}

	private ResultActions syncStatus(UUID userId, String syncId) throws Exception {
		return as(userId, get(PATH + "/{syncId}", companyId, syncId));
	}

	private ResultActions as(UUID userId, MockHttpServletRequestBuilder request) throws Exception {
		return mockMvc.perform(request.header(DevAuthenticationFilter.HEADER, userId.toString()));
	}

	private static String syncIdOf(ResultActions result) throws Exception {
		return JsonPath.read(result.andReturn().getResponse().getContentAsString(), "$.data.syncId");
	}

	private List<Map<String, Object>> jobRows(String syncId) {
		return jdbc.queryForList("""
			SELECT j.source_system, j.domain_code, j.scope_json::text AS scope FROM external_api_sync_jobs j
			WHERE j.scope_json ->> 'syncId' = ?
			""", syncId);
	}

	private void finish(String syncId, String source, String jobStatus) {
		jdbc.queryForList("SELECT domain_code FROM external_api_sync_jobs WHERE scope_json ->> 'syncId' = ? "
			+ "AND source_system = ?", String.class, syncId, source)
			.forEach(domain -> finishDomain(syncId, source, domain, jobStatus));
	}

	// 작업자 대신 끝난 상태로 바꾼다(047 CHECK: 성공은 수집 완료 + 완료 증거 필요)
	private void finishDomain(String syncId, String source, String domain, String jobStatus) {
		boolean succeeded = "SUCCEEDED".equals(jobStatus);
		jdbc.update("""
			UPDATE external_api_sync_jobs
			SET job_status = ?, attempt_count = 1, started_at = requested_at, completed_at = GREATEST(now(), requested_at),
			    collection_complete = ?, completion_evidence_json = CASE WHEN ? THEN '{"schema_version":1}'::jsonb END
			WHERE scope_json ->> 'syncId' = ? AND source_system = ? AND domain_code = ?
			""", jobStatus, succeeded, succeeded, syncId, source, domain);
	}

	private String brn() {
		return companies.findById(companyId).orElseThrow().getBusinessRegistrationNo();
	}

	private UUID createUser(String prefix) {
		return users.save(User.signUp(prefix + "-" + UUID.randomUUID() + "@sai42.co.kr", "홍길동", "{bcrypt}not-used",
			Instant.now())).getId();
	}

	private UUID createCompany() {
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		transactionTemplate.executeWithoutResult(status -> companies.insertIfAbsent(IdGenerator.newId(), brn, "테스트"));
		return companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
	}

	// 권한 확인용 일반 회원은 승인 절차 없이 직접 넣는다.
	private void insertMember(UUID userId, UUID company) {
		jdbc.update("""
			INSERT INTO company_members (id, user_id, company_id, company_role, connection_status, domain_verified,
			                             joined_at)
			VALUES (?, ?, ?, 'MEMBER', 'CONNECTED', false, now())
			""", IdGenerator.newId(), userId, company);
	}
}

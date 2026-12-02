package a509.sai42.company.profile.workplace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import a509.sai42.collection.SyncJobService;
import a509.sai42.collection.SyncJobService.EnqueueCommand;
import a509.sai42.collection.SyncJobWorker;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.company.profile.DbCompanyProfileQueryService;
import a509.sai42.company.profile.ProfileFinalizer;
import a509.sai42.company.profile.workplace.WorkplaceCandidateService.Decision;
import a509.sai42.company.profile.workplace.WorkplaceCandidateService.WorkplaceCandidate;
import a509.sai42.integration.support.ExternalLookupConfig.LookupRestClientFactory;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 국민연금 사업장 후보 확인. 같은 이름 사업장이 두 곳이라 자동 승인되지 않은 기업에서 회원이 고른다.
 * 국민연금 응답은 MockRestServiceServer로 바꾼다.
 */
@IntegrationTest
class WorkplaceCandidateServiceTest {

	private static final String NPS_URL = "https://apis.data.go.kr/B552015/NpsBplcInfoInqireServiceV2/";
	private static final RestClient.Builder BUILDER = RestClient.builder();
	private static final MockRestServiceServer SERVER =
		MockRestServiceServer.bindTo(BUILDER).ignoreExpectOrder(true).build();

	@TestConfiguration
	static class MockHttp {

		@Bean
		@Primary
		LookupRestClientFactory mockLookupRestClientFactory() {
			return LookupRestClientFactory.using(BUILDER);
		}
	}

	@Autowired
	WorkplaceCandidateService service;

	@Autowired
	SyncJobService jobs;

	@Autowired
	SyncJobWorker worker;

	@Autowired
	ProfileFinalizer finalizer;

	@Autowired
	DbCompanyProfileQueryService profiles;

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

	private UUID companyId;
	private String brn;
	private UUID adminId;

	@BeforeEach
	void setUp() {
		SERVER.reset();
		jdbc.update("UPDATE external_api_sync_jobs SET job_status = 'CANCELLED', "
			+ "completed_at = GREATEST(now(), requested_at, started_at), "
			+ "lease_owner = NULL, lease_token = NULL, lease_expires_at = NULL "
			+ "WHERE job_type = 'COMPANY' AND job_status IN ('QUEUED', 'PROCESSING')");
		brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		transactionTemplate.executeWithoutResult(status -> companies.insertIfAbsent(IdGenerator.newId(), brn, "테스트"));
		companyId = companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
		jdbc.update("UPDATE companies SET company_name_cache = '주식회사 사이42' WHERE id = ?", companyId);
		adminId = createUser("관리자");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.confirmFirstAdmin(adminId, companyId, Instant.now()));
		// 같은 이름 사업장 두 곳(본사 지역을 몰라 고를 수 없음) → 후보만 남는다
		npsSearch();
		jobs.enqueue(new EnqueueCommand(companyId, "NPS", "WORKPLACE", Map.of("bizno", brn), Map.of(),
			"test:" + UUID.randomUUID()));
		worker.runOnce();
		finalizer.finalizeProfile(companyId, "TEST");
		SERVER.reset();
	}

	@Test
	void 회원이_승인하면_가입자_수가_생기고_다른_사업장을_승인하면_앞선_승인은_거절된다() {
		List<WorkplaceCandidate> listed = service.list(adminId, companyId);
		assertThat(listed).extracting(WorkplaceCandidate::state).containsOnly("UNREVIEWED");
		UUID first = listed.get(0).candidateId();
		UUID second = listed.get(1).candidateId();

		approveWith(first, 68);
		WorkplaceCandidate approved = service.list(adminId, companyId).stream()
			.filter(candidate -> candidate.candidateId().equals(first)).findFirst().orElseThrow();
		assertThat(approved.state()).isEqualTo("APPROVED");
		assertThat(approved.reviewedBy()).isEqualTo(new WorkplaceCandidateService.Reviewer("USER", "관리자"));
		assertThat(subscriberCount()).isEqualTo(68);
		assertThat(jdbc.queryForObject("SELECT reviewed_by_user_id FROM company_match_candidates WHERE id = ?",
			UUID.class, first)).isEqualTo(adminId);

		approveWith(second, 12);
		assertThat(state(first)).isEqualTo("REJECTED");
		assertThat(state(second)).isEqualTo("APPROVED");
		assertThat(subscriberCount()).isEqualTo(12);
	}

	@Test
	void 예전에_쌓인_같은_사업장_후보가_있어도_목록은_사업장마다_최신_한_건이다() {
		// 이전 수집 방식이 남긴 중복(같은 사업장·같은 달, 먼저 만든 행)
		jdbc.update("""
			INSERT INTO company_match_candidates (id, created_at, api_call_id, company_id, source_system, candidate_type,
			    candidate_business_key, candidate_name, candidate_identifiers_json, match_basis_json, review_status,
			    reviewed_by_ref, reviewed_at, decision_reason, record_locator, source_ref_json)
			SELECT gen_random_uuid(), created_at - interval '1 hour', api_call_id, company_id, source_system,
			       candidate_type, candidate_business_key, candidate_name, candidate_identifiers_json, match_basis_json,
			       'APPROVED', 'system:nps-match-v1', now(), '이전 자동 승인', record_locator || '/old', source_ref_json
			FROM company_match_candidates WHERE company_id = ? AND candidate_type = 'NPS_WORKPLACE'
			""", companyId);

		List<WorkplaceCandidate> listed = service.list(adminId, companyId);

		assertThat(listed).hasSize(2);
		assertThat(listed).extracting(WorkplaceCandidate::state).containsOnly("UNREVIEWED");
	}

	@Test
	void 승인한_사업장을_거절하면_가입자_수가_프로필에서_빠진다() {
		UUID first = service.list(adminId, companyId).getFirst().candidateId();
		approveWith(first, 68);

		service.decide(adminId, companyId, first, Decision.REJECTED);

		assertThat(state(first)).isEqualTo("REJECTED");
		assertThat(profiles.findLatestProfile(companyId, DataBasis.COMPANY_SHARED).orElseThrow()
			.items(ProfileFields.NPS_SUBSCRIBER_COUNT)).isEmpty();
	}

	@Test
	void 자료_월이_바뀐_뒤_승인한_사업장을_거절해도_가입자_수가_남지_않는다() {
		// 후보는 9월 자료로 생겼고, 승인할 때 다시 조회하니 10월 자료다
		UUID first = service.list(adminId, companyId).getFirst().candidateId();
		approveWith(first, 68, "202610");
		assertThat(profiles.findLatestProfile(companyId, DataBasis.COMPANY_SHARED).orElseThrow()
			.items(ProfileFields.NPS_SUBSCRIBER_COUNT)).extracting(item -> item.scope().get("month"))
			.containsExactly("2026-10");

		service.decide(adminId, companyId, first, Decision.REJECTED);

		assertThat(profiles.findLatestProfile(companyId, DataBasis.COMPANY_SHARED).orElseThrow()
			.items(ProfileFields.NPS_SUBSCRIBER_COUNT)).isEmpty();
		// 회원 결정은 원문 위치처럼 관측으로 남기지 않는다
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM source_observations WHERE company_id = ? AND record_locator LIKE '/decisions/%'
			""", Long.class, companyId)).isZero();
	}

	@Test
	void 국민연금_조회가_실패하면_승인하지_않는다() {
		UUID first = service.list(adminId, companyId).getFirst().candidateId();
		SERVER.expect(requestTo(startsWith(NPS_URL + "getBassInfoSearchV2"))).andRespond(withServerError());

		assertThatThrownBy(() -> service.decide(adminId, companyId, first, Decision.APPROVED))
			.isInstanceOf(BusinessException.class).extracting(e -> ((BusinessException)e).getErrorCode())
			.isEqualTo(CommonErrorCode.EXTERNAL_API_UNAVAILABLE);
		assertThat(state(first)).isEqualTo("UNREVIEWED");
	}

	@Test
	void 관리자_후보는_볼_수_없다() {
		String otherBrn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		transactionTemplate.executeWithoutResult(status ->
			companies.insertIfAbsent(IdGenerator.newId(), otherBrn, "후보"));
		UUID otherCompany = companies.findByBusinessRegistrationNo(otherBrn).orElseThrow().getId();
		UUID candidate = createUser("후보");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.registerAdminCandidate(candidate, otherCompany));

		assertThatThrownBy(() -> service.list(candidate, otherCompany)).isInstanceOf(BusinessException.class)
			.extracting(e -> ((BusinessException)e).getErrorCode())
			.isEqualTo(CommonErrorCode.AFFILIATION_VERIFICATION_REQUIRED);
	}

	private void approveWith(UUID candidateId, int subscribers) {
		approveWith(candidateId, subscribers, "202609");
	}

	private void approveWith(UUID candidateId, int subscribers, String month) {
		SERVER.reset();
		npsSearch(month);
		SERVER.expect(requestTo(startsWith(NPS_URL + "getDetailInfoSearchV2"))).andRespond(withSuccess("""
			{"response":{"header":{"resultCode":"00"},"body":{"items":{"item":{"jnngpCnt":%d,"scsnDt":"00010101"}}}}}
			""".formatted(subscribers), MediaType.APPLICATION_JSON));
		service.decide(adminId, companyId, candidateId, Decision.APPROVED);
	}

	private void npsSearch() {
		npsSearch("202609");
	}

	private void npsSearch(String month) {
		String rows = row("2001", "41", "590", month) + "," + row("2003", "11", "680", month);
		SERVER.expect(requestTo(startsWith(NPS_URL + "getBassInfoSearchV2"))).andRespond(withSuccess("""
			{"response":{"header":{"resultCode":"00","resultMsg":"NORMAL SERVICE."},
			 "body":{"items":{"item":[%s]},"numOfRows":100,"pageNo":1,"totalCount":2}}}
			""".formatted(rows), MediaType.APPLICATION_JSON));
	}

	private String row(String seq, String sido, String sigungu, String month) {
		return """
			{"seq":%s,"dataCrtYm":"%s","wkplNm":"주식회사 사이42","bzowrRgstNo":"%s****","wkplRoadNmDtlAddr":"주소",
			 "ldongAddrMgplDgCd":"%s","ldongAddrMgplSgguCd":"%s","ldongAddrMgplSgguEmdCd":"101",
			 "wkplJnngStcd":"1","wkplStylDvcd":"1"}
			""".formatted(seq, month, brn.substring(0, 6), sido, sigungu);
	}

	private String state(UUID candidateId) {
		return jdbc.queryForObject("SELECT review_status FROM company_match_candidates WHERE id = ?", String.class,
			candidateId);
	}

	private Object subscriberCount() {
		return profiles.findLatestProfile(companyId, DataBasis.COMPANY_SHARED).orElseThrow()
			.items(ProfileFields.NPS_SUBSCRIBER_COUNT).getFirst().value();
	}

	private UUID createUser(String name) {
		return users.save(User.signUp("user-" + UUID.randomUUID() + "@sai42.co.kr", name, "{bcrypt}not-used",
			Instant.now())).getId();
	}
}

package a509.sai42.company.profile.workplace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.time.Instant;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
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
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import a509.sai42.collection.SyncJobService;
import a509.sai42.collection.SyncJobService.EnqueueCommand;
import a509.sai42.collection.SyncJobWorker;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.api.CompanyNpsEnrollmentQueryService;
import a509.sai42.company.api.NpsEnrollment;
import a509.sai42.company.api.NpsEnrollment.Reason;
import a509.sai42.company.api.NpsEnrollment.Status;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.company.profile.collect.SourceRecords;
import a509.sai42.company.profile.workplace.WorkplaceCandidateService.Decision;
import a509.sai42.integration.support.ExternalLookupConfig.LookupRestClientFactory;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 국민연금 가입 확인 판정. 국민연금 응답은 MockRestServiceServer로 바꾸고 실제 수집기로 후보·월별 기록을 만든다.
 */
@IntegrationTest
class NpsEnrollmentServiceTest {

	private static final String NPS_URL = "https://apis.data.go.kr/B552015/NpsBplcInfoInqireServiceV2/";
	private static final RestClient.Builder BUILDER = RestClient.builder();
	private static final MockRestServiceServer SERVER =
		MockRestServiceServer.bindTo(BUILDER).ignoreExpectOrder(true).build();
	private static final DateTimeFormatter DATA_MONTH = DateTimeFormatter.ofPattern("yyyyMM");

	@TestConfiguration
	static class MockHttp {

		@Bean
		@Primary
		LookupRestClientFactory mockLookupRestClientFactory() {
			return LookupRestClientFactory.using(BUILDER);
		}
	}

	@Autowired
	CompanyNpsEnrollmentQueryService enrollments;

	@Autowired
	WorkplaceCandidateService candidates;

	@Autowired
	SyncJobService jobs;

	@Autowired
	SyncJobWorker worker;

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
	// 국민연금 자료는 약 2개월 늦게 나온다
	private final YearMonth recent = YearMonth.now(SourceRecords.KST).minusMonths(2);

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
	}

	@Test
	void 수집_전이면_판단할_수_없다() {
		assertResult(Reason.NOT_COLLECTED);
	}

	@Test
	void 유일한_가입_사업장이_자동_승인되면_확인된다() {
		collect(recent, "1", 51, "2001");

		NpsEnrollment result = assertResult(Reason.ACTIVE_WORKPLACE);
		assertThat(result.status()).isEqualTo(Status.CONFIRMED);
		assertThat(result.basisMonth()).isEqualTo(recent);
		assertThat(result.subscriberCount()).isEqualTo(51L);
		assertThat(result.collectedAt()).isNotNull();
		assertThat(result.policyVersion()).isEqualTo(NpsEnrollmentService.POLICY_VERSION);
	}

	@Test
	void 가입자_수가_0명이어도_가입_사업장이면_확인된다() {
		collect(recent, "1", 0, "2001");

		assertThat(assertResult(Reason.ACTIVE_WORKPLACE).subscriberCount()).isZero();
	}

	@Test
	void 같은_이름_사업장이_여럿이면_회원_확인_전까지_미확인이다() throws Exception {
		collect(recent, "1", 0, "2001", "2003");
		assertResult(Reason.CANDIDATE_REVIEW_PENDING);

		UUID adminId = users.save(User.signUp("user-" + UUID.randomUUID() + "@sai42.co.kr", "관리자",
			"{bcrypt}not-used", Instant.now())).getId();
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.confirmFirstAdmin(adminId, companyId, Instant.now()));
		UUID candidateId = jdbc.queryForObject("SELECT id FROM company_match_candidates WHERE company_id = ? "
			+ "AND candidate_business_key = '2001'", UUID.class, companyId);
		SERVER.reset();
		npsSearch(recent, "1", "2001", "2003");
		npsDetail(30);
		candidates.decide(adminId, companyId, candidateId, Decision.APPROVED);

		assertThat(assertResult(Reason.ACTIVE_WORKPLACE).subscriberCount()).isEqualTo(30L);
	}

	@Test
	void 검색_결과가_없으면_사업장_없음이다() {
		collect(recent, "1", 0);

		assertResult(Reason.NO_WORKPLACE_FOUND);
	}

	@Test
	void 승인_사업장_자료가_오래되면_판단할_수_없다() {
		YearMonth old = recent.minusMonths(NpsEnrollmentService.MAX_AGE_MONTHS);
		collect(old, "1", 12, "2001");

		NpsEnrollment result = assertResult(Reason.DATA_STALE);
		assertThat(result.basisMonth()).isEqualTo(old);
		assertThat(result.subscriberCount()).isEqualTo(12L);
	}

	@Test
	void 다음_달_자료에서_탈퇴로_나오면_미확인이다() {
		collect(recent.minusMonths(1), "1", 12, "2001");
		assertResult(Reason.ACTIVE_WORKPLACE);

		collect(recent, "2", 0, "2001");

		assertResult(Reason.WORKPLACE_WITHDRAWN);
	}

	@Test
	void 수집이_실패만_했으면_수집_실패이고_성공한_뒤_실패는_이전_자료로_판정한다() {
		UUID failed = enqueue();
		markFailed(failed);
		assertResult(Reason.COLLECTION_FAILED);

		collect(recent, "1", 51, "2001");
		markFailed(enqueue());

		assertResult(Reason.ACTIVE_WORKPLACE);
	}

	@Test
	void 같은_달에_탈퇴로_다시_수집되면_미확인이다() {
		collect(recent, "1", 51, "2001");
		assertResult(Reason.ACTIVE_WORKPLACE);

		collect(recent, "2", 0, "2001");

		NpsEnrollment result = assertResult(Reason.WORKPLACE_WITHDRAWN);
		assertThat(result.subscriberCount()).isNull();
	}

	@Test
	void 같은_달에_다시_수집하면_최근_수집의_가입자_수를_쓴다() {
		collect(recent, "1", 51, "2001");
		collect(recent, "1", 0, "2001");

		assertThat(assertResult(Reason.ACTIVE_WORKPLACE).subscriberCount()).isZero();
	}

	@Test
	void 쪽_상한을_넘어_실패한_수집의_후보는_판정에_쓰지_않는다() {
		YearMonth previous = recent.minusMonths(1);
		collect(previous, "1", 51, "2001");

		// 새 월 검색 결과가 쪽 상한을 넘어 받은 후보만 저장하고 실패로 끝난다
		SERVER.reset();
		SERVER.expect(ExpectedCount.manyTimes(), requestTo(startsWith(NPS_URL + "getBassInfoSearchV2")))
			.andRespond(withSuccess(searchBody(recent, "1", 100_000, "2001"), MediaType.APPLICATION_JSON));
		UUID overLimit = enqueue();
		worker.runOnce();
		assertThat(jdbc.queryForObject("SELECT job_status FROM external_api_sync_jobs WHERE id = ?", String.class,
			overLimit)).isEqualTo("FAILED");

		NpsEnrollment result = assertResult(Reason.ACTIVE_WORKPLACE);
		assertThat(result.basisMonth()).isEqualTo(previous);
		assertThat(result.subscriberCount()).isEqualTo(51L);
	}

	private NpsEnrollment assertResult(Reason reason) {
		NpsEnrollment result = enrollments.findCurrent(companyId);
		assertThat(result.reason()).isEqualTo(reason);
		return result;
	}

	// 가입 상태 코드(1 가입, 2 탈퇴)인 같은 이름 사업장들로 국민연금 수집을 한 번 돌린다. 하나면 상세(가입자 수)도 응답한다
	private void collect(YearMonth month, String joinStatus, int subscribers, String... seqs) {
		SERVER.reset();
		npsSearch(month, joinStatus, seqs);
		if (seqs.length == 1 && "1".equals(joinStatus)) {
			npsDetail(subscribers);
		}
		enqueue();
		worker.runOnce();
	}

	private UUID enqueue() {
		return jobs.enqueue(new EnqueueCommand(companyId, "NPS", "WORKPLACE", Map.of("bizno", brn), Map.of(),
			"test:" + UUID.randomUUID())).jobId();
	}

	private void markFailed(UUID jobId) {
		jdbc.update("UPDATE external_api_sync_jobs SET job_status = 'FAILED', "
			+ "completed_at = GREATEST(now(), requested_at), error_code = 'LOOKUP_FAILED' WHERE id = ?", jobId);
	}

	private void npsSearch(YearMonth month, String joinStatus, String... seqs) {
		SERVER.expect(requestTo(startsWith(NPS_URL + "getBassInfoSearchV2")))
			.andRespond(withSuccess(searchBody(month, joinStatus, seqs.length, seqs), MediaType.APPLICATION_JSON));
	}

	private String searchBody(YearMonth month, String joinStatus, int totalCount, String... seqs) {
		StringBuilder rows = new StringBuilder();
		for (String seq : seqs) {
			if (!rows.isEmpty()) {
				rows.append(',');
			}
			rows.append("""
				{"seq":%s,"dataCrtYm":"%s","wkplNm":"주식회사 사이42","bzowrRgstNo":"%s****","wkplRoadNmDtlAddr":"주소",
				 "ldongAddrMgplDgCd":"11","ldongAddrMgplSgguCd":"680","ldongAddrMgplSgguEmdCd":"101",
				 "wkplJnngStcd":"%s","wkplStylDvcd":"1"}
				""".formatted(seq, month.format(DATA_MONTH), brn.substring(0, 6), joinStatus));
		}
		return """
			{"response":{"header":{"resultCode":"00","resultMsg":"NORMAL SERVICE."},
			 "body":{"items":{"item":[%s]},"numOfRows":100,"pageNo":1,"totalCount":%d}}}
			""".formatted(rows, totalCount);
	}

	private void npsDetail(int subscribers) {
		SERVER.expect(requestTo(startsWith(NPS_URL + "getDetailInfoSearchV2"))).andRespond(withSuccess("""
			{"response":{"header":{"resultCode":"00"},"body":{"items":{"item":{"jnngpCnt":%d,"scsnDt":"00010101"}}}}}
			""".formatted(subscribers), MediaType.APPLICATION_JSON));
	}
}

package a509.sai42.company.profile.collect;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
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
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import a509.sai42.collection.SyncJobService;
import a509.sai42.collection.SyncJobService.EnqueueCommand;
import a509.sai42.collection.SyncJobWorker;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.api.CompanyProfileSnapshot;
import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.api.ProfileItem;
import a509.sai42.company.profile.DbCompanyProfileQueryService;
import a509.sai42.company.profile.ProfileFinalizer;
import a509.sai42.company.profile.supplement.CollectedItemExclusionService;
import a509.sai42.company.profile.supplement.CollectedItemExclusionService.ExcludeCommand;
import a509.sai42.company.profile.supplement.CollectedItemExclusionService.TargetType;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;
import a509.sai42.integration.kipris.KiprisPatentClient;
import a509.sai42.integration.support.ExternalLookupConfig.LookupRestClientFactory;
import a509.sai42.support.IntegrationTest;

/**
 * KIPRIS 등록 특허 수집. KIPRIS 키가 있어야 수집기가 켜지므로 이 클래스만 키를 넣는다.
 * 응답 XML은 2026-11-04 실호출 응답(법인 출원인 조회·등록 특허 조회)을 줄여 쓴 것이다.
 */
@IntegrationTest
@TestPropertySource(properties = "sai42.external-api.kipris-api-key=test-kipris-key")
class KiprisPatentCollectorTest {

	private static final String APPLICANT_URL =
		"http://plus.kipris.or.kr/openapi/rest/CorpBsApplicantService/corpBsApplicantInfoV3";
	private static final String PATENT_URL =
		"http://plus.kipris.or.kr/kipo-api/kipi/patUtiModInfoSearchSevice/getAdvancedSearch";
	private static final String NAME = "주식회사 사이42";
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
	SyncJobService jobs;

	@Autowired
	SyncJobWorker worker;

	@Autowired
	CompanyRepository companies;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate transactionTemplate;

	@Autowired
	ProfileFinalizer finalizer;

	@Autowired
	DbCompanyProfileQueryService profiles;

	@Autowired
	CollectedItemExclusionService exclusions;

	@Autowired
	UserRepository users;

	@Autowired
	MembershipCommandService membershipCommands;

	private UUID companyId;
	private String brn;
	private String applicantNumber;

	@BeforeEach
	void setUp() {
		SERVER.reset();
		// 요청·시작 시각은 앱 시계라 DB now()보다 조금 앞설 수 있다
		jdbc.update("UPDATE external_api_sync_jobs SET job_status = 'CANCELLED', "
			+ "completed_at = GREATEST(now(), requested_at, started_at), "
			+ "lease_owner = NULL, lease_token = NULL, lease_expires_at = NULL "
			+ "WHERE job_type = 'COMPANY' AND job_status IN ('QUEUED', 'PROCESSING')");
		brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		// 확인된 특허고객번호는 전역 UNIQUE라 테스트마다 다르게 쓴다
		applicantNumber = "1" + ThreadLocalRandom.current().nextLong(10_000_000_000L, 99_999_999_999L);
		transactionTemplate.executeWithoutResult(status ->
			companies.insertIfAbsent(IdGenerator.newId(), brn, NAME));
		companyId = companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
	}

	@Test
	void 사업자번호로_찾은_특허고객번호를_저장하고_등록_특허를_공공_출처_확인으로_반영한다() {
		String first = number();
		String joint = number();
		// 사업자번호가 다른 출원인 행은 쓰지 않는다
		SERVER.expect(requestTo(allOf(startsWith(APPLICANT_URL),
				containsString("BusinessRegistrationNumber=" + hyphenated(brn)))))
			.andRespond(withSuccess(applicants(applicant("999999999999", "다른 회사", "111-11-11111"),
				applicant(applicantNumber, NAME, hyphenated(brn))), MediaType.TEXT_XML));
		SERVER.expect(requestTo(allOf(startsWith(PATENT_URL), containsString("applicant=" + applicantNumber),
				containsString("lastvalue=R"))))
			.andRespond(withSuccess(patents(patent(first, NAME, "문서 검색 장치", "20250101"),
				patent(joint, "광운대학교 산학협력단|" + NAME, "공동 출원 특허", "20230101")), MediaType.TEXT_XML));
		UUID jobId = enqueue();

		worker.runOnce();

		SERVER.verify();
		assertThat(jdbc.queryForObject("SELECT job_status FROM external_api_sync_jobs WHERE id = ?", String.class,
			jobId)).isEqualTo("SUCCEEDED");
		assertThat(jdbc.queryForList("""
			SELECT identifier_value FROM company_external_identifiers
			WHERE company_id = ? AND identifier_type = 'KIPRIS_APPLICANT_CODE' AND verification_status = 'VERIFIED'
			""", String.class, companyId)).containsExactly(applicantNumber);
		assertThat(relations()).containsExactlyInAnyOrder(first + ":VERIFIED", joint + ":VERIFIED");
		// 공동 출원은 출원인 둘을 순서대로 저장하고, 관계는 이 기업과 이름이 같은 출원인을 가리킨다
		assertThat(jdbc.queryForObject("""
			SELECT pp.party_order FROM company_patent_relations r JOIN patent_parties pp ON pp.id = r.patent_party_id
			JOIN patents p ON p.id = r.patent_id WHERE r.company_id = ? AND p.application_number = ?
			""", Integer.class, companyId, joint)).isEqualTo(1);

		finalizer.finalizeProfile(companyId, "TEST");
		CompanyProfileSnapshot profile = profiles.findLatestProfile(companyId, DataBasis.PUBLIC_ONLY).orElseThrow();
		ProfileItem patents = profile.item(ProfileFields.PATENTS).orElseThrow();
		assertThat(patents.sourceType()).isEqualTo("KIPRIS_PATENT");
		assertThat(patents.verificationStatus()).isEqualTo("PUBLIC_SOURCE_CONFIRMED");
		assertThat(patents.evidenceIds()).isNotEmpty();
		assertThat(patents.value().toString()).contains(first, joint, "문서 검색 장치", "applicationDate=2025-01-01",
			"registrationNo=" + registrationNo(first), "registrationDate=2026-01-01",
			"applicants=[광운대학교 산학협력단, " + NAME + "]");
		assertThat(profile.item(ProfileFields.PATENT_CANDIDATES)).isEmpty();
		assertThat(jdbc.queryForList("""
			SELECT record_locator FROM source_observations WHERE company_id = ? AND field_code = 'patent'
			""", String.class, companyId)).containsExactlyInAnyOrder("/response/body/items/item/0",
			"/response/body/items/item/1");
		// 특허마다 근거 입력(052)이 남는다
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM resolved_profile_value_sources s
			JOIN resolved_profile_values v ON v.id = s.resolved_profile_value_id
			WHERE v.company_id = ? AND v.field_code = 'patents' AND v.data_basis = 'PUBLIC_ONLY'
			""", Long.class, companyId)).isEqualTo(2);
	}

	@Test
	void 저장된_특허고객번호를_다시_쓰고_지운_특허와_최근_수집에_없는_특허는_빼고_반영한다() {
		String rejected = number();
		String kept = number();
		String dropped = number();
		insertApplicantNumber();
		// 두 번 수집하므로 응답을 미리 순서대로 등록한다. 두 번째 수집에는 소멸한 특허가 없다
		patentResponse(patents(patent(rejected, NAME, "지울 특허", "20250101"),
			patent(kept, NAME, "남길 특허", "20240101"), patent(dropped, NAME, "소멸할 특허", "20230101")));
		patentResponse(patents(patent(rejected, NAME, "지울 특허", "20250101"),
			patent(kept, NAME, "남길 특허", "20240101")));
		enqueue();
		worker.runOnce();
		jdbc.update("""
			UPDATE company_patent_relations SET verification_status = 'REJECTED'
			WHERE company_id = ? AND patent_id = (SELECT id FROM patents WHERE application_number = ?)
			""", companyId, rejected);

		enqueue();
		worker.runOnce();

		// 출원인 조회 없이 저장된 번호로 특허 조회만 두 번 불렀다
		SERVER.verify();
		assertThat(relations()).containsExactlyInAnyOrder(rejected + ":REJECTED", kept + ":VERIFIED",
			dropped + ":VERIFIED");
		finalizer.finalizeProfile(companyId, "TEST");
		assertThat(profiles.findLatestProfile(companyId, DataBasis.PUBLIC_ONLY).orElseThrow()
			.item(ProfileFields.PATENTS).orElseThrow().value().toString())
			.contains(kept).doesNotContain(rejected, dropped);
	}

	@Test
	void 회원이_지운_특허는_다시_수집해도_프로필에_나오지_않는다() {
		String removed = number();
		String kept = number();
		insertApplicantNumber();
		String body = patents(patent(removed, NAME, "지울 특허", "20250101"), patent(kept, NAME, "남길 특허", "20240101"));
		patentResponse(body);
		patentResponse(body);
		enqueue();
		worker.runOnce();
		UUID adminId = users.save(User.signUp("user-" + UUID.randomUUID() + "@sai42.co.kr", "관리자", "{bcrypt}not-used",
			Instant.now())).getId();
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.confirmFirstAdmin(adminId, companyId, Instant.now()));
		finalizer.finalizeProfile(companyId, "TEST");

		exclusions.exclude(adminId, companyId, new ExcludeCommand(TargetType.PATENT, removed, null, null));
		enqueue();
		worker.runOnce();
		finalizer.finalizeProfile(companyId, "TEST");

		SERVER.verify();
		for (DataBasis basis : List.of(DataBasis.PUBLIC_ONLY, DataBasis.COMPANY_SHARED)) {
			assertThat(profiles.findLatestProfile(companyId, basis).orElseThrow().item(ProfileFields.PATENTS)
				.orElseThrow().value().toString()).contains(kept).doesNotContain(removed);
		}
		// 원천 관계는 그대로 둔다(제외 기록으로만 뺀다)
		assertThat(relations()).containsExactlyInAnyOrder(removed + ":VERIFIED", kept + ":VERIFIED");
	}

	@Test
	void 특허고객번호가_없으면_특허를_조회하지_않고_0건으로_완료한다() {
		SERVER.expect(requestTo(startsWith(APPLICANT_URL))).andRespond(withSuccess(applicants(), MediaType.TEXT_XML));
		UUID jobId = enqueue();

		worker.runOnce();

		SERVER.verify();
		assertThat(jdbc.queryForObject("SELECT job_status FROM external_api_sync_jobs WHERE id = ?", String.class,
			jobId)).isEqualTo("SUCCEEDED");
		assertThat(relations()).isEmpty();
	}

	@Test
	void 원천_오류_코드는_재시도_대기다() {
		insertApplicantNumber();
		patentResponse("""
			<?xml version="1.0" encoding="UTF-8"?><response><header><successYN>N</successYN>
			<resultCode>30</resultCode><resultMsg>SERVICE_KEY_IS_NOT_REGISTERED_ERROR</resultMsg></header></response>
			""");
		UUID jobId = enqueue();

		worker.runOnce();

		assertThat(jdbc.queryForMap("SELECT job_status, error_code FROM external_api_sync_jobs WHERE id = ?", jobId))
			.containsEntry("job_status", "QUEUED").containsEntry("error_code", "LOOKUP_FAILED");
		assertThat(jdbc.queryForObject("SELECT api_result_code FROM api_call WHERE external_api_sync_job_id = ?",
			String.class, jobId)).isEqualTo("30");
	}

	@Test
	void 쪽_상한을_넘으면_받은_특허는_남기되_작업은_완료로_두지_않는다() {
		insertApplicantNumber();
		int pages = KiprisPatentCollector.MAX_PAGES;
		for (int page = 0; page < pages; page++) {
			patentResponse(patents(pages * KiprisPatentClient.ROWS + 1,
				patent(number(), NAME, "특허 " + page, "20250101")));
		}
		UUID jobId = enqueue();

		worker.runOnce();

		SERVER.verify();
		assertThat(jdbc.queryForMap("SELECT job_status, error_code FROM external_api_sync_jobs WHERE id = ?", jobId))
			.containsEntry("job_status", "FAILED").containsEntry("error_code", SourceRecords.PAGE_LIMIT_EXCEEDED);
		assertThat(relations()).hasSize(pages);
	}

	private void insertApplicantNumber() {
		jdbc.update("""
			INSERT INTO company_external_identifiers (id, company_id, source_system, identifier_type, identifier_value,
			    verification_status, source_refs_json)
			VALUES (?, ?, 'KIPRIS', 'KIPRIS_APPLICANT_CODE', ?, 'VERIFIED', '[]'::jsonb)
			""", IdGenerator.newId(), companyId, applicantNumber);
	}

	private List<String> relations() {
		return jdbc.queryForList("""
			SELECT p.application_number || ':' || r.verification_status FROM company_patent_relations r
			JOIN patents p ON p.id = r.patent_id WHERE r.company_id = ?
			""", String.class, companyId);
	}

	// 테스트마다 다른 출원번호(071은 전역 UNIQUE)
	private static String number() {
		return "10" + ThreadLocalRandom.current().nextLong(10_000_000_000L, 99_999_999_999L);
	}

	private static String registrationNo(String applicationNo) {
		return "10" + applicationNo.substring(2, 9) + "0000";
	}

	private static String hyphenated(String brn) {
		return brn.substring(0, 3) + "-" + brn.substring(3, 5) + "-" + brn.substring(5);
	}

	// 정상이면 resultCode가 빈 값이다
	private static String applicants(String... rows) {
		return """
			<?xml version="1.0" encoding="UTF-8"?><response><header><resultCode></resultCode><resultMsg></resultMsg>
			</header><body><items>%s</items></body></response>
			""".formatted(String.join("", rows));
	}

	private static String applicant(String number, String name, String brn) {
		return """
			<corpBsApplicantInfo><ApplicantNumber>%s</ApplicantNumber><ApplicantName>%s</ApplicantName>
			<BusinessRegistrationNumber>%s</BusinessRegistrationNumber></corpBsApplicantInfo>
			""".formatted(number, name, brn);
	}

	private static String patents(String... items) {
		return patents(items.length, items);
	}

	private static String patents(int total, String... items) {
		return """
			<?xml version="1.0" encoding="UTF-8"?><response><header><successYN>Y</successYN><resultCode>00</resultCode>
			<resultMsg>NORMAL SERVICE.</resultMsg></header><body><items>%s</items></body>
			<count><numOfRows>500</numOfRows><pageNo>1</pageNo><totalCount>%d</totalCount></count></response>
			""".formatted(String.join("", items), total);
	}

	private static String patent(String number, String applicant, String title, String date) {
		return """
			<item><applicantName>%s</applicantName><applicationDate>%s</applicationDate>
			<applicationNumber>%s</applicationNumber><inventionTitle>%s</inventionTitle><astrtCont>요약</astrtCont>
			<openDate></openDate><openNumber></openNumber><registerDate>20260101</registerDate>
			<registerNumber>%s</registerNumber><registerStatus>등록</registerStatus></item>
			""".formatted(applicant, date, number, title, registrationNo(number));
	}

	private void patentResponse(String body) {
		SERVER.expect(requestTo(startsWith(PATENT_URL))).andRespond(withSuccess(body, MediaType.TEXT_XML));
	}

	private UUID enqueue() {
		return jobs.enqueue(new EnqueueCommand(companyId, "KIPRIS", "PATENT", Map.of("bizno", brn), Map.of(),
			"test:" + UUID.randomUUID())).jobId();
	}
}

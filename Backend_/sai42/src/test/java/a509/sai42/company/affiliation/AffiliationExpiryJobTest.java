package a509.sai42.company.affiliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.affiliation.CompanyAffiliationRequest.AutoVerification;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 제출 기한이 지난 소속 확인 요청 만료(기본 서류 제출 대기 30일, 재제출 요청 14일). 기준 시각은 DB 시계로 옮긴다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class AffiliationExpiryJobTest {

	@Autowired
	AffiliationExpiryJob job;

	@Autowired
	AffiliationVerificationService verifications;

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	@Autowired
	CompanyRepository companies;

	@Autowired
	MembershipCommandService membershipCommands;

	@Autowired
	CompanyAffiliationRequestRepository affiliationRequests;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate transactionTemplate;

	private UUID companyId;
	private UUID candidateId;
	private UUID verificationId;

	@BeforeEach
	void setUp() {
		companyId = createCompany();
		candidateId = createUser("candidate");
		verificationId = registerCandidate(candidateId, companyId);
	}

	@Test
	void 서류를_30일_안에_내지_않은_요청은_만료되고_재신청할_수_있다() throws Exception {
		createdDaysAgo(31);

		job.expireDue();

		Map<String, Object> row = request();
		assertThat(row).containsEntry("status", "EXPIRED")
			.containsEntry("close_reason", "SUBMISSION_DEADLINE_PASSED")
			.containsEntry("disposal_status", "NOT_REQUIRED");
		assertThat(row.get("closed_at")).isNotNull();
		assertThat(connectionStatus()).isEqualTo("AFFILIATION_REQUIRED");
		mockMvc.perform(post(AffiliationVerificationController.REAPPLY_PATH, companyId)
			.header(DevAuthenticationFilter.HEADER, candidateId.toString())).andExpect(status().isCreated());
	}

	@Test
	void 기한_전_요청은_그대로_둔다() {
		createdDaysAgo(29);

		job.expireDue();

		assertThat(request()).containsEntry("status", "DOCUMENTS_REQUIRED");
	}

	@Test
	void 재제출_요청_뒤_14일이_지나면_만료되고_보관하던_서류를_파기한다() throws Exception {
		submitDocuments();
		requestResubmission(15);
		assertThat(connectionStatus()).isEqualTo("AFFILIATION_IN_PROGRESS");

		job.expireDue();

		assertThat(request()).containsEntry("status", "EXPIRED").containsEntry("disposal_status", "SUCCEEDED");
		assertThat(connectionStatus()).isEqualTo("AFFILIATION_REQUIRED");
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM company_affiliation_requests r, jsonb_array_elements(r.submitted_documents_json) item
			WHERE r.id = ? AND item ->> 'storage_ref' IS NOT NULL
			""", Integer.class, verificationId)).isZero();
	}

	@Test
	void 재제출_요청_뒤_14일_전이면_그대로_둔다() throws Exception {
		submitDocuments();
		requestResubmission(13);

		job.expireDue();

		assertThat(request()).containsEntry("status", "RESUBMISSION_REQUIRED");
	}

	@Test
	void 운영자_검토_대기는_오래돼도_만료하지_않는다() throws Exception {
		submitDocuments();
		createdDaysAgo(60);

		job.expireDue();

		assertThat(request()).containsEntry("status", "OPERATOR_REVIEW_PENDING");
	}

	@Test
	void 대상으로_고른_뒤_서류를_냈으면_만료하지_않는다() throws Exception {
		createdDaysAgo(31);
		// 만료 작업이 고른 직후 신청자가 서류를 냈다(잠근 뒤 다시 확인)
		submitDocuments();

		assertThat(verifications.expireIfDue(verificationId)).isFalse();

		assertThat(request()).containsEntry("status", "OPERATOR_REVIEW_PENDING");
	}

	@Test
	void 상태_조회에_제출_기한을_준다() throws Exception {
		createdDaysAgo(10);
		Instant createdAt = jdbc.queryForObject("SELECT created_at FROM company_affiliation_requests WHERE id = ?",
			Timestamp.class, verificationId).toInstant();

		mockMvc.perform(get(AffiliationVerificationController.PATH, verificationId)
				.header(DevAuthenticationFilter.HEADER, candidateId.toString()))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.documentsDueAt").value(createdAt.plus(Duration.ofDays(30)).toString()));
	}

	private void createdDaysAgo(int days) {
		jdbc.update("UPDATE company_affiliation_requests SET created_at = now() - make_interval(days => ?) WHERE id = ?",
			days, verificationId);
	}

	// 운영자가 days일 전에 재제출을 요청했다
	private void requestResubmission(int days) {
		jdbc.update("""
			UPDATE company_affiliation_requests
			SET status = 'RESUBMISSION_REQUIRED', reviewed_at = now() - make_interval(days => ?)
			WHERE id = ?
			""", days, verificationId);
	}

	private void submitDocuments() throws Exception {
		mockMvc.perform(multipart(AffiliationVerificationController.PATH + "/documents", verificationId)
				.file(new MockMultipartFile("businessLicense", "a.pdf", "application/pdf",
					("%PDF-1.7 " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8)))
				.file(new MockMultipartFile("employmentEvidence", "b.pdf", "application/pdf",
					("%PDF-1.7 " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8)))
				.header(DevAuthenticationFilter.HEADER, candidateId.toString())
				.header("Idempotency-Key", "key-" + UUID.randomUUID()))
			.andExpect(status().isAccepted());
	}

	private Map<String, Object> request() {
		return jdbc.queryForMap("""
			SELECT status, close_reason, closed_at, disposal_status FROM company_affiliation_requests WHERE id = ?
			""", verificationId);
	}

	private String connectionStatus() {
		return jdbc.queryForObject(
			"SELECT connection_status FROM company_members WHERE user_id = ? AND ended_at IS NULL", String.class,
			candidateId);
	}

	private UUID registerCandidate(UUID userId, UUID company) {
		return transactionTemplate.execute(status -> {
			membershipCommands.registerAdminCandidate(userId, company);
			return affiliationRequests.save(CompanyAffiliationRequest.documentsRequired(company, userId,
				new AutoVerification("01", "other.co.kr", AffiliationEnums.HomepageSource.FSC, false,
					"DOMAIN_MISMATCH", "{\"policyVersion\":\"test\"}", "test"))).getId();
		});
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
}

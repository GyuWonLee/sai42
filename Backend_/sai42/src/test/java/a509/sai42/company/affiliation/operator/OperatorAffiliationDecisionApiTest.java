package a509.sai42.company.affiliation.operator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.affiliation.AffiliationEnums;
import a509.sai42.company.affiliation.CompanyAffiliationRequest;
import a509.sai42.company.affiliation.CompanyAffiliationRequest.AutoVerification;
import a509.sai42.company.affiliation.CompanyAffiliationRequestRepository;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 운영자 소속 확인 처리(API 6.17, OPS-002): 승인·반려·재제출 요청. 신청자 쪽 결과는 실제 신청자 API로 확인한다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class OperatorAffiliationDecisionApiTest {

	private static final String PATH = OperatorAffiliationController.PATH + "/{id}";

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

	private UUID operatorId;
	private UUID companyId;
	private UUID candidateId;
	private UUID verificationId;

	@BeforeEach
	void setUp() throws Exception {
		operatorId = createOperator();
		companyId = createCompany();
		candidateId = createUser("candidate");
		verificationId = registerCandidate(candidateId, companyId);
		submitDocuments();
	}

	@Test
	void 승인하면_최초_관리자가_되고_감사_로그를_남긴다() throws Exception {
		decide(operatorId, "{\"decision\":\"APPROVE\",\"version\":" + version() + "}")
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.status").value("APPROVED"))
			.andExpect(jsonPath("$.data.assignment").value("ME"));

		assertThat(member()).containsEntry("company_role", "ADMIN").containsEntry("connection_status", "CONNECTED");
		assertThat(audit()).containsExactly(Map.of("action_type", OperatorAffiliationDecisionService.APPROVED,
			"before_status", "OPERATOR_REVIEW_PENDING", "after_status", "APPROVED"));
		assertThat(disposalStatus()).isEqualTo("SUCCEEDED");
	}

	@Test
	void 반려하면_연결은_반려되고_서류는_파기되며_다시_신청할_수_있다() throws Exception {
		decide(operatorId, "{\"decision\":\"REJECT\",\"reason\":\" 사업자등록증의 상호가 다릅니다. \",\"version\":"
			+ version() + "}")
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.status").value("REJECTED"))
			.andExpect(jsonPath("$.data.reason").value("사업자등록증의 상호가 다릅니다."))
			.andExpect(jsonPath("$.data.closeReason").value("OPERATOR_REJECTED"));

		assertThat(member()).containsEntry("company_role", "ADMIN_CANDIDATE")
			.containsEntry("connection_status", "REJECTED");
		assertThat(disposalStatus()).isEqualTo("SUCCEEDED");
		assertThat(jdbc.queryForObject("""
			SELECT reason FROM operator_audit_logs WHERE target_id = ? AND action_type = ?
			""", String.class, verificationId, OperatorAffiliationDecisionService.REJECTED))
			.isEqualTo("사업자등록증의 상호가 다릅니다.");
		// 신청자는 새 요청으로 다시 신청한다
		as(candidateId, post("/api/v1/companies/{companyId}/affiliation-verifications", companyId))
			.andExpect(status().isCreated());
	}

	@Test
	void 재제출을_요청하면_신청자에게_사유와_서류와_14일_기한이_보이고_다시_낼_수_있다() throws Exception {
		decide(operatorId, """
			{"decision":"REQUEST_RESUBMISSION","reason":"재직 증빙의 발급일을 확인할 수 없습니다.",
			 "requiredDocumentTypes":["EMPLOYMENT_EVIDENCE"],"version":%d}
			""".formatted(version()))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.status").value("RESUBMISSION_REQUIRED"))
			.andExpect(jsonPath("$.data.requiredDocumentTypes[0]").value("EMPLOYMENT_EVIDENCE"));

		Instant reviewedAt = jdbc.queryForObject("SELECT reviewed_at FROM company_affiliation_requests WHERE id = ?",
			Timestamp.class, verificationId).toInstant();
		as(candidateId, get("/api/v1/affiliation-verifications/{id}", verificationId))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.status").value("RESUBMISSION_REQUIRED"))
			.andExpect(jsonPath("$.data.reason").value("재직 증빙의 발급일을 확인할 수 없습니다."))
			.andExpect(jsonPath("$.data.requiredDocumentTypes[0]").value("EMPLOYMENT_EVIDENCE"))
			.andExpect(jsonPath("$.data.documentsDueAt").value(reviewedAt.plus(Duration.ofDays(14)).toString()));
		assertThat(member()).containsEntry("connection_status", "AFFILIATION_REQUIRED");
		// 이전 회차 서류는 비교용으로 둔다
		assertThat(disposalStatus()).isEqualTo("NOT_REQUIRED");

		submitDocuments();
		as(candidateId, get("/api/v1/affiliation-verifications/{id}", verificationId))
			.andExpect(jsonPath("$.data.status").value("OPERATOR_REVIEW_PENDING"))
			.andExpect(jsonPath("$.data.documents.length()").value(4))
			.andExpect(jsonPath("$.data.documents[3].submissionNo").value(2));
	}

	@Test
	void 사유나_필요_서류가_없으면_422다() throws Exception {
		decide(operatorId, "{\"decision\":\"REJECT\",\"reason\":\"  \",\"version\":" + version() + "}")
			.andExpect(status().isUnprocessableEntity())
			.andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
		decide(operatorId, "{\"decision\":\"REQUEST_RESUBMISSION\",\"reason\":\"보완\",\"version\":" + version() + "}")
			.andExpect(status().isUnprocessableEntity());
		decide(operatorId, "{\"decision\":\"REQUEST_RESUBMISSION\",\"reason\":\"보완\",\"requiredDocumentTypes\":[],"
			+ "\"version\":" + version() + "}")
			.andExpect(status().isUnprocessableEntity());
		assertThat(statusOf()).isEqualTo("OPERATOR_REVIEW_PENDING");
	}

	@Test
	void version이_다르거나_끝났거나_다른_운영자가_맡았으면_처리하지_않는다() throws Exception {
		long seen = version();
		decide(operatorId, "{\"decision\":\"APPROVE\",\"version\":" + (seen + 1) + "}")
			.andExpect(status().isPreconditionFailed())
			.andExpect(jsonPath("$.error.code").value("VERSION_CONFLICT"));

		UUID otherOperator = createOperator();
		// 이 운영자가 상세를 열어 맡는다
		as(operatorId, get(OperatorAffiliationController.PATH + "/{id}", verificationId)).andExpect(status().isOk());
		decide(otherOperator, "{\"decision\":\"REJECT\",\"reason\":\"반려\",\"version\":" + version() + "}")
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.code").value("STATE_CONFLICT"));

		decide(operatorId, "{\"decision\":\"REJECT\",\"reason\":\"반려\",\"version\":" + version() + "}")
			.andExpect(status().isOk());
		decide(operatorId, "{\"decision\":\"APPROVE\",\"version\":" + version() + "}")
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.code").value("AFFILIATION_VERIFICATION_CLOSED"));
	}

	@Test
	void 운영자가_아니거나_없는_요청이면_처리하지_않는다() throws Exception {
		decide(candidateId, "{\"decision\":\"APPROVE\",\"version\":" + version() + "}")
			.andExpect(status().isForbidden());
		as(operatorId, patch(PATH, IdGenerator.newId()).contentType(MediaType.APPLICATION_JSON)
				.content("{\"decision\":\"APPROVE\",\"version\":0}"))
			.andExpect(status().isNotFound());
		as(operatorId, patch(PATH, verificationId).contentType(MediaType.APPLICATION_JSON)
				.content("{\"decision\":\"REQUEST_RESUBMISSION\",\"reason\":\"보완\",\"requiredDocumentTypes\":[\"ID_CARD\"],"
					+ "\"version\":" + version() + "}"))
			.andExpect(status().isBadRequest());
		assertThat(statusOf()).isEqualTo("OPERATOR_REVIEW_PENDING");
	}

	private ResultActions decide(UUID userId, String body) throws Exception {
		return as(userId, patch(PATH, verificationId).contentType(MediaType.APPLICATION_JSON).content(body));
	}

	private long version() {
		return jdbc.queryForObject("SELECT version FROM company_affiliation_requests WHERE id = ?", Long.class,
			verificationId);
	}

	private String statusOf() {
		return jdbc.queryForObject("SELECT status FROM company_affiliation_requests WHERE id = ?", String.class,
			verificationId);
	}

	private String disposalStatus() {
		return jdbc.queryForObject("SELECT disposal_status FROM company_affiliation_requests WHERE id = ?",
			String.class, verificationId);
	}

	private Map<String, Object> member() {
		return jdbc.queryForMap("""
			SELECT company_role, connection_status FROM company_members WHERE user_id = ? AND ended_at IS NULL
			""", candidateId);
	}

	private List<Map<String, Object>> audit() {
		return jdbc.queryForList("""
			SELECT action_type, before_state_json ->> 'status' AS before_status,
			       after_state_json ->> 'status' AS after_status
			FROM operator_audit_logs WHERE target_type = 'AFFILIATION_REQUEST' AND target_id = ?
			""", verificationId);
	}

	private void submitDocuments() throws Exception {
		mockMvc.perform(multipart("/api/v1/affiliation-verifications/{id}/documents", verificationId)
				.file(new MockMultipartFile("businessLicense", "a.pdf", "application/pdf",
					("%PDF-1.7 " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8)))
				.file(new MockMultipartFile("employmentEvidence", "b.pdf", "application/pdf",
					("%PDF-1.7 " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8)))
				.header(DevAuthenticationFilter.HEADER, candidateId.toString())
				.header("Idempotency-Key", "key-" + UUID.randomUUID()))
			.andExpect(status().isAccepted());
	}

	private ResultActions as(UUID userId, MockHttpServletRequestBuilder request) throws Exception {
		return mockMvc.perform(request.header(DevAuthenticationFilter.HEADER, userId.toString()));
	}

	private UUID registerCandidate(UUID userId, UUID company) {
		return transactionTemplate.execute(status -> {
			membershipCommands.registerAdminCandidate(userId, company);
			return affiliationRequests.save(CompanyAffiliationRequest.documentsRequired(company, userId,
				new AutoVerification("01", "other.co.kr", AffiliationEnums.HomepageSource.FSC, false,
					"DOMAIN_MISMATCH", "{\"policyVersion\":\"test\"}", "test"))).getId();
		});
	}

	private UUID createOperator() {
		UUID id = createUser("operator");
		jdbc.update("UPDATE users SET service_role = 'OPERATOR' WHERE id = ?", id);
		return id;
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

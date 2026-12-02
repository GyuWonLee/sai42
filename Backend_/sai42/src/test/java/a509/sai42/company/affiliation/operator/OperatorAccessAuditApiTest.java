package a509.sai42.company.affiliation.operator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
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
 * 운영자 민감 정보 접근 거부 기록: 운영자가 아닌 사용자(403), 다른 운영자가 맡은 요청(409). 요청은 되돌려져도 기록은 남는다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class OperatorAccessAuditApiTest {

	private static final String PATH = "/api/v1/operator/affiliation-verifications";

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

	private UUID candidateId;
	private UUID verificationId;

	@BeforeEach
	void setUp() throws Exception {
		UUID companyId = createCompany();
		candidateId = createUser("candidate");
		verificationId = transactionTemplate.execute(status -> {
			membershipCommands.registerAdminCandidate(candidateId, companyId);
			return affiliationRequests.save(CompanyAffiliationRequest.documentsRequired(companyId, candidateId,
				new AutoVerification("01", "other.co.kr", AffiliationEnums.HomepageSource.FSC, false,
					"DOMAIN_MISMATCH", "{\"policyVersion\":\"test\"}", "test"))).getId();
		});
		mockMvc.perform(multipart("/api/v1/affiliation-verifications/{id}/documents", verificationId)
				.file(new MockMultipartFile("businessLicense", "a.pdf", "application/pdf",
					("%PDF-1.7 " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8)))
				.file(new MockMultipartFile("employmentEvidence", "b.pdf", "application/pdf",
					("%PDF-1.7 " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8)))
				.header(DevAuthenticationFilter.HEADER, candidateId.toString())
				.header("Idempotency-Key", "key-" + UUID.randomUUID()))
			.andExpect(status().isAccepted());
	}

	@Test
	void 운영자가_아니면_민감_정보_경로마다_403이고_접근_거부가_남는다() throws Exception {
		UUID documentId = jdbc.queryForObject(
			"SELECT (submitted_documents_json -> 0 ->> 'document_id')::uuid FROM company_affiliation_requests WHERE id = ?",
			UUID.class, verificationId);

		as(candidateId, get(PATH + "/{id}", verificationId)).andExpect(status().isForbidden());
		as(candidateId, get(PATH + "/{id}/documents/{documentId}/content", verificationId, documentId))
			.andExpect(status().isForbidden());
		as(candidateId, patch(PATH + "/{id}", verificationId).contentType(MediaType.APPLICATION_JSON)
			.content("{\"decision\":\"APPROVE\",\"version\":0}")).andExpect(status().isForbidden());
		as(candidateId, patch("/api/v1/operator/admin-claims/{id}", verificationId)
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"decision\":\"REJECT\",\"reason\":\"사유\",\"version\":0}")).andExpect(status().isForbidden());
		as(candidateId, patch("/api/v1/operator/admin-claims/{id}", verificationId)
			.contentType(MediaType.APPLICATION_JSON).content("""
				{"decision":"ACCEPT","reason":"사유","previousAdminAction":"KEEP_AS_MEMBER","version":0}
				""")).andExpect(status().isForbidden());
		as(candidateId, post(PATH + "/{id}/disposal-retries", verificationId)).andExpect(status().isForbidden());
		as(candidateId, get("/api/v1/operator/audit-logs")).andExpect(status().isForbidden());
		// 목록·요약은 민감 서류 내용이 없어 기록하지 않는다
		as(candidateId, get(PATH)).andExpect(status().isForbidden());

		assertThat(denials(candidateId, verificationId)).hasSize(6).containsOnly("NOT_OPERATOR");
		assertThat(denials(candidateId, candidateId)).containsExactly("NOT_OPERATOR");
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM operator_audit_logs WHERE operator_user_id = ? AND action_type = 'OPERATOR_ACCESS_DENIED'
			""", Long.class, candidateId)).isEqualTo(7L);
	}

	@Test
	void 다른_운영자가_맡은_요청의_상세와_처리는_409이고_접근_거부가_남는다() throws Exception {
		UUID owner = createOperator();
		UUID other = createOperator();
		as(owner, get(PATH + "/{id}", verificationId)).andExpect(status().isOk());
		long version = jdbc.queryForObject("SELECT version FROM company_affiliation_requests WHERE id = ?", Long.class,
			verificationId);

		as(other, get(PATH + "/{id}", verificationId)).andExpect(status().isConflict());
		as(other, patch(PATH + "/{id}", verificationId).contentType(MediaType.APPLICATION_JSON)
			.content("{\"decision\":\"APPROVE\",\"version\":" + version + "}")).andExpect(status().isConflict());

		assertThat(denials(other, verificationId)).containsExactly("ASSIGNED_TO_OTHER", "ASSIGNED_TO_OTHER");
		assertThat(jdbc.queryForObject("""
			SELECT company_id IS NOT NULL FROM operator_audit_logs
			WHERE operator_user_id = ? AND action_type = 'OPERATOR_ACCESS_DENIED' LIMIT 1
			""", Boolean.class, other)).isTrue();
		// 처리는 되돌려져 맡은 운영자·상태가 그대로다
		assertThat(jdbc.queryForObject("SELECT status FROM company_affiliation_requests WHERE id = ?", String.class,
			verificationId)).isEqualTo("OPERATOR_REVIEW_PENDING");
		assertThat(denials(owner, verificationId)).isEmpty();
	}

	private List<String> denials(UUID userId, UUID targetId) {
		return jdbc.queryForList("""
			SELECT reason FROM operator_audit_logs
			WHERE operator_user_id = ? AND target_id = ? AND action_type = 'OPERATOR_ACCESS_DENIED'
			ORDER BY occurred_at, id
			""", String.class, userId, targetId);
	}

	private ResultActions as(UUID userId, MockHttpServletRequestBuilder request) throws Exception {
		return mockMvc.perform(request.header(DevAuthenticationFilter.HEADER, userId.toString()));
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

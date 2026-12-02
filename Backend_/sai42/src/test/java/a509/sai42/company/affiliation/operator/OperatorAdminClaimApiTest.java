package a509.sai42.company.affiliation.operator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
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

import com.jayway.jsonpath.JsonPath;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 운영자 관리자 이의제기 조회·반려·재제출(API 6.18, OPS-003). 목록·상세는 소속 확인과 같은 경로, 처리는 /operator/admin-claims.
 * 신청자 연결은 바꾸지 않는다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class OperatorAdminClaimApiTest {

	private static final String LIST = OperatorAffiliationController.PATH;
	private static final String DETAIL = OperatorAffiliationController.PATH + "/{id}";
	private static final String DECIDE = "/api/v1/operator/admin-claims/{id}";

	@Autowired
	MockMvc mockMvc;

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

	private UUID operatorId;
	private UUID companyId;
	private UUID adminId;
	private UUID claimantId;
	private UUID claimId;

	@BeforeEach
	void setUp() throws Exception {
		operatorId = createUser("operator");
		jdbc.update("UPDATE users SET service_role = 'OPERATOR' WHERE id = ?", operatorId);
		companyId = createCompany();
		adminId = createUser("admin");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.confirmFirstAdmin(adminId, companyId, Instant.now()));
		claimantId = createUser("claimant");
		jdbc.update("""
			INSERT INTO company_members (id, user_id, company_id, company_role, connection_status, domain_verified,
			                             joined_at)
			VALUES (?, ?, ?, 'MEMBER', 'CONNECTED', false, now())
			""", IdGenerator.newId(), claimantId, companyId);
		String created = as(claimantId, post("/api/v1/companies/{id}/admin-claims", companyId)
				.contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"실제 대표입니다.\"}"))
			.andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
		claimId = UUID.fromString(JsonPath.read(created, "$.data.verificationId"));
		submitDocuments();
	}

	@Test
	void 목록은_종류로_거르고_상세는_신청_사유와_관리자와_신청자_연결을_보여_준다() throws Exception {
		String claims = as(operatorId, get(LIST).param("requestType", "ADMIN_CLAIM").param("size", "100"))
			.andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
		assertThat(JsonPath.<List<String>>read(claims, "$.data.items[*].verificationId")).contains(claimId.toString());
		assertThat(JsonPath.<List<String>>read(claims, "$.data.items[*].requestType")).containsOnly("ADMIN_CLAIM");
		String affiliations = as(operatorId, get(LIST).param("requestType", "AFFILIATION").param("size", "100"))
			.andReturn().getResponse().getContentAsString();
		assertThat(JsonPath.<List<String>>read(affiliations, "$.data.items[*].verificationId"))
			.doesNotContain(claimId.toString());

		as(operatorId, get(DETAIL, claimId)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.requestType").value("ADMIN_CLAIM"))
			.andExpect(jsonPath("$.data.adminClaim.claimReason").value("실제 대표입니다."))
			.andExpect(jsonPath("$.data.adminClaim.previousAdmin.name").value("홍길동"))
			.andExpect(jsonPath("$.data.adminClaim.previousAdmin.email").value(
				org.hamcrest.Matchers.startsWith("a***@")))
			.andExpect(jsonPath("$.data.adminClaim.sameAdmin").value(true))
			.andExpect(jsonPath("$.data.adminClaim.claimantConnection").value("MEMBER"))
			.andExpect(jsonPath("$.data.assignment").value("ME"));

		// 다툼 대상 관리자가 탈퇴하면 이름을 가리고, 관리자가 없으면 지금 관리자는 비어 있다
		jdbc.update("UPDATE users SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?", adminId);
		jdbc.update("UPDATE company_members SET ended_at = GREATEST(now(), created_at), end_reason = 'TEST' WHERE user_id = ?", adminId);
		as(operatorId, get(DETAIL, claimId))
			.andExpect(jsonPath("$.data.adminClaim.previousAdmin.name").value("탈퇴한 회원"))
			.andExpect(jsonPath("$.data.adminClaim.previousAdmin.email").doesNotExist())
			.andExpect(jsonPath("$.data.adminClaim.currentAdmin").doesNotExist())
			.andExpect(jsonPath("$.data.adminClaim.sameAdmin").value(false));
	}

	@Test
	void 반려하면_서류를_파기하고_신청자_연결은_그대로이며_다시_신청할_수_있다() throws Exception {
		decide("{\"decision\":\"REJECT\",\"reason\":\"재직 증빙이 확인되지 않습니다.\",\"version\":" + version() + "}")
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.status").value("REJECTED"))
			.andExpect(jsonPath("$.data.closeReason").value("OPERATOR_REJECTED"));

		assertThat(request()).containsEntry("disposal_status", "SUCCEEDED");
		assertThat(claimant()).containsEntry("company_role", "MEMBER").containsEntry("connection_status", "CONNECTED");
		assertThat(audit()).containsExactly(Map.of("action_type", "ADMIN_CLAIM_REJECTED",
			"before_status", "OPERATOR_REVIEW_PENDING", "after_status", "REJECTED"));
		as(claimantId, post("/api/v1/companies/{id}/admin-claims", companyId).contentType(MediaType.APPLICATION_JSON)
			.content("{\"reason\":\"다시\"}")).andExpect(status().isCreated());
	}

	@Test
	void 재제출을_요청하면_사유와_필요_서류가_보이고_신청자가_다시_낸다() throws Exception {
		decide("""
			{"decision":"REQUEST_RESUBMISSION","reason":"재직 증빙이 흐립니다.",
			 "requiredDocumentTypes":["EMPLOYMENT_EVIDENCE"],"version":%d}
			""".formatted(version()))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.status").value("RESUBMISSION_REQUIRED"))
			.andExpect(jsonPath("$.data.requiredDocumentTypes[0]").value("EMPLOYMENT_EVIDENCE"))
			.andExpect(jsonPath("$.data.adminClaim.claimReason").value("실제 대표입니다."));

		as(claimantId, get("/api/v1/affiliation-verifications/{id}", claimId))
			.andExpect(jsonPath("$.data.reason").value("재직 증빙이 흐립니다."))
			.andExpect(jsonPath("$.data.requiredDocumentTypes[0]").value("EMPLOYMENT_EVIDENCE"))
			.andExpect(jsonPath("$.data.claimReason").value("실제 대표입니다."))
			.andExpect(jsonPath("$.data.documentsDueAt").isNotEmpty());
		assertThat(claimant()).containsEntry("connection_status", "CONNECTED");
		submitDocuments();
		assertThat(request()).containsEntry("status", "OPERATOR_REVIEW_PENDING");
		assertThat(audit()).extracting(row -> row.get("action_type"))
			.containsExactly("ADMIN_CLAIM_RESUBMISSION_REQUESTED");
	}

	@Test
	void 잘못된_요청과_상태는_처리하지_않는다() throws Exception {
		// 사유·필요 서류 없음, 인정인데 옛 관리자 처리 방법이 없음
		decide("{\"decision\":\"REJECT\",\"version\":" + version() + "}").andExpect(status().isUnprocessableContent());
		decide("{\"decision\":\"ACCEPT\",\"reason\":\"사유\",\"version\":" + version() + "}")
			.andExpect(status().isUnprocessableContent());
		decide("{\"decision\":\"REQUEST_RESUBMISSION\",\"reason\":\"사유\",\"version\":" + version() + "}")
			.andExpect(status().isUnprocessableContent());
		// 운영자 아님, 없는 요청, version
		as(claimantId, patch(DECIDE, claimId).contentType(MediaType.APPLICATION_JSON)
			.content("{\"decision\":\"REJECT\",\"reason\":\"r\",\"version\":0}")).andExpect(status().isForbidden());
		as(operatorId, patch(DECIDE, UUID.randomUUID()).contentType(MediaType.APPLICATION_JSON)
			.content("{\"decision\":\"REJECT\",\"reason\":\"r\",\"version\":0}")).andExpect(status().isNotFound());
		decide("{\"decision\":\"REJECT\",\"reason\":\"r\",\"version\":" + (version() + 5) + "}")
			.andExpect(status().isPreconditionFailed());
		// 다른 운영자가 맡음
		UUID other = createUser("operator2");
		jdbc.update("UPDATE users SET service_role = 'OPERATOR' WHERE id = ?", other);
		as(operatorId, get(DETAIL, claimId)).andExpect(status().isOk());
		as(other, patch(DECIDE, claimId).contentType(MediaType.APPLICATION_JSON)
			.content("{\"decision\":\"REJECT\",\"reason\":\"r\",\"version\":" + version() + "}"))
			.andExpect(status().isConflict());
		// 서류를 아직 내지 않은(검토 대기가 아닌) 이의제기
		UUID waiting = createUser("waiting");
		String body = as(waiting, post("/api/v1/companies/{id}/admin-claims", companyId)
				.contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"사유\"}"))
			.andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
		UUID waitingClaim = UUID.fromString(JsonPath.read(body, "$.data.verificationId"));
		as(operatorId, patch(DECIDE, waitingClaim).contentType(MediaType.APPLICATION_JSON)
			.content("{\"decision\":\"REJECT\",\"reason\":\"r\",\"version\":" + JsonPath.<Integer>read(body,
				"$.data.version") + "}"))
			.andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("STATE_CONFLICT"));
		// 소속 확인 처리 경로로는 이의제기를 다룰 수 없다
		as(operatorId, patch(DETAIL, claimId).contentType(MediaType.APPLICATION_JSON)
			.content("{\"decision\":\"REJECT\",\"reason\":\"r\",\"version\":" + version() + "}"))
			.andExpect(status().isConflict());
		// 끝난 요청
		decide("{\"decision\":\"REJECT\",\"reason\":\"r\",\"version\":" + version() + "}").andExpect(status().isOk());
		decide("{\"decision\":\"REJECT\",\"reason\":\"r\",\"version\":" + version() + "}")
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.code").value("AFFILIATION_VERIFICATION_CLOSED"));
	}

	private ResultActions decide(String body) throws Exception {
		return as(operatorId, patch(DECIDE, claimId).contentType(MediaType.APPLICATION_JSON).content(body));
	}

	private long version() {
		return jdbc.queryForObject("SELECT version FROM company_affiliation_requests WHERE id = ?", Long.class,
			claimId);
	}

	private Map<String, Object> request() {
		return jdbc.queryForMap("SELECT status, disposal_status FROM company_affiliation_requests WHERE id = ?",
			claimId);
	}

	private Map<String, Object> claimant() {
		return jdbc.queryForMap("""
			SELECT company_role, connection_status FROM company_members WHERE user_id = ? AND ended_at IS NULL
			""", claimantId);
	}

	private List<Map<String, Object>> audit() {
		return jdbc.queryForList("""
			SELECT action_type, before_state_json ->> 'status' AS before_status,
			       after_state_json ->> 'status' AS after_status
			FROM operator_audit_logs
			WHERE target_type = 'AFFILIATION_REQUEST' AND target_id = ? AND action_type LIKE 'ADMIN_CLAIM_%'
			""", claimId);
	}

	private void submitDocuments() throws Exception {
		mockMvc.perform(multipart("/api/v1/affiliation-verifications/{id}/documents", claimId)
				.file(new MockMultipartFile("businessLicense", "a.pdf", "application/pdf",
					("%PDF-1.7 " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8)))
				.file(new MockMultipartFile("employmentEvidence", "b.pdf", "application/pdf",
					("%PDF-1.7 " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8)))
				.header(DevAuthenticationFilter.HEADER, claimantId.toString())
				.header("Idempotency-Key", "key-" + UUID.randomUUID()))
			.andExpect(status().isAccepted());
	}

	private ResultActions as(UUID userId, MockHttpServletRequestBuilder request) throws Exception {
		return mockMvc.perform(request.header(DevAuthenticationFilter.HEADER, userId.toString()));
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

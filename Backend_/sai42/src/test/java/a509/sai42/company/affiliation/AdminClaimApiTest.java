package a509.sai42.company.affiliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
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
 * 관리자 이의제기 신청(API 6.18)과 6.6 재사용(서류 제출·조회·철회·만료). 신청자 연결은 바꾸지 않는다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class AdminClaimApiTest {

	private static final String CLAIM_PATH = "/api/v1/companies/{companyId}/admin-claims";

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	@Autowired
	CompanyRepository companies;

	@Autowired
	MembershipCommandService membershipCommands;

	@Autowired
	AffiliationExpiryJob expiryJob;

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

	@Test
	void 연결_회원은_사유와_함께_신청하고_서류_제출_대기_이의제기가_생긴다() throws Exception {
		UUID member = connect("MEMBER", "CONNECTED");

		String body = claim(member, "실제 대표가 아닌 사람이 관리자로 등록돼 있습니다.").andExpect(status().isCreated())
			.andExpect(jsonPath("$.data.requestType").value("ADMIN_CLAIM"))
			.andExpect(jsonPath("$.data.status").value("DOCUMENTS_REQUIRED"))
			.andExpect(jsonPath("$.data.method").value("MANUAL"))
			.andExpect(jsonPath("$.data.claimReason").value("실제 대표가 아닌 사람이 관리자로 등록돼 있습니다."))
			.andExpect(jsonPath("$.data.documentsDueAt").isNotEmpty())
			.andReturn().getResponse().getContentAsString();

		UUID claimId = UUID.fromString(JsonPath.read(body, "$.data.verificationId"));
		assertThat(jdbc.queryForObject(
			"SELECT previous_admin_user_id FROM company_affiliation_requests WHERE id = ?", UUID.class, claimId))
			.isEqualTo(adminId);
		assertThat(membership(member)).containsEntry("company_role", "MEMBER")
			.containsEntry("connection_status", "CONNECTED");
		as(member, get(AffiliationVerificationController.PATH, claimId)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.claimReason").isNotEmpty());
	}

	@Test
	void 가입_승인_대기_반려_연결_없는_사용자도_신청할_수_있다() throws Exception {
		claim(connect("NONE", "JOIN_APPROVAL_PENDING"), "재직 중인 직원입니다.").andExpect(status().isCreated());
		claim(connect("NONE", "REJECTED"), "가입이 잘못 반려됐습니다.").andExpect(status().isCreated());
		claim(createUser("unlinked"), "대표이사입니다.").andExpect(status().isCreated());
	}

	@Test
	void 신청할_수_없는_경우는_막는다() throws Exception {
		UUID member = connect("MEMBER", "CONNECTED");
		// 관리자 본인
		claim(adminId, "사유").andExpect(status().isConflict());
		// 다른 기업에 연결된 사용자
		UUID otherCompanyMember = createUser("other");
		UUID otherCompany = createCompany();
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.confirmFirstAdmin(otherCompanyMember, otherCompany, Instant.now()));
		claim(otherCompanyMember, "사유").andExpect(status().isConflict());
		// 진행 중 이의제기가 있음
		claim(member, "사유").andExpect(status().isCreated());
		claim(member, "다시").andExpect(status().isConflict());
		// 관리자가 없는 기업, 없는 기업
		claim(createUser("nobody"), "사유", createCompany()).andExpect(status().isConflict());
		claim(createUser("nobody"), "사유", UUID.randomUUID()).andExpect(status().isNotFound());
		// 사유 없음·너무 김
		claim(createUser("blank"), " ").andExpect(status().isUnprocessableContent());
		claim(createUser("long"), "가".repeat(501)).andExpect(status().isUnprocessableContent());
	}

	@Test
	void 서류를_내면_검토_대기가_되고_철회하면_닫히며_신청자_연결은_그대로다() throws Exception {
		UUID member = connect("MEMBER", "CONNECTED");
		UUID claimId = claimId(claim(member, "사유"));

		submitDocuments(member, claimId).andExpect(status().isAccepted())
			.andExpect(jsonPath("$.data.status").value("OPERATOR_REVIEW_PENDING"));
		assertThat(membership(member)).containsEntry("connection_status", "CONNECTED");

		as(member, delete(AffiliationVerificationController.PATH, claimId)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.status").value("WITHDRAWN"));
		assertThat(request(claimId)).containsEntry("disposal_status", "SUCCEEDED");
		assertThat(membership(member)).containsEntry("company_role", "MEMBER")
			.containsEntry("connection_status", "CONNECTED");
		// 닫혔으니 다시 신청할 수 있다
		claim(member, "다시 신청").andExpect(status().isCreated());
	}

	@Test
	void 서류를_30일_안에_내지_않으면_만료되고_신청자_연결은_그대로다() throws Exception {
		UUID pending = connect("NONE", "JOIN_APPROVAL_PENDING");
		UUID claimId = claimId(claim(pending, "사유"));
		jdbc.update("UPDATE company_affiliation_requests SET created_at = now() - interval '31 days' WHERE id = ?",
			claimId);

		expiryJob.expireDue();

		assertThat(request(claimId)).containsEntry("status", "EXPIRED");
		assertThat(membership(pending)).containsEntry("connection_status", "JOIN_APPROVAL_PENDING");
	}

	@Test
	void 관리자를_위임하면_옛_관리자를_상대로_한_이의제기는_닫히고_새_관리자를_상대로_다시_낼_수_있다() throws Exception {
		UUID claimant = connect("MEMBER", "CONNECTED");
		UUID claimId = claimId(claim(claimant, "사유"));
		submitDocuments(claimant, claimId).andExpect(status().isAccepted());
		// 다른 기업의 이의제기는 그대로
		UUID otherCompany = createCompany();
		UUID otherAdmin = createUser("other-admin");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.confirmFirstAdmin(otherAdmin, otherCompany, Instant.now()));
		UUID otherClaim = claimId(claim(createUser("other"), "사유", otherCompany));
		UUID target = connect("MEMBER", "CONNECTED");
		Map<String, Object> targetRow = jdbc.queryForMap(
			"SELECT id, version FROM company_members WHERE user_id = ? AND ended_at IS NULL", target);

		as(adminId, post("/api/v1/companies/{companyId}/admin-transfers", companyId)
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"targetMemberId\":\"" + targetRow.get("id") + "\",\"version\":" + targetRow.get("version")
				+ "}"))
			.andExpect(status().isCreated());

		assertThat(request(claimId)).containsEntry("status", "SUPERSEDED")
			.containsEntry("close_reason", "ADMIN_CHANGED")
			.containsEntry("disposal_status", "SUCCEEDED");
		as(claimant, get(AffiliationVerificationController.PATH, claimId))
			.andExpect(jsonPath("$.data.closeReason").value("ADMIN_CHANGED"));
		assertThat(request(otherClaim)).containsEntry("status", "DOCUMENTS_REQUIRED");
		UUID again = claimId(claim(claimant, "새 관리자도 실제 대표가 아닙니다."));
		assertThat(jdbc.queryForObject(
			"SELECT previous_admin_user_id FROM company_affiliation_requests WHERE id = ?", UUID.class, again))
			.isEqualTo(target);
	}

	@Test
	void 관리자를_위임하는_사이_운영자_자동_배정이_커밋돼도_위임과_이의제기_종료가_커밋된다() throws Exception {
		UUID claimant = connect("MEMBER", "CONNECTED");
		UUID claimId = claimId(claim(claimant, "사유"));
		submitDocuments(claimant, claimId).andExpect(status().isAccepted());
		UUID operator = createUser("operator");
		jdbc.update("UPDATE users SET service_role = 'OPERATOR' WHERE id = ?", operator);
		UUID target = connect("MEMBER", "CONNECTED");
		Map<String, Object> targetRow = jdbc.queryForMap(
			"SELECT id, version FROM company_members WHERE user_id = ? AND ended_at IS NULL", target);

		// 운영자 상세 조회의 자동 배정(기업 잠금 없이 version을 올림)을 커밋하지 않고 잡아 둔다
		CountDownLatch assigned = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		CompletableFuture<Void> operatorView = CompletableFuture.runAsync(() ->
			transactionTemplate.executeWithoutResult(status -> {
				jdbc.update("""
					UPDATE company_affiliation_requests SET assigned_operator_id = ?, version = version + 1
					WHERE id = ? AND assigned_operator_id IS NULL
					""", operator, claimId);
				assigned.countDown();
				await(release);
			}));
		assertThat(assigned.await(10, TimeUnit.SECONDS)).isTrue();

		CompletableFuture<Integer> transfer = CompletableFuture.supplyAsync(() -> {
			try {
				return as(adminId, post("/api/v1/companies/{companyId}/admin-transfers", companyId)
					.contentType(MediaType.APPLICATION_JSON)
					.content("{\"targetMemberId\":\"" + targetRow.get("id") + "\",\"version\":"
						+ targetRow.get("version") + "}"))
					.andReturn().getResponse().getStatus();
			} catch (Exception e) {
				throw new IllegalStateException(e);
			}
		});
		// 위임이 이의제기 행에 닿을 때까지 기다린 뒤 배정을 커밋한다
		Thread.sleep(500);
		release.countDown();
		operatorView.get(10, TimeUnit.SECONDS);

		assertThat(transfer.get(10, TimeUnit.SECONDS)).isEqualTo(201);
		assertThat(request(claimId)).containsEntry("status", "SUPERSEDED")
			.containsEntry("close_reason", "ADMIN_CHANGED");
		assertThat(membership(target)).containsEntry("company_role", "ADMIN");
	}

	private static void await(CountDownLatch latch) {
		try {
			if (!latch.await(10, TimeUnit.SECONDS)) {
				throw new IllegalStateException("timeout");
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(e);
		}
	}

	@Test
	void 혼자인_관리자가_탈퇴하면_그_관리자를_상대로_한_이의제기는_닫힌다() throws Exception {
		UUID claimant = createUser("unlinked");
		UUID claimId = claimId(claim(claimant, "사유"));

		transactionTemplate.executeWithoutResult(status -> {
			companies.findByIdForUpdate(companyId).orElseThrow();
			membershipCommands.leaveForWithdrawal(adminId, companyId, Instant.now());
		});

		assertThat(request(claimId)).containsEntry("status", "SUPERSEDED")
			.containsEntry("close_reason", "ADMIN_CHANGED")
			.containsEntry("disposal_status", "NOT_REQUIRED");
	}

	private ResultActions claim(UUID userId, String reason) throws Exception {
		return claim(userId, reason, companyId);
	}

	private ResultActions claim(UUID userId, String reason, UUID company) throws Exception {
		return as(userId, post(CLAIM_PATH, company).contentType(MediaType.APPLICATION_JSON)
			.content("{\"reason\":\"" + reason + "\"}"));
	}

	private static UUID claimId(ResultActions result) throws Exception {
		return UUID.fromString(JsonPath.read(result.andExpect(status().isCreated()).andReturn().getResponse()
			.getContentAsString(), "$.data.verificationId"));
	}

	private ResultActions submitDocuments(UUID userId, UUID claimId) throws Exception {
		return mockMvc.perform(multipart(AffiliationVerificationController.PATH + "/documents", claimId)
			.file(new MockMultipartFile("businessLicense", "a.pdf", "application/pdf",
				("%PDF-1.7 " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8)))
			.file(new MockMultipartFile("employmentEvidence", "b.pdf", "application/pdf",
				("%PDF-1.7 " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8)))
			.header(DevAuthenticationFilter.HEADER, userId.toString())
			.header("Idempotency-Key", "key-" + UUID.randomUUID()));
	}

	private ResultActions as(UUID userId,
		org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request) throws Exception {
		return mockMvc.perform(request.header(DevAuthenticationFilter.HEADER, userId.toString()));
	}

	// 이 기업에 연결 행을 만든다(회원·가입 대기·반려)
	private UUID connect(String role, String connectionStatus) {
		UUID userId = createUser(role.toLowerCase());
		jdbc.update("""
			INSERT INTO company_members (id, user_id, company_id, company_role, connection_status, domain_verified,
			                             joined_at)
			VALUES (?, ?, ?, ?, ?, false, CASE WHEN ? = 'CONNECTED' THEN now() END)
			""", IdGenerator.newId(), userId, companyId, role, connectionStatus, connectionStatus);
		return userId;
	}

	private Map<String, Object> membership(UUID userId) {
		return jdbc.queryForMap(
			"SELECT company_role, connection_status FROM company_members WHERE user_id = ? AND ended_at IS NULL",
			userId);
	}

	private Map<String, Object> request(UUID claimId) {
		return jdbc.queryForMap(
			"SELECT status, close_reason, disposal_status FROM company_affiliation_requests WHERE id = ?", claimId);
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

package a509.sai42.user;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.JwtTokenProvider;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.affiliation.CompanyAffiliationRequest;
import a509.sai42.company.affiliation.CompanyAffiliationRequestRepository;
import a509.sai42.company.membership.CompanyMember;
import a509.sai42.company.membership.CompanyMemberRepository;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.support.IntegrationTest;

/**
 * 내 정보 조회: 계정·기업 연결 상태를 RDB에서 읽고, 비활성 계정은 access 토큰이 남아 있어도 거절한다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class MeControllerTest {

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	@Autowired
	CompanyRepository companies;

	@Autowired
	CompanyMemberRepository members;

	@Autowired
	JwtTokenProvider jwtTokenProvider;

	@Autowired
	TransactionTemplate transactionTemplate;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	MembershipCommandService membershipCommands;

	@Autowired
	CompanyAffiliationRequestRepository verifications;

	private User user;
	private String accessToken;
	private UUID adminId;

	@BeforeEach
	void setUp() {
		String email = "me-" + UUID.randomUUID() + "@sai42.co.kr";
		user = users.save(User.signUp(email, "홍길동", "{bcrypt}not-used", Instant.now()));
		accessToken = jwtTokenProvider.issueAccessToken(user.getId(), "sid-1", "g1").value();
	}

	@Test
	void 기업_연결이_없으면_UNLINKED다() throws Exception {
		mockMvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + accessToken))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.userId").value(user.getId().toString()))
			.andExpect(jsonPath("$.data.email").value(user.getEmailNormalized()))
			.andExpect(jsonPath("$.data.name").value("홍길동"))
			.andExpect(jsonPath("$.data.companyId").doesNotExist())
			.andExpect(jsonPath("$.data.serviceRole").value("USER"))
			.andExpect(jsonPath("$.data.companyRole").value("NONE"))
			.andExpect(jsonPath("$.data.connectionStatus").value("UNLINKED"))
			.andExpect(jsonPath("$.data.displayStatus").value("기업 연결 필요"))
			.andExpect(jsonPath("$.data.domainVerified").value(false));
	}

	@Test
	void 활성_기업_연결의_역할과_상태를_보여준다() throws Exception {
		UUID companyId = createCompany();
		transactionTemplate.executeWithoutResult(status ->
			members.save(CompanyMember.firstAdmin(user.getId(), companyId, Instant.now())));

		mockMvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + accessToken))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.companyId").value(companyId.toString()))
			.andExpect(jsonPath("$.data.companyRole").value("ADMIN"))
			.andExpect(jsonPath("$.data.connectionStatus").value("CONNECTED"))
			.andExpect(jsonPath("$.data.displayStatus").value("연결 완료"))
			.andExpect(jsonPath("$.data.domainVerified").value(true));
	}

	@Test
	void 가입_승인_대기면_현재_가입_요청을_보여준다() throws Exception {
		UUID companyId = createCompanyWithAdmin();
		UUID requestId = requestToJoin(companyId);

		mockMvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + accessToken))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.connectionStatus").value("JOIN_APPROVAL_PENDING"))
			.andExpect(jsonPath("$.data.joinRequest.requestId").value(requestId.toString()))
			.andExpect(jsonPath("$.data.joinRequest.status").value("PENDING"))
			.andExpect(jsonPath("$.data.joinRequest.requestedAt").isString())
			.andExpect(jsonPath("$.data.joinRequest.rejectionReason").doesNotExist());
	}

	@Test
	void 반려되면_반려_사유를_보여주고_재요청하면_새_요청을_보여준다() throws Exception {
		UUID companyId = createCompanyWithAdmin();
		UUID rejectedId = requestToJoin(companyId);
		jdbc.update("""
			UPDATE company_join_requests SET request_status = 'REJECTED', reviewer_user_id = ?, reviewed_at = now(),
			       rejection_reason = '재직 확인 불가'
			WHERE id = ?
			""", adminId, rejectedId);
		jdbc.update("UPDATE company_members SET connection_status = 'REJECTED' WHERE user_id = ?", user.getId());

		mockMvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + accessToken))
			.andExpect(jsonPath("$.data.connectionStatus").value("REJECTED"))
			.andExpect(jsonPath("$.data.joinRequest.requestId").value(rejectedId.toString()))
			.andExpect(jsonPath("$.data.joinRequest.status").value("REJECTED"))
			.andExpect(jsonPath("$.data.joinRequest.reviewedAt").isString())
			.andExpect(jsonPath("$.data.joinRequest.rejectionReason").value("재직 확인 불가"));

		// 재요청(반려 연결 종료 → 새 대기 연결·요청)
		jdbc.update("UPDATE company_members SET ended_at = GREATEST(now(), created_at), end_reason = 'REJOIN_REQUESTED' WHERE user_id = ?",
			user.getId());
		UUID newId = requestToJoin(companyId);
		mockMvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + accessToken))
			.andExpect(jsonPath("$.data.joinRequest.requestId").value(newId.toString()))
			.andExpect(jsonPath("$.data.joinRequest.status").value("PENDING"));
	}

	@Test
	void 연결_완료나_연결_없음이면_가입_요청을_보여주지_않는다() throws Exception {
		mockMvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + accessToken))
			.andExpect(jsonPath("$.data.joinRequest").doesNotExist());

		UUID companyId = createCompanyWithAdmin();
		requestToJoin(companyId);
		jdbc.update("""
			UPDATE company_members SET company_role = 'MEMBER', connection_status = 'CONNECTED', joined_at = now()
			WHERE user_id = ?
			""", user.getId());
		mockMvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + accessToken))
			.andExpect(jsonPath("$.data.connectionStatus").value("CONNECTED"))
			.andExpect(jsonPath("$.data.joinRequest").doesNotExist());
	}

	@Test
	void 정지_탈퇴_계정은_토큰이_남아_있어도_401이다() throws Exception {
		jdbc.update("UPDATE users SET account_status = 'SUSPENDED' WHERE id = ?", user.getId());

		mockMvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + accessToken))
			.andExpect(status().isUnauthorized())
			.andExpect(jsonPath("$.error.code").value("AUTHENTICATION_REQUIRED"));
	}

	@Test
	void 토큰이_없으면_401이다() throws Exception {
		mockMvc.perform(get("/api/v1/users/me"))
			.andExpect(status().isUnauthorized())
			.andExpect(jsonPath("$.error.code").value("AUTHENTICATION_REQUIRED"));
	}

	@Test
	void 진행_중인_이의제기를_보여주고_닫히면_빼고_빈_목록으로_준다() throws Exception {
		mockMvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + accessToken))
			.andExpect(jsonPath("$.data.openVerifications").isEmpty());

		UUID companyId = createCompanyWithAdmin();
		UUID claimId = transactionTemplate.execute(status -> verifications.save(CompanyAffiliationRequest.adminClaim(
			companyId, user.getId(), adminId, "{}", "test")).getId());

		mockMvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + accessToken))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.openVerifications.length()").value(1))
			.andExpect(jsonPath("$.data.openVerifications[0].verificationId").value(claimId.toString()))
			.andExpect(jsonPath("$.data.openVerifications[0].requestType").value("ADMIN_CLAIM"))
			.andExpect(jsonPath("$.data.openVerifications[0].companyId").value(companyId.toString()))
			.andExpect(jsonPath("$.data.openVerifications[0].status").value("DOCUMENTS_REQUIRED"));

		transactionTemplate.executeWithoutResult(status ->
			verifications.findById(claimId).orElseThrow().supersede(Instant.now(), "TEST_CLOSED"));
		mockMvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + accessToken))
			.andExpect(jsonPath("$.data.openVerifications").isEmpty());
	}

	private UUID createCompanyWithAdmin() {
		UUID companyId = createCompany();
		adminId = users.save(User.signUp("admin-" + UUID.randomUUID() + "@sai42.co.kr", "관리자", "{bcrypt}not-used",
			Instant.now())).getId();
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.confirmFirstAdmin(adminId, companyId, Instant.now()));
		return companyId;
	}

	private UUID requestToJoin(UUID companyId) {
		return transactionTemplate.execute(status ->
			membershipCommands.requestToJoin(user.getId(), companyId, false, Instant.now()).joinRequest().getId());
	}

	private UUID createCompany() {
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		transactionTemplate.executeWithoutResult(status -> companies.insertIfAbsent(IdGenerator.newId(), brn, "테스트"));
		return companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
	}
}

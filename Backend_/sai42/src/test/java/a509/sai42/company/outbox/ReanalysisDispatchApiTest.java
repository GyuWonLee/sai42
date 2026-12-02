package a509.sai42.company.outbox;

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
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 재분석 요청 전달 상태 조회(6.20). outbox 행을 직접 넣고 조회한다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class ReanalysisDispatchApiTest {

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

	private UUID companyId;
	private UUID adminId;
	private UUID memberId;

	@BeforeEach
	void setUp() {
		companyId = createCompany();
		adminId = createUser();
		memberId = createUser();
		confirmAdmin(adminId, companyId);
		insertMember(memberId, companyId);
	}

	@Test
	void 요청자는_본인_요청의_대기_상태를_본다() throws Exception {
		UUID dispatch = insertQueued(companyId, memberId);

		as(memberId, companyId, dispatch)
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.dispatchRequestId").value(dispatch.toString()))
			.andExpect(jsonPath("$.data.deliveryStatus").value("QUEUED"))
			.andExpect(jsonPath("$.data.attemptCount").value(0))
			.andExpect(jsonPath("$.data.analysisJobId").doesNotExist())
			.andExpect(jsonPath("$.data.disposition").doesNotExist())
			.andExpect(jsonPath("$.data.deliveredAt").doesNotExist());
	}

	@Test
	void 관리자는_다른_회원과_시스템의_요청도_보고_접수되면_작업_ID가_있다() throws Exception {
		UUID memberDispatch = insertQueued(companyId, memberId);
		UUID systemDispatch = insertQueued(companyId, null);
		UUID jobId = UUID.randomUUID();
		jdbc.update("""
			UPDATE company_outbox_events SET delivery_status = 'DELIVERED', attempt_count = 1,
			    analysis_job_id = ?, disposition = 'MERGED', delivered_at = now()
			WHERE id = ?
			""", jobId, systemDispatch);

		as(adminId, companyId, memberDispatch).andExpect(status().isOk());
		as(adminId, companyId, systemDispatch)
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.deliveryStatus").value("DELIVERED"))
			.andExpect(jsonPath("$.data.analysisJobId").value(jobId.toString()))
			.andExpect(jsonPath("$.data.disposition").value("MERGED"))
			.andExpect(jsonPath("$.data.deliveredAt").isString());
	}

	@Test
	void 실패하면_시도_횟수와_마스킹된_마지막_오류를_준다() throws Exception {
		UUID dispatch = insertQueued(companyId, memberId);
		jdbc.update("""
			UPDATE company_outbox_events SET delivery_status = 'FAILED', attempt_count = max_attempts,
			    last_error = '재분석 접수 실패 status=503'
			WHERE id = ?
			""", dispatch);

		as(memberId, companyId, dispatch)
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.deliveryStatus").value("FAILED"))
			.andExpect(jsonPath("$.data.attemptCount").value(8))
			.andExpect(jsonPath("$.data.lastError").value("재분석 접수 실패 status=503"));
	}

	@Test
	void 일반_회원은_다른_사람과_시스템의_요청을_볼_수_없고_404다() throws Exception {
		UUID other = createUser();
		insertMember(other, companyId);
		UUID othersDispatch = insertQueued(companyId, other);
		UUID systemDispatch = insertQueued(companyId, null);

		as(memberId, companyId, othersDispatch).andExpect(status().isNotFound())
			.andExpect(jsonPath("$.error.code").value("RESOURCE_NOT_FOUND"));
		as(memberId, companyId, systemDispatch).andExpect(status().isNotFound());
		as(memberId, companyId, UUID.randomUUID()).andExpect(status().isNotFound());
	}

	@Test
	void 다른_기업은_403이고_경로의_기업과_다른_요청은_404다() throws Exception {
		UUID otherCompany = createCompany();
		UUID otherAdmin = createUser();
		confirmAdmin(otherAdmin, otherCompany);
		UUID dispatch = insertQueued(companyId, memberId);

		as(otherAdmin, companyId, dispatch).andExpect(status().isForbidden());
		// 자기 기업 경로로 남의 기업 요청 ID를 넣어도 찾지 못한다
		as(otherAdmin, otherCompany, dispatch).andExpect(status().isNotFound());
	}

	private ResultActions as(UUID userId, UUID company, UUID dispatchRequestId) throws Exception {
		return mockMvc.perform(get(ReanalysisDispatchController.PATH, company, dispatchRequestId)
			.header(DevAuthenticationFilter.HEADER, userId.toString()));
	}

	private UUID insertQueued(UUID company, UUID requestedBy) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_outbox_events (id, producer, event_type, aggregate_type, aggregate_id, company_id,
			    data_basis, requested_by_user_id, trigger_type, change_type, payload_json, occurred_at)
			VALUES (?, 'BE1', 'company.profile.changed.v1', 'COMPANY_PROFILE', ?, ?, 'COMPANY_SHARED', ?,
			        'COMPANY_PROFILE_CHANGED', 'MODIFIED', '{}'::jsonb, now())
			""", id, company, company, requestedBy);
		return id;
	}

	private void confirmAdmin(UUID userId, UUID company) {
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.confirmFirstAdmin(userId, company, Instant.now()));
	}

	private UUID createUser() {
		return users.save(User.signUp("user-" + UUID.randomUUID() + "@sai42.co.kr", "회원", "{bcrypt}not-used",
			Instant.now())).getId();
	}

	private UUID createCompany() {
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		transactionTemplate.executeWithoutResult(status -> companies.insertIfAbsent(IdGenerator.newId(), brn, "테스트"));
		return companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
	}

	private void insertMember(UUID userId, UUID company) {
		jdbc.update("""
			INSERT INTO company_members (id, user_id, company_id, company_role, connection_status, domain_verified,
			                             joined_at)
			VALUES (?, ?, ?, 'MEMBER', 'CONNECTED', false, now())
			""", IdGenerator.newId(), userId, company);
	}
}

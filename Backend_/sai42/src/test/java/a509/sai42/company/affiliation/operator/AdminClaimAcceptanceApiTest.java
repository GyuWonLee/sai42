package a509.sai42.company.affiliation.operator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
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
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import com.jayway.jsonpath.JsonPath;

import a509.sai42.common.analysis.AnalysisInvalidation;
import a509.sai42.common.analysis.AnalysisInvalidationGateway;
import a509.sai42.common.analysis.InvalidationResult;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.company.profile.SupplementRepository;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 관리자 이의제기 인정(API 6.18): 권한 이전, 분석 무효화, 옛 관리자 자료 재확인 보류, 재분석 요청, 감사·회원 이력.
 */
@IntegrationTest
@AutoConfigureMockMvc
class AdminClaimAcceptanceApiTest {

	private static final String DECIDE = "/api/v1/operator/admin-claims/{id}";
	private static final String ITEMS = "/api/v1/companies/{companyId}/profile-items";

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	@Autowired
	CompanyRepository companies;

	@Autowired
	MembershipCommandService membershipCommands;

	@Autowired
	SupplementRepository supplements;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate transactionTemplate;

	@MockitoBean
	AnalysisInvalidationGateway invalidations;

	private UUID operatorId;
	private UUID companyId;
	private UUID adminId;
	private UUID memberId;
	private UUID adminItem;
	private UUID memberItem;
	private UUID adminDocument;

	@BeforeEach
	void setUp() throws Exception {
		when(invalidations.invalidate(any())).thenAnswer(call ->
			new InvalidationResult(call.<AnalysisInvalidation>getArgument(0).invalidationId(), 1));
		operatorId = createUser("operator");
		jdbc.update("UPDATE users SET service_role = 'OPERATOR' WHERE id = ?", operatorId);
		companyId = createCompany();
		adminId = createUser("admin");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.confirmFirstAdmin(adminId, companyId, Instant.now()));
		memberId = connect("member");
		adminItem = createItem(adminId, 2025);
		memberItem = createItem(memberId, 2024);
		adminDocument = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_documents (id, company_id, uploaded_by_user_id, document_type, original_name,
			    uploaded_at, document_status)
			VALUES (?, ?, ?, 'OTHER', '옛 관리자.pdf', now(), 'UPLOADED')
			""", adminDocument, companyId, adminId);
	}

	@Test
	void 일반_회원으로_남기고_인정하면_관리자가_바뀌고_옛_관리자_자료는_재확인_보류다() throws Exception {
		UUID claimId = submittedClaim(memberId);
		UUID previousMember = memberRowId(adminId);

		accept(claimId, "KEEP_AS_MEMBER").andExpect(status().isOk())
			.andExpect(jsonPath("$.data.status").value("APPROVED"));

		assertThat(membership(adminId)).containsEntry("company_role", "MEMBER")
			.containsEntry("connection_status", "CONNECTED");
		assertThat(membership(memberId)).containsEntry("company_role", "ADMIN");
		// 옛 관리자 항목·문서만 보류, 다른 회원 항목은 그대로
		assertThat(holds()).containsExactlyInAnyOrder("DOCUMENT:" + adminDocument, "PROFILE_ITEM:" + adminItem);
		assertThat(supplements.findActive(companyId)).extracting(SupplementRepository.ActiveSupplement::itemId)
			.contains(memberItem).doesNotContain(adminItem);
		// 분석 무효화·재분석 요청은 옛 관리자 연결 기준
		ArgumentCaptor<AnalysisInvalidation> invalidation = ArgumentCaptor.forClass(AnalysisInvalidation.class);
		verify(invalidations).invalidate(invalidation.capture());
		assertThat(invalidation.getValue().reason()).isEqualTo("ADMIN_AUTHORITY_REVOKED");
		assertThat(invalidation.getValue().target().id()).isEqualTo(previousMember.toString());
		assertThat(jdbc.queryForMap("""
			SELECT aggregate_type, aggregate_id, change_type, requested_by_user_id FROM company_outbox_events
			WHERE company_id = ? AND trigger_type = 'ADMIN_AUTHORITY_REVOKED'
			""", companyId)).containsEntry("aggregate_type", "COMPANY_MEMBER")
			.containsEntry("aggregate_id", previousMember).containsEntry("change_type", "REMOVED")
			.containsEntry("requested_by_user_id", operatorId);
		assertThat(jdbc.queryForMap("""
			SELECT action_type, after_state_json ->> 'previousAdminAction' AS action,
			       (after_state_json ->> 'heldItems')::int AS held_items
			FROM operator_audit_logs WHERE target_id = ? AND action_type = 'ADMIN_CLAIM_ACCEPTED'
			""", claimId)).containsEntry("action", "KEEP_AS_MEMBER").containsEntry("held_items", 1);
		assertThat(jdbc.queryForMap("""
			SELECT member_id, related_member_id, actor_user_id FROM company_member_events
			WHERE company_id = ? AND event_type = 'ADMIN_CLAIM_TRANSFERRED'
			""", companyId)).containsEntry("member_id", memberRowId(memberId))
			.containsEntry("related_member_id", previousMember).containsEntry("actor_user_id", operatorId);
		assertThat(jdbc.queryForObject("SELECT disposal_status FROM company_affiliation_requests WHERE id = ?",
			String.class, claimId)).isEqualTo("SUCCEEDED");
	}

	@Test
	void 연결을_끊고_인정하면_가입_대기_신청자가_관리자가_되고_가입_요청과_다른_이의제기는_닫힌다() throws Exception {
		UUID pending = createUser("pending");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.requestToJoin(pending, companyId, false, Instant.now()));
		UUID claimId = submittedClaim(pending);
		UUID otherClaim = claim(memberId);

		accept(claimId, "DISCONNECT").andExpect(status().isOk());

		assertThat(jdbc.queryForMap("""
			SELECT company_role, ended_at IS NOT NULL AS ended, end_reason FROM company_members
			WHERE user_id = ? ORDER BY created_at DESC LIMIT 1
			""", adminId)).containsEntry("ended", true).containsEntry("end_reason", "ADMIN_CLAIM_ACCEPTED");
		assertThat(membership(pending)).containsEntry("company_role", "ADMIN")
			.containsEntry("connection_status", "CONNECTED");
		assertThat(jdbc.queryForObject("""
			SELECT request_status FROM company_join_requests WHERE requester_user_id = ? AND company_id = ?
			""", String.class, pending, companyId)).isEqualTo("CANCELLED");
		assertThat(jdbc.queryForObject("SELECT status FROM company_affiliation_requests WHERE id = ?", String.class,
			otherClaim)).isEqualTo("SUPERSEDED");
	}

	@Test
	void 연결이_없던_신청자는_관리자_연결이_새로_생긴다() throws Exception {
		UUID unlinked = createUser("unlinked");
		accept(submittedClaim(unlinked), "KEEP_AS_MEMBER").andExpect(status().isOk());

		assertThat(membership(unlinked)).containsEntry("company_role", "ADMIN")
			.containsEntry("connection_status", "CONNECTED");
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM company_members WHERE company_id = ? AND company_role = 'ADMIN' AND ended_at IS NULL
			""", Long.class, companyId)).isOne();
	}

	@Test
	void 무효화가_실패하면_503이고_아무것도_바꾸지_않는다() throws Exception {
		UUID claimId = submittedClaim(memberId);
		doThrow(new IllegalStateException("분석 무효화 장애")).when(invalidations).invalidate(any());

		accept(claimId, "KEEP_AS_MEMBER").andExpect(status().isServiceUnavailable());

		assertThat(membership(adminId)).containsEntry("company_role", "ADMIN");
		assertThat(membership(memberId)).containsEntry("company_role", "MEMBER");
		assertThat(holds()).isEmpty();
		assertThat(jdbc.queryForObject("SELECT status FROM company_affiliation_requests WHERE id = ?", String.class,
			claimId)).isEqualTo("OPERATOR_REVIEW_PENDING");
	}

	@Test
	void 그사이_관리자가_바뀌었거나_처리_방법이_없으면_인정하지_않는다() throws Exception {
		UUID claimId = submittedClaim(memberId);
		as(operatorId, patch(DECIDE, claimId).contentType(MediaType.APPLICATION_JSON)
			.content("{\"decision\":\"ACCEPT\",\"reason\":\"사유\",\"version\":" + version(claimId) + "}"))
			.andExpect(status().isUnprocessableContent());

		// 다툼 대상 관리자가 다른 회원에게 관리자를 넘겼다
		UUID another = connect("another");
		jdbc.update("UPDATE company_members SET company_role = 'MEMBER' WHERE user_id = ? AND ended_at IS NULL",
			adminId);
		jdbc.update("UPDATE company_members SET company_role = 'ADMIN' WHERE user_id = ? AND ended_at IS NULL",
			another);
		accept(claimId, "KEEP_AS_MEMBER").andExpect(status().isConflict());
		assertThat(holds()).isEmpty();
	}

	private ResultActions accept(UUID claimId, String previousAdminAction) throws Exception {
		return as(operatorId, patch(DECIDE, claimId).contentType(MediaType.APPLICATION_JSON).content("""
			{"decision":"ACCEPT","reason":"재직 증빙과 사업자등록증을 확인했습니다.",
			 "previousAdminAction":"%s","version":%d}
			""".formatted(previousAdminAction, version(claimId))));
	}

	private UUID submittedClaim(UUID claimant) throws Exception {
		UUID claimId = claim(claimant);
		mockMvc.perform(multipart("/api/v1/affiliation-verifications/{id}/documents", claimId)
				.file(new MockMultipartFile("businessLicense", "a.pdf", "application/pdf",
					("%PDF-1.7 " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8)))
				.file(new MockMultipartFile("employmentEvidence", "b.pdf", "application/pdf",
					("%PDF-1.7 " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8)))
				.header(DevAuthenticationFilter.HEADER, claimant.toString())
				.header("Idempotency-Key", "key-" + UUID.randomUUID()))
			.andExpect(status().isAccepted());
		return claimId;
	}

	private UUID claim(UUID claimant) throws Exception {
		String body = as(claimant, post("/api/v1/companies/{id}/admin-claims", companyId)
				.contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"실제 직원입니다.\"}"))
			.andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
		return UUID.fromString(JsonPath.read(body, "$.data.verificationId"));
	}

	private UUID createItem(UUID author, int fiscalYear) throws Exception {
		String body = as(author, post(ITEMS, companyId).contentType(MediaType.APPLICATION_JSON).content("""
			{"field": "annualRevenue", "scope": {"fiscalYear": %d, "consolidation": "OFS"},
			 "value": {"amount": 1500000000, "currency": "KRW"}}
			""".formatted(fiscalYear))).andExpect(status().isCreated()).andReturn().getResponse()
			.getContentAsString();
		return UUID.fromString(JsonPath.read(body, "$.data.itemId"));
	}

	private List<String> holds() {
		return jdbc.queryForList("""
			SELECT target_type || ':' || target_id FROM company_admin_change_reviews
			WHERE company_id = ? AND status = 'PENDING'
			""", String.class, companyId);
	}

	private long version(UUID claimId) {
		return jdbc.queryForObject("SELECT version FROM company_affiliation_requests WHERE id = ?", Long.class,
			claimId);
	}

	private Map<String, Object> membership(UUID userId) {
		return jdbc.queryForMap(
			"SELECT company_role, connection_status FROM company_members WHERE user_id = ? AND ended_at IS NULL",
			userId);
	}

	private UUID memberRowId(UUID userId) {
		return jdbc.queryForObject("SELECT id FROM company_members WHERE user_id = ? ORDER BY created_at DESC LIMIT 1",
			UUID.class, userId);
	}

	private UUID connect(String prefix) {
		UUID userId = createUser(prefix);
		jdbc.update("""
			INSERT INTO company_members (id, user_id, company_id, company_role, connection_status, domain_verified,
			                             joined_at)
			VALUES (?, ?, ?, 'MEMBER', 'CONNECTED', false, now())
			""", IdGenerator.newId(), userId, companyId);
		return userId;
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

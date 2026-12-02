package a509.sai42.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.affiliation.AffiliationEnums.Status;
import a509.sai42.company.affiliation.CompanyAffiliationRequest;
import a509.sai42.company.affiliation.CompanyAffiliationRequest.AutoVerification;
import a509.sai42.company.affiliation.CompanyAffiliationRequestRepository;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.notice.retention.NoticeUserDataCleanup;
import a509.sai42.support.IntegrationTest;

/**
 * 회원 탈퇴(API 6.19). 실제 계정·연결·요청으로 정리 결과를 확인한다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class UserWithdrawalApiTest {

	private static final String PATH = "/api/v1/users/me";
	private static final String PASSWORD = "Sai42-password!";

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	@Autowired
	CompanyRepository companies;

	@Autowired
	CompanyAffiliationRequestRepository affiliations;

	@Autowired
	MembershipCommandService membershipCommands;

	@Autowired
	PasswordEncoder passwordEncoder;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate transactionTemplate;

	@MockitoSpyBean
	NoticeUserDataCleanup noticeUserData;

	@Test
	void 일반_회원은_탈퇴하면_연결이_끝나고_AI_대화가_닫히며_같은_이메일로_다시_가입할_수_있다() throws Exception {
		UUID companyId = createCompany();
		UUID admin = createUser("admin");
		insertMember(admin, companyId, "ADMIN");
		UUID member = createUser("member");
		UUID memberRow = insertMember(member, companyId, "MEMBER");
		UUID conversation = insertConversation(member, companyId);
		UUID otherConversation = insertConversation(admin, companyId);
		String email = users.findById(member).orElseThrow().getEmailNormalized();

		withdraw(member, PASSWORD)
			.andExpect(status().isNoContent())
			.andExpect(header().string("Set-Cookie", containsString("Max-Age=0")));

		assertThat(jdbc.queryForMap("SELECT account_status, withdrawn_at IS NOT NULL AS withdrawn FROM users WHERE id = ?",
			member)).containsEntry("account_status", "WITHDRAWN").containsEntry("withdrawn", true);
		assertThat(jdbc.queryForObject("SELECT end_reason FROM company_members WHERE id = ?", String.class, memberRow))
			.isEqualTo("USER_WITHDRAWN");
		// 본인 대화는 본문을 비우고 닫는다(AI 파기). 같은 기업 다른 회원의 대화는 그대로
		assertThat(jdbc.queryForMap("""
			SELECT conversation_status, title, content_purged_at IS NOT NULL AS purged FROM ai_conversations WHERE id = ?
			""", conversation)).containsEntry("conversation_status", "CLOSED").containsEntry("title", null)
			.containsEntry("purged", true);
		assertThat(jdbc.queryForMap("""
			SELECT conversation_status, title, content_purged_at IS NOT NULL AS purged FROM ai_conversations WHERE id = ?
			""", otherConversation)).containsEntry("conversation_status", "ACTIVE").containsEntry("title", "대화")
			.containsEntry("purged", false);
		as(member, get(PATH)).andExpect(status().isUnauthorized());
		users.save(User.signUp(email, "새계정", "{bcrypt}not-used", Instant.now()));
	}

	@Test
	void 탈퇴하면_개인정보를_바로_파기하고_옛_이메일로는_로그인할_수_없다() throws Exception {
		UUID companyId = createCompany();
		insertMember(createUser("admin"), companyId, "ADMIN");
		UUID member = createUser("member");
		insertMember(member, companyId, "MEMBER");
		User before = users.findById(member).orElseThrow();
		String email = before.getEmailNormalized();
		String oldHash = before.getPasswordHash();
		jdbc.update("UPDATE users SET last_login_at = now() WHERE id = ?", member);

		withdraw(member, PASSWORD).andExpect(status().isNoContent());

		assertThat(jdbc.queryForMap("""
			SELECT email_normalized, email_domain, display_name, password_hash, last_login_at FROM users WHERE id = ?
			""", member)).containsEntry("email_normalized", "withdrawn-" + member + "@deleted.invalid")
			.containsEntry("email_domain", "deleted.invalid").containsEntry("display_name", "탈퇴한 회원")
			.containsEntry("last_login_at", null);
		String newHash = jdbc.queryForObject("SELECT password_hash FROM users WHERE id = ?", String.class, member);
		assertThat(newHash).isNotEqualTo(oldHash);
		assertThat(passwordEncoder.matches(PASSWORD, newHash)).isFalse();
		mockMvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}"))
			.andExpect(status().isUnauthorized());
		// 공고 숨김·열람 기록도 같은 트랜잭션에서 지운다
		verify(noticeUserData).deleteForWithdrawnUser(member);
	}

	@Test
	void 비밀번호가_틀리면_422이고_아무것도_바뀌지_않는다() throws Exception {
		UUID companyId = createCompany();
		UUID member = createUser("member");
		UUID memberRow = insertMember(member, companyId, "ADMIN");

		withdraw(member, "wrong-password")
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("PASSWORD_MISMATCH"));

		assertThat(users.findById(member).orElseThrow().isActive()).isTrue();
		assertThat(jdbc.queryForObject("SELECT ended_at IS NULL FROM company_members WHERE id = ?", Boolean.class,
			memberRow)).isTrue();
	}

	@Test
	void 다른_회원이_있는_관리자는_막고_혼자인_관리자는_탈퇴할_수_있다() throws Exception {
		UUID companyId = createCompany();
		UUID admin = createUser("admin");
		UUID adminRow = insertMember(admin, companyId, "ADMIN");
		UUID member = createUser("member");
		insertMember(member, companyId, "MEMBER");

		withdraw(admin, PASSWORD)
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.code").value("LAST_ADMIN_WITHDRAWAL_BLOCKED"));
		assertThat(users.findById(admin).orElseThrow().isActive()).isTrue();

		// 남은 회원이 탈퇴하면 관리자 혼자다(아직 연결 회원이 있어 정리 대기 없음)
		withdraw(member, PASSWORD).andExpect(status().isNoContent());
		assertThat(cleanups(companyId)).isEmpty();
		withdraw(admin, PASSWORD).andExpect(status().isNoContent());
		assertThat(jdbc.queryForObject("SELECT end_reason FROM company_members WHERE id = ?", String.class, adminRow))
			.isEqualTo("USER_WITHDRAWN");
		// 마지막 연결 회원이 떠나면 정리 대기 1건, 시각은 연결이 끝난 시각
		assertThat(cleanups(companyId)).containsExactly("PENDING");
		assertThat(jdbc.queryForObject("""
			SELECT c.last_left_at = m.ended_at FROM company_abandonment_cleanups c
			JOIN company_members m ON m.id = ? WHERE c.company_id = ?
			""", Boolean.class, adminRow, companyId)).isTrue();
	}

	@Test
	void 정리_대기_중에_최초_관리자가_생기면_취소하고_다시_모두_떠나면_새로_남긴다() throws Exception {
		UUID companyId = createCompany();
		UUID first = createUser("first");
		insertMember(first, companyId, "ADMIN");
		withdraw(first, PASSWORD).andExpect(status().isNoContent());
		assertThat(cleanups(companyId)).containsExactly("PENDING");

		UUID next = createUser("next");
		transactionTemplate.executeWithoutResult(status -> {
			companies.findByIdForUpdate(companyId).orElseThrow();
			membershipCommands.confirmFirstAdmin(next, companyId, Instant.now());
		});
		assertThat(cleanups(companyId)).containsExactly("CANCELLED");

		withdraw(next, PASSWORD).andExpect(status().isNoContent());
		assertThat(cleanups(companyId)).containsExactlyInAnyOrder("CANCELLED", "PENDING");
	}

	@Test
	void 연결_회원이_없던_기업의_후보가_떠나면_정리_대기를_남기지_않는다() throws Exception {
		UUID companyId = createCompany();
		UUID candidate = createUser("candidate");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.registerAdminCandidate(candidate, companyId));

		withdraw(candidate, PASSWORD).andExpect(status().isNoContent());

		assertThat(cleanups(companyId)).isEmpty();
	}

	@Test
	void 정리_대기는_기업마다_하나이고_완료와_취소에는_시각이_필요하다() {
		UUID companyId = createCompany();
		UUID pending = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_abandonment_cleanups (id, company_id, last_left_at, cleanup_status)
			VALUES (?, ?, now(), 'PENDING')
			""", pending, companyId);

		assertThatThrownBy(() -> jdbc.update("""
			INSERT INTO company_abandonment_cleanups (id, company_id, last_left_at, cleanup_status)
			VALUES (?, ?, now(), 'PENDING')
			""", IdGenerator.newId(), companyId)).hasMessageContaining("uqx_abandonment_cleanups_pending");
		assertThatThrownBy(() -> jdbc.update(
			"UPDATE company_abandonment_cleanups SET cleanup_status = 'DONE' WHERE id = ?", pending))
			.hasMessageContaining("ck_abandonment_cleanups_completed");
		assertThatThrownBy(() -> jdbc.update(
			"UPDATE company_abandonment_cleanups SET cleanup_status = 'CANCELLED' WHERE id = ?", pending))
			.hasMessageContaining("ck_abandonment_cleanups_cancelled");
	}

	@Test
	void 관리자_후보는_소속_확인_요청을_닫고_승인_대기자는_가입_요청을_취소한다() throws Exception {
		UUID candidateCompany = createCompany();
		UUID candidate = createUser("candidate");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.registerAdminCandidate(candidate, candidateCompany));
		UUID affiliation = affiliations.save(CompanyAffiliationRequest.documentsRequired(candidateCompany, candidate,
			new AutoVerification("01", null, null, null, "DOMAIN_MISMATCH", "{}", "v1"))).getId();

		UUID companyId = createCompany();
		insertMember(createUser("admin"), companyId, "ADMIN");
		UUID pending = createUser("pending");
		UUID joinRequest = transactionTemplate.execute(status ->
			membershipCommands.requestToJoin(pending, companyId, false, Instant.now()).joinRequest().getId());

		withdraw(candidate, PASSWORD).andExpect(status().isNoContent());
		withdraw(pending, PASSWORD).andExpect(status().isNoContent());

		assertThat(affiliations.findById(affiliation).orElseThrow().getStatus()).isEqualTo(Status.WITHDRAWN);
		assertThat(jdbc.queryForMap("SELECT request_status, close_reason FROM company_join_requests WHERE id = ?",
			joinRequest)).containsEntry("request_status", "CANCELLED").containsEntry("close_reason", "USER_WITHDRAWN");
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM company_members WHERE user_id IN (?, ?) AND ended_at IS NULL
			""", Integer.class, candidate, pending)).isZero();
	}

	@Test
	void 탈퇴하면_요청의_자유_입력과_알림_설정_발송_기록을_바로_지우고_다른_회원_것은_남긴다() throws Exception {
		UUID companyId = createCompany();
		insertMember(createUser("admin"), companyId, "ADMIN");
		UUID pending = createUser("pending");
		UUID other = createUser("other");
		// 탈퇴로 취소되는 지금 요청(JPA로 바뀌는 행)과 다른 기업에 냈다가 반려된 지난 요청
		UUID current = transactionTemplate.execute(status -> membershipCommands.requestToJoin(pending, companyId, false,
			"지난번에 이야기한 담당자입니다", Instant.now()).joinRequest().getId());
		UUID rejectedJoin = insertRejectedJoin(pending, createCompany());
		UUID rejectedAffiliation = insertRejectedAffiliation(pending, companyId);
		UUID otherAffiliation = insertRejectedAffiliation(other, companyId);
		for (UUID userId : List.of(pending, other)) {
			jdbc.update("INSERT INTO user_notification_preferences (user_id, morning_digest_enabled) VALUES (?, true)",
				userId);
			insertDelivery(userId);
		}

		withdraw(pending, PASSWORD).andExpect(status().isNoContent());

		assertThat(jdbc.queryForMap("SELECT request_status, request_note FROM company_join_requests WHERE id = ?",
			current)).containsEntry("request_status", "CANCELLED").containsEntry("request_note", null);
		assertThat(jdbc.queryForMap("SELECT request_note, rejection_reason FROM company_join_requests WHERE id = ?",
			rejectedJoin)).containsEntry("request_note", null).containsEntry("rejection_reason", null);
		// 반려 사유는 고정 문구로, 서류 목록(파기 작업이 읽음)·확인 근거(감사)는 그대로
		assertThat(jdbc.queryForMap("""
			SELECT rejection_reason, submitted_documents_json::text AS documents,
			       verification_basis_json::text AS basis
			FROM company_affiliation_requests WHERE id = ?
			""", rejectedAffiliation)).containsEntry("rejection_reason", "회원 탈퇴로 삭제됨")
			.containsEntry("documents", "[{\"storage_ref\": \"file-1\"}]")
			.containsEntry("basis", "{\"source\": \"MANUAL\"}");
		assertThat(jdbc.queryForObject("SELECT rejection_reason FROM company_affiliation_requests WHERE id = ?",
			String.class, otherAffiliation)).isEqualTo("서류가 다릅니다");
		assertThat(countByUser("user_notification_preferences", pending)).isZero();
		assertThat(countByUser("notification_deliveries", pending)).isZero();
		assertThat(countByUser("user_notification_preferences", other)).isEqualTo(1);
		assertThat(countByUser("notification_deliveries", other)).isEqualTo(1);
	}

	private UUID insertRejectedJoin(UUID requesterId, UUID companyId) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_join_requests (id, requester_user_id, company_id, reviewer_user_id, request_status,
			                                   requested_at, reviewed_at, rejection_reason, request_note, source)
			VALUES (?, ?, ?, ?, 'REJECTED', now(), now(), '확인되지 않은 분입니다', '영업팀 김대리입니다', 'DIRECT')
			""", id, requesterId, companyId, createUser("reviewer"));
		return id;
	}

	private UUID insertRejectedAffiliation(UUID requesterId, UUID companyId) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_affiliation_requests (id, company_id, requester_user_id, request_type, method, status,
			    verification_basis_json, verification_policy_version, submitted_at, closed_at, close_reason,
			    rejection_reason, submitted_documents_json)
			VALUES (?, ?, ?, 'AFFILIATION', 'MANUAL', 'REJECTED', '{"source":"MANUAL"}', 'v1', now(), now(), 'REJECTED',
			        '서류가 다릅니다', '[{"storage_ref":"file-1"}]')
			""", id, companyId, requesterId);
		return id;
	}

	private void insertDelivery(UUID userId) {
		jdbc.update("""
			INSERT INTO notification_deliveries (id, user_id, notification_type, scheduled_at, status,
			                                     deduplication_key, payload_json)
			VALUES (?, ?, 'MORNING_DIGEST', now(), 'QUEUED', ?, '{}')
			""", IdGenerator.newId(), userId, "test-" + UUID.randomUUID());
	}

	private int countByUser(String table, UUID userId) {
		return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE user_id = ?", Integer.class, userId);
	}

	private ResultActions withdraw(UUID userId, String password) throws Exception {
		return as(userId, delete(PATH).contentType(MediaType.APPLICATION_JSON)
			.content("{\"password\":\"" + password + "\"}"));
	}

	private ResultActions as(UUID userId, MockHttpServletRequestBuilder request) throws Exception {
		return mockMvc.perform(request.header(DevAuthenticationFilter.HEADER, userId.toString()));
	}

	private UUID createUser(String prefix) {
		return users.save(User.signUp(prefix + "-" + UUID.randomUUID() + "@sai42.co.kr", prefix,
			passwordEncoder.encode(PASSWORD), Instant.now())).getId();
	}

	private UUID insertMember(UUID userId, UUID companyId, String role) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_members (id, user_id, company_id, company_role, connection_status, domain_verified,
			                             joined_at)
			VALUES (?, ?, ?, ?, 'CONNECTED', false, now())
			""", id, userId, companyId, role);
		return id;
	}

	private List<String> cleanups(UUID companyId) {
		return jdbc.queryForList("SELECT cleanup_status FROM company_abandonment_cleanups WHERE company_id = ?",
			String.class, companyId);
	}

	private UUID insertConversation(UUID ownerId, UUID companyId) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO ai_conversations (id, company_id, owner_user_id, conversation_status, started_at,
			                              conversation_type, title)
			VALUES (?, ?, ?, 'ACTIVE', ?, 'GENERAL', '대화')
			""", id, companyId, ownerId, Timestamp.from(Instant.now()));
		return id;
	}

	private UUID createCompany() {
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		transactionTemplate.executeWithoutResult(status -> companies.insertIfAbsent(IdGenerator.newId(), brn, "테스트"));
		return companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
	}
}

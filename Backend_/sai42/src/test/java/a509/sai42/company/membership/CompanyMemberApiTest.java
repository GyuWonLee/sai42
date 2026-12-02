package a509.sai42.company.membership;

import static org.hamcrest.Matchers.contains;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import com.jayway.jsonpath.JsonPath;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.CompanyRepository;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 기업 회원 목록(기업 관리자 전용). 실제 계정·연결로 권한을 판정한다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class CompanyMemberApiTest {

	private static final String PATH = "/api/v1/companies/{companyId}/members";
	private static final String TRANSFER_PATH = "/api/v1/companies/{companyId}/admin-transfers";
	private static final String DIRECTORY_PATH = "/api/v1/companies/{companyId}/member-directory";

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
	private UUID adminMemberId;
	private final Instant base = Instant.now().truncatedTo(ChronoUnit.MICROS);

	@BeforeEach
	void setUp() {
		companyId = createCompany();
		adminId = createUser("admin", "관리자");
		// 관리자가 가장 늦게 연결돼도 목록 맨 앞이다
		adminMemberId = insertMember(adminId, companyId, "ADMIN", base.plusSeconds(30));
	}

	@Test
	void 관리자는_연결_회원을_관리자_먼저_연결일_순으로_이메일과_함께_본다() throws Exception {
		UUID later = createUser("later", "나중회원");
		UUID earlier = createUser("earlier", "먼저회원");
		UUID laterMember = insertMember(later, companyId, "MEMBER", base.plusSeconds(20));
		UUID earlierMember = insertMember(earlier, companyId, "MEMBER", base.plusSeconds(10));
		// 목록에 나오지 않는 사람: 가입 승인 대기, 연결이 끝난 회원, 탈퇴한 계정
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.requestToJoin(createUser("pending", "대기"), companyId, false, Instant.now()));
		UUID ended = createUser("ended", "끝난회원");
		jdbc.update("UPDATE company_members SET ended_at = GREATEST(now(), created_at), end_reason = 'TEST' WHERE id = ?",
			insertMember(ended, companyId, "MEMBER", base));
		UUID withdrawn = createUser("withdrawn", "탈퇴회원");
		insertMember(withdrawn, companyId, "MEMBER", base);
		jdbc.update("UPDATE users SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?", withdrawn);

		as(adminId, get(PATH, companyId))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.items[*].memberId").value(contains(adminMemberId.toString(),
				earlierMember.toString(), laterMember.toString())))
			.andExpect(jsonPath("$.data.items[0].companyRole").value("ADMIN"))
			.andExpect(jsonPath("$.data.items[1].name").value("먼저회원"))
			.andExpect(jsonPath("$.data.items[1].email").value(email(earlier)))
			.andExpect(jsonPath("$.data.items[1].companyRole").value("MEMBER"))
			.andExpect(jsonPath("$.data.items[1].joinedAt").isString())
			.andExpect(jsonPath("$.data.items[1].domainVerified").value(false))
			.andExpect(jsonPath("$.data.items[1].version").isNumber())
			.andExpect(jsonPath("$.data.hasNext").value(false))
			.andExpect(jsonPath("$.data.nextCursor").doesNotExist());
	}

	@Test
	void 다음_페이지는_같은_순서로_이어서_읽는다() throws Exception {
		UUID first = insertMember(createUser("first", "첫째"), companyId, "MEMBER", base.plusSeconds(1));
		UUID second = insertMember(createUser("second", "둘째"), companyId, "MEMBER", base.plusSeconds(2));

		String body = as(adminId, get(PATH, companyId).param("size", "2"))
			.andExpect(jsonPath("$.data.items[*].memberId").value(contains(adminMemberId.toString(),
				first.toString())))
			.andExpect(jsonPath("$.data.hasNext").value(true))
			.andReturn().getResponse().getContentAsString();
		String cursor = JsonPath.read(body, "$.data.nextCursor");

		as(adminId, get(PATH, companyId).param("size", "2").param("cursor", cursor))
			.andExpect(jsonPath("$.data.items[*].memberId").value(contains(second.toString())))
			.andExpect(jsonPath("$.data.hasNext").value(false));
		as(adminId, get(PATH, companyId).param("cursor", "not-a-cursor"))
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
	}

	@Test
	void 회원_선택_목록은_연결_회원_누구나_관리자_먼저_이름순으로_이름과_역할만_본다() throws Exception {
		UUID haMember = createUser("ha", "하회원");
		UUID gaMember = createUser("ga", "가회원");
		insertMember(haMember, companyId, "MEMBER", base.plusSeconds(1));
		insertMember(gaMember, companyId, "MEMBER", base.plusSeconds(2));
		// 목록에 나오지 않는 사람: 가입 승인 대기, 연결이 끝난 회원, 탈퇴한 계정, 다른 기업 회원
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.requestToJoin(createUser("pending", "대기"), companyId, false, Instant.now()));
		jdbc.update("UPDATE company_members SET ended_at = GREATEST(now(), created_at), end_reason = 'TEST' WHERE id = ?",
			insertMember(createUser("ended", "끝난회원"), companyId, "MEMBER", base));
		UUID withdrawn = createUser("withdrawn", "탈퇴회원");
		insertMember(withdrawn, companyId, "MEMBER", base);
		jdbc.update("UPDATE users SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?", withdrawn);
		insertMember(createUser("other", "다른기업"), createCompany(), "MEMBER", base);

		as(haMember, get(DIRECTORY_PATH, companyId))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data[*].userId").value(contains(adminId.toString(), gaMember.toString(), haMember.toString())))
			.andExpect(jsonPath("$.data[*].name").value(contains("관리자", "가회원", "하회원")))
			.andExpect(jsonPath("$.data[0].companyRole").value("ADMIN"))
			.andExpect(jsonPath("$.data[1].companyRole").value("MEMBER"))
			.andExpect(jsonPath("$.data[*].me").value(contains(false, false, true)))
			.andExpect(jsonPath("$.data[0].email").doesNotExist())
			.andExpect(jsonPath("$.data[0].version").doesNotExist())
			.andExpect(jsonPath("$.data[0].memberId").doesNotExist());
		as(adminId, get(DIRECTORY_PATH, companyId))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data[0].me").value(true));
	}

	@Test
	void 회원_선택_목록은_관리자_후보_승인_대기_다른_기업이_볼_수_없다() throws Exception {
		UUID candidate = createUser("candidate", "후보");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.registerAdminCandidate(candidate, companyId));
		UUID pending = createUser("pending", "대기");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.requestToJoin(pending, companyId, false, Instant.now()));
		UUID otherAdmin = createUser("other", "다른관리자");
		insertMember(otherAdmin, createCompany(), "ADMIN", base);

		for (UUID outsider : List.of(candidate, pending, otherAdmin)) {
			as(outsider, get(DIRECTORY_PATH, companyId)).andExpect(status().isForbidden());
		}
	}

	@Test
	void 관리자가_아니면_볼_수_없다() throws Exception {
		UUID member = createUser("member", "회원");
		insertMember(member, companyId, "MEMBER", base);
		UUID pending = createUser("pending", "대기");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.requestToJoin(pending, companyId, false, Instant.now()));
		UUID otherAdmin = createUser("other", "다른관리자");
		insertMember(otherAdmin, createCompany(), "ADMIN", base);

		as(member, get(PATH, companyId))
			.andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("ROLE_NOT_ALLOWED"));
		as(pending, get(PATH, companyId))
			.andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("COMPANY_ACCESS_DENIED"));
		as(otherAdmin, get(PATH, companyId))
			.andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("COMPANY_ACCESS_DENIED"));
	}

	@Test
	void 관리자를_넘기면_기존_관리자는_일반_회원으로_남고_이력이_남는다() throws Exception {
		UUID target = createUser("target", "새관리자");
		UUID targetMember = insertMember(target, companyId, "MEMBER", base);

		transfer(adminId, targetMember, version(targetMember), "  담당자 변경  ", null)
			.andExpect(status().isCreated())
			.andExpect(jsonPath("$.data.previousAdmin.memberId").value(adminMemberId.toString()))
			.andExpect(jsonPath("$.data.previousAdmin.name").value("관리자"))
			.andExpect(jsonPath("$.data.newAdmin.memberId").value(targetMember.toString()))
			.andExpect(jsonPath("$.data.newAdmin.name").value("새관리자"))
			.andExpect(jsonPath("$.data.transferredAt").isString());

		assertThat(role(adminMemberId)).isEqualTo("MEMBER");
		assertThat(role(targetMember)).isEqualTo("ADMIN");
		assertThat(jdbc.queryForMap("""
			SELECT event_type, member_id, user_id, related_member_id, actor_user_id, reason
			FROM company_member_events WHERE company_id = ?
			""", companyId)).containsEntry("event_type", "ADMIN_TRANSFERRED")
			.containsEntry("member_id", targetMember).containsEntry("user_id", target)
			.containsEntry("related_member_id", adminMemberId).containsEntry("actor_user_id", adminId)
			.containsEntry("reason", "담당자 변경");
		// 권한은 바로 바뀐다
		as(adminId, get(PATH, companyId))
			.andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("ROLE_NOT_ALLOWED"));
		as(target, get(PATH, companyId)).andExpect(status().isOk());
	}

	@Test
	void 연결된_일반_회원에게만_최신_version으로_넘길_수_있다() throws Exception {
		UUID member = createUser("member", "회원");
		UUID memberRow = insertMember(member, companyId, "MEMBER", base);
		UUID pending = createUser("pending", "대기");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.requestToJoin(pending, companyId, false, Instant.now()));
		UUID pendingRow = jdbc.queryForObject("SELECT id FROM company_members WHERE user_id = ?", UUID.class, pending);
		UUID withdrawn = createUser("withdrawn", "탈퇴");
		UUID withdrawnRow = insertMember(withdrawn, companyId, "MEMBER", base);
		jdbc.update("UPDATE users SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?", withdrawn);
		UUID otherCompanyRow = insertMember(createUser("other", "다른기업"), createCompany(), "MEMBER", base);

		transfer(adminId, adminMemberId, version(adminMemberId))
			.andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("STATE_CONFLICT"));
		transfer(adminId, pendingRow, version(pendingRow))
			.andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("STATE_CONFLICT"));
		transfer(adminId, withdrawnRow, version(withdrawnRow))
			.andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("STATE_CONFLICT"));
		transfer(adminId, otherCompanyRow, 0)
			.andExpect(status().isNotFound()).andExpect(jsonPath("$.error.code").value("RESOURCE_NOT_FOUND"));
		transfer(adminId, memberRow, version(memberRow) + 1)
			.andExpect(status().isPreconditionFailed()).andExpect(jsonPath("$.error.code").value("VERSION_CONFLICT"));
		transfer(member, memberRow, version(memberRow))
			.andExpect(status().isForbidden()).andExpect(jsonPath("$.error.code").value("ROLE_NOT_ALLOWED"));

		assertThat(role(adminMemberId)).isEqualTo("ADMIN");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM company_member_events WHERE company_id = ?",
			Integer.class, companyId)).isZero();
	}

	@Test
	void 같은_멱등_키로_다시_보내면_처음_결과를_돌려준다() throws Exception {
		UUID targetMember = insertMember(createUser("target", "새관리자"), companyId, "MEMBER", base);
		long version = version(targetMember);
		String key = UUID.randomUUID().toString();

		String first = transfer(adminId, targetMember, version, null, key)
			.andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
		String transferId = JsonPath.read(first, "$.data.transferId");
		transfer(adminId, targetMember, version, null, key)
			.andExpect(status().isCreated())
			.andExpect(jsonPath("$.data.transferId").value(transferId));

		assertThat(jdbc.queryForObject("SELECT count(*) FROM company_member_events WHERE company_id = ?",
			Integer.class, companyId)).isOne();
	}

	@Test
	void 내보낸_회원은_기업_접근이_끊기고_내_정보로_안내받고_다시_가입_요청할_수_있다() throws Exception {
		UUID member = createUser("member", "내보낼회원");
		UUID memberRow = insertMember(member, companyId, "MEMBER", base);

		removeRequest(adminId, memberRow, version(memberRow))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.memberId").value(memberRow.toString()))
			.andExpect(jsonPath("$.data.removedAt").isString())
			.andExpect(jsonPath("$.data.restorableUntil").isString());

		assertThat(jdbc.queryForMap("SELECT ended_at IS NOT NULL AS ended, end_reason FROM company_members WHERE id = ?",
			memberRow)).containsEntry("ended", true).containsEntry("end_reason", "REMOVED_BY_ADMIN");
		assertThat(jdbc.queryForMap("""
			SELECT event_type, user_id, related_member_id, actor_user_id, reason
			FROM company_member_events WHERE member_id = ?
			""", memberRow)).containsEntry("event_type", "MEMBER_REMOVED").containsEntry("user_id", member)
			.containsEntry("related_member_id", null).containsEntry("actor_user_id", adminId)
			.containsEntry("reason", null);
		as(adminId, get(PATH, companyId))
			.andExpect(jsonPath("$.data.items[*].memberId").value(not(hasItem(memberRow.toString()))));
		as(adminId, get(PATH, companyId).param("status", "REMOVED"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.items[0].memberId").value(memberRow.toString()))
			.andExpect(jsonPath("$.data.items[0].name").value("내보낼회원"))
			.andExpect(jsonPath("$.data.items[0].email").value(email(member)))
			.andExpect(jsonPath("$.data.items[0].restorableUntil").isString())
			.andExpect(jsonPath("$.data.items[0].restorable").value(true));

		// 연결이 없어 기업 정보는 못 보고, 내 정보에서 어디서 왜 끊겼는지 안내받는다
		as(member, get("/api/v1/companies/{companyId}/profile", companyId))
			.andExpect(status().isForbidden());
		as(member, get("/api/v1/users/me"))
			.andExpect(jsonPath("$.data.companyId").doesNotExist())
			.andExpect(jsonPath("$.data.lastMembership.companyId").value(companyId.toString()))
			.andExpect(jsonPath("$.data.lastMembership.companyName").value("테스트"))
			.andExpect(jsonPath("$.data.lastMembership.endReason").value("REMOVED_BY_ADMIN"))
			.andExpect(jsonPath("$.data.lastMembership.endedAt").isString())
			.andExpect(jsonPath("$.data.lastMembership.canRerequest").value(true));
		// 가입 요청 이력이 없어도 연결 이력이 있으면 다시 요청할 수 있다
		as(member, post("/api/v1/companies/{companyId}/join-requests", companyId)
			.contentType(MediaType.APPLICATION_JSON).content("{\"message\":null}"))
			.andExpect(status().isCreated());
	}

	@Test
	void 내보낼_수_있는_사람은_연결된_일반_회원뿐이다() throws Exception {
		UUID member = createUser("member", "회원");
		UUID memberRow = insertMember(member, companyId, "MEMBER", base);

		removeRequest(adminId, adminMemberId, version(adminMemberId))
			.andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("STATE_CONFLICT"));
		removeRequest(adminId, memberRow, version(memberRow) + 1)
			.andExpect(status().isPreconditionFailed()).andExpect(jsonPath("$.error.code").value("VERSION_CONFLICT"));
		removeRequest(member, memberRow, version(memberRow))
			.andExpect(status().isForbidden()).andExpect(jsonPath("$.error.code").value("ROLE_NOT_ALLOWED"));
		assertThat(jdbc.queryForObject("SELECT ended_at IS NULL FROM company_members WHERE id = ?", Boolean.class,
			memberRow)).isTrue();
	}

	@Test
	void 칠일_안에_되돌리면_새_연결로_바로_돌아오고_다시_보내도_같은_결과다() throws Exception {
		UUID member = createUser("member", "돌아올회원");
		UUID memberRow = insertMember(member, companyId, "MEMBER", base);
		remove(memberRow);

		String body = restoreRequest(memberRow)
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.restoredAt").isString())
			.andReturn().getResponse().getContentAsString();
		String restored = JsonPath.read(body, "$.data.memberId");
		assertThat(restored).isNotEqualTo(memberRow.toString());

		restoreRequest(memberRow)
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.memberId").value(restored));
		as(adminId, get(PATH, companyId))
			.andExpect(jsonPath("$.data.items[*].memberId").value(hasItem(restored)));
		as(adminId, get(PATH, companyId).param("status", "REMOVED"))
			.andExpect(jsonPath("$.data.items").isEmpty());
		as(member, get("/api/v1/users/me"))
			.andExpect(jsonPath("$.data.companyId").value(companyId.toString()))
			.andExpect(jsonPath("$.data.lastMembership").doesNotExist());
		assertThat(jdbc.queryForMap("""
			SELECT member_id, user_id, related_member_id, actor_user_id
			FROM company_member_events WHERE event_type = 'MEMBER_RESTORED' AND related_member_id = ?
			""", memberRow)).containsEntry("member_id", UUID.fromString(restored)).containsEntry("user_id", member)
			.containsEntry("actor_user_id", adminId);
	}

	@Test
	void 되돌릴_수_없으면_이유를_알려준다() throws Exception {
		UUID expired = createUser("expired", "기간지남");
		UUID expiredRow = insertMember(expired, companyId, "MEMBER", base.minus(30, ChronoUnit.DAYS));
		remove(expiredRow);
		// 내보낸 시각은 연결 종료 시각과 이력 시각에 같이 남는다
		jdbc.update("UPDATE company_member_events SET occurred_at = now() - interval '7 days 1 minute' "
			+ "WHERE member_id = ?", expiredRow);
		jdbc.update("""
			UPDATE company_members SET created_at = now() - interval '30 days', ended_at = now() - interval '7 days 1 minute'
			WHERE id = ?
			""", expiredRow);
		UUID withdrawn = createUser("withdrawn", "탈퇴");
		UUID withdrawnRow = insertMember(withdrawn, companyId, "MEMBER", base);
		remove(withdrawnRow);
		jdbc.update("UPDATE users SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?", withdrawn);
		UUID moved = createUser("moved", "다른기업");
		UUID movedRow = insertMember(moved, companyId, "MEMBER", base);
		remove(movedRow);
		insertMember(moved, createCompany(), "MEMBER", base);
		UUID connectedRow = insertMember(createUser("connected", "연결중"), companyId, "MEMBER", base);

		restoreFails(expiredRow, "EXPIRED");
		restoreFails(withdrawnRow, "ACCOUNT_INACTIVE");
		restoreFails(movedRow, "ALREADY_CONNECTED");
		restoreRequest(connectedRow)
			.andExpect(status().isNotFound()).andExpect(jsonPath("$.error.code").value("RESOURCE_NOT_FOUND"));
		// 7일 지난 사람은 되돌리기 목록에서 빠지고, 되돌릴 수 없는 사람은 restorable=false로 보인다
		as(adminId, get(PATH, companyId).param("status", "REMOVED"))
			.andExpect(jsonPath("$.data.items[*].memberId").value(contains(movedRow.toString(),
				withdrawnRow.toString())))
			.andExpect(jsonPath("$.data.items[0].restorable").value(false))
			.andExpect(jsonPath("$.data.items[1].restorable").value(false));
	}

	private ResultActions removeRequest(UUID userId, UUID memberRow, long version) throws Exception {
		return as(userId, delete(PATH + "/{memberId}", companyId, memberRow).param("version", String.valueOf(version)));
	}

	private ResultActions restoreRequest(UUID memberRow) throws Exception {
		return as(adminId, post(PATH + "/{memberId}/restore", companyId, memberRow));
	}

	@Test
	void 되돌리는_사이_탈퇴가_먼저_끝나면_탈퇴_계정으로_보고_거절한다() throws Exception {
		UUID member = createUser("member", "탈퇴중");
		UUID memberRow = insertMember(member, companyId, "MEMBER", base);
		remove(memberRow);
		CountDownLatch locked = new CountDownLatch(1);
		// 탈퇴처럼 계정 행을 먼저 잠그고 WITHDRAWN으로 바꾼 뒤 잠시 들고 있다가 커밋한다
		CompletableFuture<Void> withdrawal = CompletableFuture.runAsync(() -> transactionTemplate.executeWithoutResult(s -> {
			jdbc.queryForObject("SELECT id FROM users WHERE id = ? FOR UPDATE", UUID.class, member);
			jdbc.update("UPDATE users SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?", member);
			locked.countDown();
			try {
				Thread.sleep(500);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}));
		locked.await(5, TimeUnit.SECONDS);

		// 되돌리기는 계정 잠금에서 기다렸다가 탈퇴한 상태를 보고 거절한다
		restoreFails(memberRow, "ACCOUNT_INACTIVE");
		withdrawal.get(5, TimeUnit.SECONDS);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM company_members WHERE user_id = ? AND ended_at IS NULL",
			Integer.class, member)).isZero();
	}

	private void remove(UUID memberRow) throws Exception {
		removeRequest(adminId, memberRow, version(memberRow)).andExpect(status().isOk());
	}

	private void restoreFails(UUID memberRow, String reason) throws Exception {
		restoreRequest(memberRow)
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.code").value("STATE_CONFLICT"))
			.andExpect(jsonPath("$.error.details.reason").value(reason));
	}

	private ResultActions transfer(UUID userId, UUID targetMemberId, long version) throws Exception {
		return transfer(userId, targetMemberId, version, null, null);
	}

	private ResultActions transfer(UUID userId, UUID targetMemberId, long version, String reason, String key)
		throws Exception {
		String body = "{\"targetMemberId\":\"" + targetMemberId + "\",\"version\":" + version
			+ (reason == null ? "" : ",\"reason\":\"" + reason + "\"") + "}";
		MockHttpServletRequestBuilder request = post(TRANSFER_PATH, companyId).contentType(MediaType.APPLICATION_JSON)
			.content(body);
		return as(userId, key == null ? request : request.header("Idempotency-Key", key));
	}

	private long version(UUID memberId) {
		return jdbc.queryForObject("SELECT version FROM company_members WHERE id = ?", Long.class, memberId);
	}

	private String role(UUID memberId) {
		return jdbc.queryForObject("SELECT company_role FROM company_members WHERE id = ?", String.class, memberId);
	}

	private ResultActions as(UUID userId, MockHttpServletRequestBuilder request) throws Exception {
		return mockMvc.perform(request.header(DevAuthenticationFilter.HEADER, userId.toString()));
	}

	// 생성 시각은 1시간 전으로 둔다. DB 기본값(DB 시계)을 쓰면 컨테이너 시계가 앱보다 빠를 때 바로 내보낸 종료 시각(앱 시계)이
	// 생성 시각보다 앞서 ck_members_end_order에 걸린다
	private UUID insertMember(UUID userId, UUID company, String role, Instant joinedAt) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_members (id, user_id, company_id, company_role, connection_status, domain_verified,
			                             joined_at, created_at)
			VALUES (?, ?, ?, ?, 'CONNECTED', false, ?, now() - interval '1 hour')
			""", id, userId, company, role, Timestamp.from(joinedAt));
		return id;
	}

	private UUID createUser(String prefix, String name) {
		return users.save(User.signUp(prefix + "-" + UUID.randomUUID() + "@sai42.co.kr", name, "{bcrypt}not-used",
			Instant.now())).getId();
	}

	private String email(UUID userId) {
		return users.findById(userId).orElseThrow().getEmailNormalized();
	}

	private UUID createCompany() {
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		transactionTemplate.executeWithoutResult(status -> companies.insertIfAbsent(IdGenerator.newId(), brn, "테스트"));
		return companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
	}
}

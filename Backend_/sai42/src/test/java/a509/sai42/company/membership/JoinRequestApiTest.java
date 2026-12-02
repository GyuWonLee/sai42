package a509.sai42.company.membership;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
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
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.affiliation.AffiliationEnums.HomepageSource;
import a509.sai42.company.affiliation.CompanyAffiliationRequest;
import a509.sai42.company.affiliation.CompanyAffiliationRequest.AutoVerification;
import a509.sai42.company.affiliation.CompanyAffiliationRequestRepository;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 기업 관리자의 가입 요청 목록·처리(API 명세 6.5). 개발용 역할 헤더 없이 실제 계정·연결로 권한을 판정한다(70).
 * 연결·요청은 가입과 같은 MembershipCommandService로 만든다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class JoinRequestApiTest {

	private static final String PATH = "/api/v1/companies/{companyId}/join-requests";

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	@Autowired
	CompanyRepository companies;

	@Autowired
	MembershipCommandService membershipCommands;

	@Autowired
	MembershipQueryService membershipQueryService;

	@Autowired
	CompanyAffiliationRequestRepository affiliationRequests;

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

	// 목록

	@Test
	void 관리자는_대기_요청을_먼저_온_순서로_요청자_정보와_함께_본다() throws Exception {
		UUID first = createUser("first");
		UUID second = createUser("second");
		requestToJoin(first, true);
		requestToJoin(second, false);

		as(adminId, get(PATH, companyId))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.items.length()").value(2))
			.andExpect(jsonPath("$.data.items[0].requester.userId").value(first.toString()))
			.andExpect(jsonPath("$.data.items[0].requester.name").value("홍길동"))
			.andExpect(jsonPath("$.data.items[0].requester.email").value(email(first)))
			.andExpect(jsonPath("$.data.items[0].status").value("PENDING"))
			.andExpect(jsonPath("$.data.items[0].source").value("DIRECT"))
			.andExpect(jsonPath("$.data.items[0].domainVerified").value(true))
			.andExpect(jsonPath("$.data.items[0].requestedAt").isString())
			.andExpect(jsonPath("$.data.items[0].version").isNumber())
			.andExpect(jsonPath("$.data.items[1].requester.userId").value(second.toString()))
			.andExpect(jsonPath("$.data.items[1].domainVerified").value(false))
			.andExpect(jsonPath("$.data.hasNext").value(false))
			.andExpect(jsonPath("$.data.nextCursor").doesNotExist());
	}

	@Test
	void 최초_관리자_확정으로_전환된_후보의_요청도_대기_목록에_있다() throws Exception {
		UUID otherCompany = createCompany();
		UUID candidate = createUser("candidate");
		UUID newAdmin = createUser("new-admin");
		transactionTemplate.executeWithoutResult(status -> {
			membershipCommands.registerAdminCandidate(candidate, otherCompany);
			membershipCommands.confirmFirstAdmin(newAdmin, otherCompany, Instant.now());
		});

		as(newAdmin, get(PATH, otherCompany))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.items.length()").value(1))
			.andExpect(jsonPath("$.data.items[0].requester.userId").value(candidate.toString()))
			.andExpect(jsonPath("$.data.items[0].source").value("ADMIN_CANDIDATE_CONVERTED"));
	}

	@Test
	void 다음_페이지는_cursor로_이어서_본다() throws Exception {
		UUID first = createUser("first");
		UUID second = createUser("second");
		UUID third = createUser("third");
		requestToJoin(first, false);
		requestToJoin(second, false);
		requestToJoin(third, false);

		String body = as(adminId, get(PATH, companyId).param("size", "2"))
			.andExpect(jsonPath("$.data.items.length()").value(2))
			.andExpect(jsonPath("$.data.hasNext").value(true))
			.andReturn().getResponse().getContentAsString();
		String cursor = JsonPath.read(body, "$.data.nextCursor");

		as(adminId, get(PATH, companyId).param("size", "2").param("cursor", cursor))
			.andExpect(jsonPath("$.data.items.length()").value(1))
			.andExpect(jsonPath("$.data.items[0].requester.userId").value(third.toString()))
			.andExpect(jsonPath("$.data.hasNext").value(false));
	}

	@Test
	void 상태로_거른다() throws Exception {
		UUID pending = createUser("pending");
		UUID cancelled = createUser("cancelled");
		requestToJoin(pending, false);
		requestToJoin(cancelled, false);
		// DB로 취소 상태를 바로 만든다
		jdbc.update("""
			UPDATE company_join_requests SET request_status = 'CANCELLED', closed_at = now(),
			       close_reason = 'REQUESTER_CANCELLED'
			WHERE company_id = ? AND requester_user_id = ?
			""", companyId, cancelled);

		as(adminId, get(PATH, companyId).param("status", "CANCELLED"))
			.andExpect(jsonPath("$.data.items.length()").value(1))
			.andExpect(jsonPath("$.data.items[0].requester.userId").value(cancelled.toString()))
			.andExpect(jsonPath("$.data.items[0].closeReason").value("REQUESTER_CANCELLED"))
			.andExpect(jsonPath("$.data.items[0].closedAt").isString());
		as(adminId, get(PATH, companyId))
			.andExpect(jsonPath("$.data.items.length()").value(1))
			.andExpect(jsonPath("$.data.items[0].requester.userId").value(pending.toString()));
	}

	@Test
	void 정리가_끝난_기업은_정리_전_요청을_새_관리자에게_보이지_않는다() throws Exception {
		UUID former = createUser("former");
		UUID current = createUser("current");
		requestToJoin(former, false);
		// 예전 회원 시절의 요청(취소됨) 뒤에 기업이 정리됐다
		jdbc.update("""
			UPDATE company_join_requests SET request_status = 'CANCELLED', closed_at = now() - interval '2 days',
			       close_reason = 'REQUESTER_CANCELLED', requested_at = now() - interval '3 days'
			WHERE company_id = ? AND requester_user_id = ?
			""", companyId, former);
		jdbc.update("UPDATE companies SET public_data_reset_at = now() - interval '1 day' WHERE id = ?", companyId);
		requestToJoin(current, false);

		as(adminId, get(PATH, companyId).param("status", "CANCELLED"))
			.andExpect(jsonPath("$.data.items").isEmpty());
		as(adminId, get(PATH, companyId))
			.andExpect(jsonPath("$.data.items.length()").value(1))
			.andExpect(jsonPath("$.data.items[0].requester.userId").value(current.toString()));
	}

	@Test
	void 다른_기업의_요청은_섞이지_않는다() throws Exception {
		UUID otherCompany = createCompany();
		UUID otherAdmin = createUser("other-admin");
		UUID otherPending = createUser("other-pending");
		transactionTemplate.executeWithoutResult(status -> {
			membershipCommands.confirmFirstAdmin(otherAdmin, otherCompany, Instant.now());
			membershipCommands.requestToJoin(otherPending, otherCompany, false, Instant.now());
		});

		as(adminId, get(PATH, companyId))
			.andExpect(jsonPath("$.data.items.length()").value(0));
	}

	@Test
	void 페이지_크기와_cursor와_상태가_잘못되면_거절한다() throws Exception {
		as(adminId, get(PATH, companyId).param("size", "0")).andExpect(status().isUnprocessableContent());
		as(adminId, get(PATH, companyId).param("size", "101")).andExpect(status().isUnprocessableContent());
		as(adminId, get(PATH, companyId).param("cursor", "not-a-cursor"))
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
		as(adminId, get(PATH, companyId).param("status", "UNKNOWN")).andExpect(status().isBadRequest());
	}

	// 목록 권한

	@Test
	void 관리자가_아니면_목록을_볼_수_없다() throws Exception {
		UUID pending = createUser("pending");
		requestToJoin(pending, false);
		UUID member = createUser("member");
		insertMember(member, companyId);
		UUID otherCompany = createCompany();
		UUID otherAdmin = createUser("other-admin");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.confirmFirstAdmin(otherAdmin, otherCompany, Instant.now()));

		as(member, get(PATH, companyId))
			.andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("ROLE_NOT_ALLOWED"));
		as(otherAdmin, get(PATH, companyId))
			.andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("COMPANY_ACCESS_DENIED"));
		as(pending, get(PATH, companyId))
			.andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("COMPANY_ACCESS_DENIED"));
		mockMvc.perform(get(PATH, companyId)).andExpect(status().isUnauthorized());
	}

	// 승인·반려

	@Test
	void 승인하면_요청은_APPROVED이고_요청자는_일반_회원이_된다() throws Exception {
		UUID pending = createUser("pending");
		UUID requestId = requestToJoin(pending, true);

		decide(adminId, requestId, "APPROVE", null, version(requestId))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.requestId").value(requestId.toString()))
			.andExpect(jsonPath("$.data.status").value("APPROVED"))
			.andExpect(jsonPath("$.data.reviewedAt").isString())
			.andExpect(jsonPath("$.data.rejectionReason").doesNotExist())
			.andExpect(jsonPath("$.data.version").value(version(requestId)));

		assertThat(jdbc.queryForMap("SELECT reviewer_user_id, request_status FROM company_join_requests WHERE id = ?",
			requestId)).containsEntry("reviewer_user_id", adminId).containsEntry("request_status", "APPROVED");
		assertThat(memberRow(pending)).containsEntry("company_role", "MEMBER")
			.containsEntry("connection_status", "CONNECTED");
		assertThat(memberRow(pending).get("joined_at")).isNotNull();
		assertThat(membershipQueryService.requireConnectedMember(pending, companyId).companyId()).isEqualTo(companyId);
		as(adminId, get(PATH, companyId).param("status", "APPROVED"))
			.andExpect(jsonPath("$.data.items[0].requestId").value(requestId.toString()));
	}

	@Test
	void 반려하면_사유를_남기고_요청자는_반려_상태로_기업_자료에_접근할_수_없다() throws Exception {
		UUID pending = createUser("pending");
		UUID requestId = requestToJoin(pending, false);

		decide(adminId, requestId, "REJECT", "  재직 확인이 되지 않습니다.  ", version(requestId))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.status").value("REJECTED"))
			.andExpect(jsonPath("$.data.rejectionReason").value("재직 확인이 되지 않습니다."));

		assertThat(memberRow(pending)).containsEntry("company_role", "NONE")
			.containsEntry("connection_status", "REJECTED");
		assertThat(memberRow(pending).get("ended_at")).isNull();
		assertThatThrownBy(() -> membershipQueryService.requirePublicViewer(pending, companyId))
			.isInstanceOfSatisfying(BusinessException.class,
				e -> assertThat(e.getErrorCode()).isEqualTo(CommonErrorCode.COMPANY_ACCESS_DENIED));
	}

	@Test
	void 반려_사유가_없거나_버전이_없으면_422다() throws Exception {
		UUID requestId = requestToJoin(createUser("pending"), false);

		decide(adminId, requestId, "REJECT", " ", version(requestId))
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
		as(adminId, patch(PATH + "/{requestId}", companyId, requestId).contentType(MediaType.APPLICATION_JSON)
				.content("{\"decision\":\"APPROVE\"}"))
			.andExpect(status().isUnprocessableContent());
		assertThat(requestStatus(requestId)).isEqualTo("PENDING");
	}

	@Test
	void 버전이_다르면_412_이미_처리됐으면_409_다른_기업_요청이면_404다() throws Exception {
		UUID requestId = requestToJoin(createUser("pending"), false);
		long before = version(requestId);

		decide(adminId, requestId, "APPROVE", null, before + 1)
			.andExpect(status().isPreconditionFailed())
			.andExpect(jsonPath("$.error.code").value("VERSION_CONFLICT"));
		decide(adminId, requestId, "APPROVE", null, before).andExpect(status().isOk());
		decide(adminId, requestId, "REJECT", "중복", before)
			.andExpect(status().isPreconditionFailed());
		decide(adminId, requestId, "REJECT", "중복", version(requestId))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.code").value("STATE_CONFLICT"));

		UUID otherCompany = createCompany();
		UUID otherAdmin = createUser("other-admin");
		UUID otherPending = createUser("other-pending");
		UUID otherRequest = transactionTemplate.execute(status -> {
			membershipCommands.confirmFirstAdmin(otherAdmin, otherCompany, Instant.now());
			return membershipCommands.requestToJoin(otherPending, otherCompany, false, Instant.now()).joinRequest()
				.getId();
		});
		decide(adminId, otherRequest, "APPROVE", null, version(otherRequest))
			.andExpect(status().isNotFound())
			.andExpect(jsonPath("$.error.code").value("RESOURCE_NOT_FOUND"));
		assertThat(requestStatus(otherRequest)).isEqualTo("PENDING");
	}

	@Test
	void 요청자_계정이_활성이_아니거나_연결이_바뀌었으면_409다() throws Exception {
		UUID suspended = createUser("suspended");
		UUID suspendedRequest = requestToJoin(suspended, false);
		jdbc.update("UPDATE users SET account_status = 'SUSPENDED' WHERE id = ?", suspended);
		UUID moved = createUser("moved");
		UUID movedRequest = requestToJoin(moved, false);
		jdbc.update("UPDATE company_members SET ended_at = GREATEST(now(), created_at), end_reason = 'TEST' WHERE user_id = ?", moved);

		decide(adminId, suspendedRequest, "APPROVE", null, version(suspendedRequest))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.code").value("STATE_CONFLICT"));
		decide(adminId, movedRequest, "APPROVE", null, version(movedRequest))
			.andExpect(status().isConflict());
		assertThat(requestStatus(suspendedRequest)).isEqualTo("PENDING");
		assertThat(requestStatus(movedRequest)).isEqualTo("PENDING");
	}

	@Test
	void 관리자가_아니면_처리할_수_없다() throws Exception {
		UUID pending = createUser("pending");
		UUID requestId = requestToJoin(pending, false);
		UUID member = createUser("member");
		insertMember(member, companyId);

		decide(member, requestId, "APPROVE", null, version(requestId))
			.andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("ROLE_NOT_ALLOWED"));
		decide(pending, requestId, "APPROVE", null, version(requestId))
			.andExpect(status().isForbidden());
		assertThat(requestStatus(requestId)).isEqualTo("PENDING");
	}

	@Test
	void 같은_요청을_동시에_승인과_반려하면_하나만_처리된다() {
		UUID pending = createUser("pending");
		UUID requestId = requestToJoin(pending, false);
		long current = version(requestId);

		CompletableFuture<Integer> approve = CompletableFuture.supplyAsync(() ->
			statusOf(() -> decide(adminId, requestId, "APPROVE", null, current)));
		CompletableFuture<Integer> reject = CompletableFuture.supplyAsync(() ->
			statusOf(() -> decide(adminId, requestId, "REJECT", "동시", current)));
		List<Integer> statuses = List.of(approve.join(), reject.join());

		assertThat(statuses).containsOnlyOnce(200);
		assertThat(statuses).anyMatch(code -> code == 412 || code == 409);
		String decided = requestStatus(requestId);
		assertThat(memberRow(pending).get("connection_status"))
			.isEqualTo(decided.equals("APPROVED") ? "CONNECTED" : "REJECTED");
	}

	// 본인 취소

	@Test
	void 본인이_대기_요청을_취소하면_요청은_CANCELLED이고_연결이_종료된다() throws Exception {
		UUID pending = createUser("pending");
		UUID requestId = requestToJoin(pending, true);

		cancel(pending, requestId)
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.requestId").value(requestId.toString()))
			.andExpect(jsonPath("$.data.status").value("CANCELLED"))
			.andExpect(jsonPath("$.data.closeReason").value("REQUESTER_CANCELLED"))
			.andExpect(jsonPath("$.data.closedAt").isString())
			.andExpect(jsonPath("$.data.reviewedAt").doesNotExist());

		assertThat(jdbc.queryForMap("SELECT reviewer_user_id, closed_at FROM company_join_requests WHERE id = ?",
			requestId)).containsEntry("reviewer_user_id", null).extractingByKey("closed_at").isNotNull();
		assertThat(memberRow(pending)).containsEntry("connection_status", "JOIN_APPROVAL_PENDING")
			.extractingByKey("ended_at").isNotNull();
		assertThat(jdbc.queryForObject("SELECT end_reason FROM company_members WHERE user_id = ?", String.class,
			pending)).isEqualTo("JOIN_REQUEST_CANCELLED");
		assertThat(membershipQueryService.findCurrentMembership(pending)).isEmpty();
		as(pending, get("/api/v1/users/me"))
			.andExpect(jsonPath("$.data.connectionStatus").value("UNLINKED"));
		as(adminId, get(PATH, companyId).param("status", "CANCELLED"))
			.andExpect(jsonPath("$.data.items[0].requestId").value(requestId.toString()));
	}

	@Test
	void 이미_처리되거나_취소된_요청은_취소할_수_없다() throws Exception {
		UUID approved = createUser("approved");
		UUID approvedRequest = requestToJoin(approved, false);
		decide(adminId, approvedRequest, "APPROVE", null, version(approvedRequest)).andExpect(status().isOk());
		UUID rejected = createUser("rejected");
		UUID rejectedRequest = requestToJoin(rejected, false);
		decide(adminId, rejectedRequest, "REJECT", "확인 불가", version(rejectedRequest)).andExpect(status().isOk());
		UUID cancelled = createUser("cancelled");
		UUID cancelledRequest = requestToJoin(cancelled, false);
		cancel(cancelled, cancelledRequest).andExpect(status().isOk());

		cancel(approved, approvedRequest)
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.code").value("JOIN_REQUEST_NOT_CANCELLABLE"));
		cancel(rejected, rejectedRequest)
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.code").value("JOIN_REQUEST_NOT_CANCELLABLE"));
		cancel(cancelled, cancelledRequest)
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.code").value("JOIN_REQUEST_NOT_CANCELLABLE"));
		assertThat(memberRow(approved)).containsEntry("connection_status", "CONNECTED")
			.containsEntry("ended_at", null);
	}

	@Test
	void 남의_요청이나_다른_기업_경로의_요청은_404이고_비로그인은_401이다() throws Exception {
		UUID pending = createUser("pending");
		UUID requestId = requestToJoin(pending, false);
		UUID otherCompany = createCompany();

		cancel(adminId, requestId)
			.andExpect(status().isNotFound())
			.andExpect(jsonPath("$.error.code").value("RESOURCE_NOT_FOUND"));
		cancel(createUser("stranger"), requestId).andExpect(status().isNotFound());
		as(pending, delete(PATH + "/{requestId}", otherCompany, requestId)).andExpect(status().isNotFound());
		mockMvc.perform(delete(PATH + "/{requestId}", companyId, requestId)).andExpect(status().isUnauthorized());
		assertThat(requestStatus(requestId)).isEqualTo("PENDING");
	}

	@Test
	void 취소와_승인이_동시에_오면_하나만_처리된다() {
		UUID pending = createUser("pending");
		UUID requestId = requestToJoin(pending, false);
		long current = version(requestId);

		CompletableFuture<Integer> approve = CompletableFuture.supplyAsync(() ->
			statusOf(() -> decide(adminId, requestId, "APPROVE", null, current)));
		CompletableFuture<Integer> cancel = CompletableFuture.supplyAsync(() ->
			statusOf(() -> cancel(pending, requestId)));
		List<Integer> statuses = List.of(approve.join(), cancel.join());

		assertThat(statuses).containsOnlyOnce(200);
		Map<String, Object> member = memberRow(pending);
		if (requestStatus(requestId).equals("APPROVED")) {
			assertThat(member).containsEntry("connection_status", "CONNECTED").containsEntry("ended_at", null);
		} else {
			assertThat(requestStatus(requestId)).isEqualTo("CANCELLED");
			assertThat(member.get("ended_at")).isNotNull();
		}
	}

	// 재요청

	@Test
	void 반려된_사용자가_재요청하면_반려_연결을_종료하고_새_대기_요청을_만든다() throws Exception {
		UUID user = createUser("rejected");
		UUID first = requestToJoin(user, false);
		decide(adminId, first, "REJECT", "재직 확인 불가", version(first)).andExpect(status().isOk());
		// 기업의 자동 확인 홈페이지 도메인과 이메일 도메인이 같으면 도메인 확인을 다시 계산해 true가 된다
		approveDomain("sai42.co.kr");

		String body = rerequest(user, "  재직증명서를 준비했습니다.  ")
			.andExpect(status().isCreated())
			.andExpect(jsonPath("$.data.status").value("PENDING"))
			.andExpect(jsonPath("$.data.source").value("DIRECT"))
			.andExpect(jsonPath("$.data.requestNote").value("재직증명서를 준비했습니다."))
			.andExpect(jsonPath("$.data.domainVerified").value(true))
			.andReturn().getResponse().getContentAsString();
		UUID second = UUID.fromString(JsonPath.read(body, "$.data.requestId"));

		assertThat(second).isNotEqualTo(first);
		assertThat(requestStatus(first)).isEqualTo("REJECTED");
		List<Map<String, Object>> rows = jdbc.queryForList("""
			SELECT connection_status, ended_at, end_reason FROM company_members WHERE user_id = ? ORDER BY id
			""", user);
		assertThat(rows).hasSize(2);
		assertThat(rows.get(0)).containsEntry("connection_status", "REJECTED")
			.containsEntry("end_reason", "REJOIN_REQUESTED");
		assertThat(rows.get(1)).containsEntry("connection_status", "JOIN_APPROVAL_PENDING")
			.containsEntry("ended_at", null);
		as(adminId, get(PATH, companyId))
			.andExpect(jsonPath("$.data.items[0].requestId").value(second.toString()));
	}

	@Test
	void 취소한_사용자는_메모_없이_다시_요청할_수_있다() throws Exception {
		UUID user = createUser("cancelled");
		UUID first = requestToJoin(user, false);
		cancel(user, first).andExpect(status().isOk());

		mockMvc.perform(post(PATH, companyId).header(DevAuthenticationFilter.HEADER, user.toString()))
			.andExpect(status().isCreated())
			.andExpect(jsonPath("$.data.status").value("PENDING"))
			.andExpect(jsonPath("$.data.requestNote").doesNotExist());
		assertThat(memberRow(user)).containsEntry("connection_status", "JOIN_APPROVAL_PENDING")
			.containsEntry("ended_at", null);
	}

	@Test
	void 이미_대기_중이면_새로_만들지_않고_기존_요청을_돌려준다() throws Exception {
		UUID user = createUser("pending");
		UUID existing = requestToJoin(user, false);

		rerequest(user, "다시 눌렀어요")
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.requestId").value(existing.toString()))
			.andExpect(jsonPath("$.data.requestNote").doesNotExist());
		assertThat(jdbc.queryForObject("SELECT count(*) FROM company_join_requests WHERE requester_user_id = ?",
			Integer.class, user)).isEqualTo(1);
	}

	@Test
	void 이력이_없거나_이미_연결됐거나_관리자가_없거나_기업이_없으면_재요청할_수_없다() throws Exception {
		rerequest(createUser("stranger"), null)
			.andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("COMPANY_ACCESS_DENIED"));

		UUID member = createUser("member");
		UUID memberRequest = requestToJoin(member, false);
		decide(adminId, memberRequest, "APPROVE", null, version(memberRequest)).andExpect(status().isOk());
		rerequest(member, null)
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.code").value("STATE_CONFLICT"));

		UUID cancelled = createUser("cancelled");
		cancel(cancelled, requestToJoin(cancelled, false)).andExpect(status().isOk());
		// 관리자가 연결을 끝내 관리자 없는 기업이 됐다(탈퇴·권한 회수 기능 대신 DB로 연결을 끝낸다)
		jdbc.update("UPDATE company_members SET ended_at = GREATEST(now(), created_at), end_reason = 'TEST' WHERE user_id = ?", adminId);
		rerequest(cancelled, null)
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.code").value("JOIN_APPROVAL_UNAVAILABLE"));

		as(cancelled, post(PATH, UUID.randomUUID())).andExpect(status().isNotFound());
	}

	@Test
	void 메모가_500자를_넘으면_422다() throws Exception {
		UUID user = createUser("cancelled");
		cancel(user, requestToJoin(user, false)).andExpect(status().isOk());

		rerequest(user, "가".repeat(501))
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
		assertThat(membershipQueryService.findCurrentMembership(user)).isEmpty();
	}

	// helpers

	private ResultActions rerequest(UUID userId, String message) throws Exception {
		String messageJson = message == null ? "null" : "\"" + message + "\"";
		return as(userId, post(PATH, companyId).contentType(MediaType.APPLICATION_JSON)
			.content("{\"message\":%s}".formatted(messageJson)));
	}

	private void approveDomain(String domain) {
		transactionTemplate.executeWithoutResult(status -> affiliationRequests.save(
			CompanyAffiliationRequest.autoApproved(companyId, adminId, new AutoVerification("01", domain,
				HomepageSource.FSC, true, "MATCHED", "{\"policyVersion\":\"test\"}", "test"), Instant.now())));
	}

	private ResultActions cancel(UUID userId, UUID requestId) throws Exception {
		return as(userId, delete(PATH + "/{requestId}", companyId, requestId));
	}

	private ResultActions as(UUID userId, MockHttpServletRequestBuilder request) throws Exception {
		return mockMvc.perform(request.header(DevAuthenticationFilter.HEADER, userId.toString()));
	}

	private ResultActions decide(UUID userId, UUID requestId, String decision, String reason, long version)
		throws Exception {
		String reasonJson = reason == null ? "null" : "\"" + reason + "\"";
		return as(userId, patch(PATH + "/{requestId}", companyId, requestId).contentType(MediaType.APPLICATION_JSON)
			.content("{\"decision\":\"%s\",\"reason\":%s,\"version\":%d}".formatted(decision, reasonJson, version)));
	}

	private static int statusOf(Callable<ResultActions> call) {
		try {
			return call.call().andReturn().getResponse().getStatus();
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	private long version(UUID requestId) {
		return jdbc.queryForObject("SELECT version FROM company_join_requests WHERE id = ?", Long.class, requestId);
	}

	private String requestStatus(UUID requestId) {
		return jdbc.queryForObject("SELECT request_status FROM company_join_requests WHERE id = ?", String.class,
			requestId);
	}

	private Map<String, Object> memberRow(UUID userId) {
		return jdbc.queryForMap("""
			SELECT company_role, connection_status, joined_at, ended_at FROM company_members
			WHERE user_id = ? ORDER BY id DESC LIMIT 1
			""", userId);
	}

	private UUID requestToJoin(UUID userId, boolean domainVerified) {
		return transactionTemplate.execute(status ->
			membershipCommands.requestToJoin(userId, companyId, domainVerified, Instant.now()).joinRequest().getId());
	}

	private UUID createUser(String prefix) {
		return users.save(User.signUp(prefix + "-" + UUID.randomUUID() + "@sai42.co.kr", "홍길동", "{bcrypt}not-used",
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

	// 권한 확인용 일반 회원은 승인 절차 없이 직접 넣는다.
	private void insertMember(UUID userId, UUID company) {
		jdbc.update("""
			INSERT INTO company_members (id, user_id, company_id, company_role, connection_status, domain_verified,
			                             joined_at)
			VALUES (?, ?, ?, 'MEMBER', 'CONNECTED', false, now())
			""", IdGenerator.newId(), userId, company);
	}
}

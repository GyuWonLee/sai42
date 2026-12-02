package a509.sai42.company.adminchange;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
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
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
 * 새 관리자의 관리자 변경 재확인: 보류 목록, 유지·삭제, 직접 삭제·수정 때 보류 자동 종료. 보류는 실제 이의제기 인정으로 만든다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class AdminChangeReviewApiTest {

	private static final String REVIEWS = "/api/v1/companies/{companyId}/admin-change-reviews";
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

	private UUID companyId;
	private UUID oldAdminId;
	private UUID newAdminId;
	private UUID keptItem;
	private UUID deletedItem;
	private UUID document;

	@BeforeEach
	void setUp() throws Exception {
		when(invalidations.invalidate(any())).thenAnswer(call ->
			new InvalidationResult(call.<AnalysisInvalidation>getArgument(0).invalidationId(), 1));
		companyId = createCompany();
		oldAdminId = createUser("old-admin");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.confirmFirstAdmin(oldAdminId, companyId, Instant.now()));
		newAdminId = createUser("claimant");
		jdbc.update("""
			INSERT INTO company_members (id, user_id, company_id, company_role, connection_status, domain_verified,
			                             joined_at)
			VALUES (?, ?, ?, 'MEMBER', 'CONNECTED', false, now())
			""", IdGenerator.newId(), newAdminId, companyId);
		keptItem = createItem(oldAdminId, 2025);
		deletedItem = createItem(oldAdminId, 2024);
		document = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_documents (id, company_id, uploaded_by_user_id, document_type, original_name,
			    uploaded_at, document_status)
			VALUES (?, ?, ?, 'OTHER', '옛 관리자.pdf', now(), 'UPLOADED')
			""", document, companyId, oldAdminId);
		acceptClaim();
	}

	@Test
	void 새_관리자는_보류를_보고_유지하면_판정에_돌아오고_지우면_실제로_지워진다() throws Exception {
		String list = as(newAdminId, get(REVIEWS, companyId)).andExpect(status().isOk())
			.andReturn().getResponse().getContentAsString();
		assertThat(JsonPath.<List<String>>read(list, "$.data.items[*].targetType"))
			.containsExactlyInAnyOrder("DOCUMENT", "PROFILE_ITEM", "PROFILE_ITEM");
		assertThat(JsonPath.<List<String>>read(list, "$.data.items[*].previousAuthorName")).containsOnly("홍길동");
		as(oldAdminId, get(REVIEWS, companyId)).andExpect(status().isForbidden());

		decide(review(keptItem), "KEEP").andExpect(status().isOk())
			.andExpect(jsonPath("$.data.status").value("KEPT"))
			.andExpect(jsonPath("$.data.decidedByName").value("홍길동"));
		assertThat(supplements.findActive(companyId)).extracting(SupplementRepository.ActiveSupplement::itemId)
			.contains(keptItem).doesNotContain(deletedItem);
		assertThat(jdbc.queryForObject("""
			SELECT change_reason FROM company_profile_revisions
			WHERE company_id = ? AND data_basis = 'COMPANY_SHARED' ORDER BY revision_no DESC LIMIT 1
			""", String.class, companyId)).isEqualTo("ADMIN_CHANGE_REVIEW");

		decide(review(deletedItem), "DELETE").andExpect(status().isOk())
			.andExpect(jsonPath("$.data.status").value("DELETED"));
		assertThat(latestItemStatus(deletedItem)).isEqualTo("DELETED");
		decide(review(document), "DELETE").andExpect(status().isOk())
			.andExpect(jsonPath("$.data.status").value("DELETED"));
		assertThat(jdbc.queryForObject("SELECT document_status FROM company_documents WHERE id = ?", String.class,
			document)).isEqualTo("DELETED");
		assertThat(statusOf(document)).isEqualTo("DELETED");
		as(newAdminId, get(REVIEWS, companyId)).andExpect(jsonPath("$.data.items.length()").value(0));
	}

	@Test
	void 이미_정했거나_version이_다르거나_없는_보류는_처리하지_않는다() throws Exception {
		UUID reviewId = review(keptItem);
		long version = version(reviewId);
		as(newAdminId, patch(REVIEWS + "/{id}", companyId, reviewId).contentType(MediaType.APPLICATION_JSON)
			.content("{\"decision\":\"KEEP\",\"version\":" + (version + 3) + "}"))
			.andExpect(status().isPreconditionFailed());
		decide(reviewId, "KEEP").andExpect(status().isOk());
		as(newAdminId, patch(REVIEWS + "/{id}", companyId, reviewId).contentType(MediaType.APPLICATION_JSON)
			.content("{\"decision\":\"DELETE\",\"version\":" + version(reviewId) + "}"))
			.andExpect(status().isConflict());
		as(newAdminId, patch(REVIEWS + "/{id}", companyId, UUID.randomUUID()).contentType(MediaType.APPLICATION_JSON)
			.content("{\"decision\":\"KEEP\",\"version\":0}")).andExpect(status().isNotFound());
	}

	@Test
	void 문서를_유지하면_묶인_항목도_함께_유지되고_묶인_항목은_따로_정할_수_없다() throws Exception {
		// 문서에서 나온 항목처럼 묶는다(실제 묶음은 문서 값 확인으로 생긴다)
		UUID parent = review(document);
		jdbc.update("""
			UPDATE company_admin_change_reviews SET parent_review_id = ? WHERE company_id = ? AND target_id = ?
			""", parent, companyId, deletedItem);
		UUID child = review(deletedItem);
		as(newAdminId, get(REVIEWS, companyId))
			.andExpect(jsonPath("$.data.items[?(@.targetType == 'DOCUMENT')].linkedItems[0].itemId")
				.value(deletedItem.toString()));
		as(newAdminId, patch(REVIEWS + "/{id}", companyId, child).contentType(MediaType.APPLICATION_JSON)
			.content("{\"decision\":\"KEEP\",\"version\":" + version(child) + "}"))
			.andExpect(status().isConflict());

		decide(parent, "KEEP").andExpect(status().isOk())
			.andExpect(jsonPath("$.data.linkedItems[0].status").value("KEPT"));
		assertThat(statusOf(deletedItem)).isEqualTo("KEPT");
	}

	@Test
	void 직접_지우면_보류가_닫히고_다른_회원이_고치면_유지로_본다() throws Exception {
		// 새 관리자가 6.11로 고침 → 다시 확인한 것으로 보고 유지
		as(newAdminId, patch(ITEMS + "/{id}", companyId, keptItem).contentType(MediaType.APPLICATION_JSON).content("""
			{"itemVersion":1,"value":{"amount":2000000000,"currency":"KRW"}}
			""")).andExpect(status().isOk());
		assertThat(statusOf(keptItem)).isEqualTo("KEPT");
		// 옛 관리자(이제 일반 회원)가 고친 것은 그대로 보류
		as(oldAdminId, patch(ITEMS + "/{id}", companyId, deletedItem).contentType(MediaType.APPLICATION_JSON)
			.content("{\"itemVersion\":1,\"value\":{\"amount\":100,\"currency\":\"KRW\"}}"))
			.andExpect(status().isOk());
		assertThat(statusOf(deletedItem)).isEqualTo("PENDING");
		// 6.11·6.12B로 직접 지우면 닫힌다
		as(newAdminId, delete(ITEMS + "/{id}", companyId, deletedItem).param("itemVersion", "2"))
			.andExpect(status().isOk());
		assertThat(statusOf(deletedItem)).isEqualTo("DELETED");
		as(newAdminId, delete("/api/v1/companies/{companyId}/documents/{id}", companyId, document))
			.andExpect(status().isOk());
		assertThat(statusOf(document)).isEqualTo("DELETED");
	}

	@Test
	void 잠금을_기다리는_사이_관리자가_바뀌면_유지하지_않는다() throws Exception {
		UUID reviewId = review(keptItem);
		long version = version(reviewId);
		ResultActions result = whileCompanyLocked(() -> decideAt(reviewId, "KEEP", version),
			() -> jdbc.update("UPDATE company_members SET company_role = 'MEMBER' WHERE user_id = ? AND company_id = ?",
				newAdminId, companyId));
		result.andExpect(status().isForbidden());
		assertThat(statusOf(keptItem)).isEqualTo("PENDING");
	}

	@Test
	void 같은_version의_유지가_먼저_끝나면_기다리던_삭제는_자료를_지우지_않는다() throws Exception {
		UUID reviewId = review(deletedItem);
		long version = version(reviewId);
		ResultActions result = whileCompanyLocked(() -> decideAt(reviewId, "DELETE", version),
			() -> jdbc.update("""
				UPDATE company_admin_change_reviews
				SET status = 'KEPT', decided_by_user_id = ?, decided_at = now(), version = version + 1 WHERE id = ?
				""", newAdminId, reviewId));
		result.andExpect(status().isConflict());
		assertThat(statusOf(deletedItem)).isEqualTo("KEPT");
		assertThat(latestItemStatus(deletedItem)).isEqualTo("ACTIVE");
	}

	// 다른 트랜잭션이 기업 행을 잠근 채 요청을 보내고, 요청이 잠금을 기다리기 시작하면 change를 커밋해 잠금을 푼다
	private ResultActions whileCompanyLocked(Callable<ResultActions> request, Runnable change) throws Exception {
		CountDownLatch locked = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		ExecutorService executor = Executors.newFixedThreadPool(2);
		try {
			Future<?> holder = executor.submit(() -> transactionTemplate.executeWithoutResult(status -> {
				jdbc.queryForObject("SELECT id FROM companies WHERE id = ? FOR UPDATE", UUID.class, companyId);
				locked.countDown();
				await(release);
				change.run();
			}));
			assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
			Future<ResultActions> pending = executor.submit(request);
			waitUntilLockWaiting();
			release.countDown();
			holder.get(10, TimeUnit.SECONDS);
			return pending.get(30, TimeUnit.SECONDS);
		} finally {
			release.countDown();
			executor.shutdownNow();
		}
	}

	// 요청이 기업 행 잠금을 기다리는 상태가 될 때까지(최대 10초)
	private void waitUntilLockWaiting() throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (System.nanoTime() < deadline) {
			Integer waiting = jdbc.queryForObject("SELECT count(*) FROM pg_locks WHERE NOT granted", Integer.class);
			if (waiting != null && waiting > 0) {
				return;
			}
			Thread.sleep(20);
		}
		throw new AssertionError("요청이 기업 잠금을 기다리지 않았습니다.");
	}

	private static void await(CountDownLatch latch) {
		try {
			assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(e);
		}
	}

	private ResultActions decideAt(UUID reviewId, String decision, long version) throws Exception {
		return as(newAdminId, patch(REVIEWS + "/{id}", companyId, reviewId).contentType(MediaType.APPLICATION_JSON)
			.content("{\"decision\":\"" + decision + "\",\"version\":" + version + "}"));
	}

	private ResultActions decide(UUID reviewId, String decision) throws Exception {
		return as(newAdminId, patch(REVIEWS + "/{id}", companyId, reviewId).contentType(MediaType.APPLICATION_JSON)
			.content("{\"decision\":\"" + decision + "\",\"version\":" + version(reviewId) + "}"));
	}

	private UUID review(UUID targetId) {
		return jdbc.queryForObject("SELECT id FROM company_admin_change_reviews WHERE company_id = ? AND target_id = ?",
			UUID.class, companyId, targetId);
	}

	private long version(UUID reviewId) {
		return jdbc.queryForObject("SELECT version FROM company_admin_change_reviews WHERE id = ?", Long.class,
			reviewId);
	}

	private String statusOf(UUID targetId) {
		return jdbc.queryForObject(
			"SELECT status FROM company_admin_change_reviews WHERE company_id = ? AND target_id = ?", String.class,
			companyId, targetId);
	}

	private String latestItemStatus(UUID itemId) {
		return jdbc.queryForObject("""
			SELECT item_status FROM user_supplements WHERE company_id = ? AND item_id = ?
			ORDER BY item_version DESC LIMIT 1
			""", String.class, companyId, itemId);
	}

	// 신청 → 서류 제출 → 운영자 인정(옛 관리자는 일반 회원으로)
	private void acceptClaim() throws Exception {
		UUID operatorId = createUser("operator");
		jdbc.update("UPDATE users SET service_role = 'OPERATOR' WHERE id = ?", operatorId);
		String body = as(newAdminId, post("/api/v1/companies/{id}/admin-claims", companyId)
				.contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"실제 직원입니다.\"}"))
			.andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
		UUID claimId = UUID.fromString(JsonPath.read(body, "$.data.verificationId"));
		mockMvc.perform(multipart("/api/v1/affiliation-verifications/{id}/documents", claimId)
				.file(new MockMultipartFile("businessLicense", "a.pdf", "application/pdf",
					("%PDF-1.7 " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8)))
				.file(new MockMultipartFile("employmentEvidence", "b.pdf", "application/pdf",
					("%PDF-1.7 " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8)))
				.header(DevAuthenticationFilter.HEADER, newAdminId.toString())
				.header("Idempotency-Key", "key-" + UUID.randomUUID()))
			.andExpect(status().isAccepted());
		Map<String, Object> request = jdbc.queryForMap("SELECT version FROM company_affiliation_requests WHERE id = ?",
			claimId);
		as(operatorId, patch("/api/v1/operator/admin-claims/{id}", claimId).contentType(MediaType.APPLICATION_JSON)
			.content("""
				{"decision":"ACCEPT","reason":"확인했습니다.","previousAdminAction":"KEEP_AS_MEMBER","version":%s}
				""".formatted(request.get("version")))).andExpect(status().isOk());
	}

	private UUID createItem(UUID author, int fiscalYear) throws Exception {
		String body = as(author, post(ITEMS, companyId).contentType(MediaType.APPLICATION_JSON).content("""
			{"field": "annualRevenue", "scope": {"fiscalYear": %d, "consolidation": "OFS"},
			 "value": {"amount": 1500000000, "currency": "KRW"}}
			""".formatted(fiscalYear))).andExpect(status().isCreated()).andReturn().getResponse()
			.getContentAsString();
		return UUID.fromString(JsonPath.read(body, "$.data.itemId"));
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

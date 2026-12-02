package a509.sai42.user.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.logging.RequestIdContext;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 알림 메일 수신 동의(API 6.22 emailConsent, NTF-001). 동의 이력(145)에 EMAIL_NOTIFICATION 버전으로 남고, 마지막 이력이
 * AGREED면 동의다(철회할 때까지 유효). 약관 버전은 고치거나 지울 수 없어 테스트마다 시작이 가장 늦은 새 버전을 넣는다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class EmailConsentApiTest {

	private static final String PATH = NotificationPreferenceController.PATH;
	private static final String CONSENT = PATH + "/email-consent";

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate tx;

	private UUID userId;
	private UUID current;

	@BeforeEach
	void setUp() {
		userId = users.save(User.signUp("consent-" + UUID.randomUUID() + "@sai42.co.kr", "회원", "{bcrypt}not-used",
			Instant.now())).getId();
		current = insertPolicy("0 seconds");
	}

	@Test
	void 처음에는_미동의이고_동의하면_한_번만_기록되며_철회하면_미동의가_된다() throws Exception {
		as(get(PATH)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.emailConsent.agreed").value(false))
			.andExpect(jsonPath("$.data.emailConsent.decidedAt").doesNotExist())
			.andExpect(jsonPath("$.data.emailConsent.currentPolicyDocumentVersionId").value(current.toString()));

		consent(true, current).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.agreed").value(true))
			.andExpect(jsonPath("$.data.agreedPolicyDocumentVersionId").value(current.toString()))
			.andExpect(jsonPath("$.data.decidedAt").isString());
		consent(true, current).andExpect(status().isOk()).andExpect(jsonPath("$.data.agreed").value(true));
		assertThat(events()).containsExactly(Map.of("decision", "AGREED", "event_sequence", 1L));
		as(get(PATH)).andExpect(jsonPath("$.data.emailConsent.agreed").value(true));

		consent(false, null).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.agreed").value(false))
			.andExpect(jsonPath("$.data.agreedPolicyDocumentVersionId").doesNotExist());
		consent(false, null).andExpect(status().isOk()).andExpect(jsonPath("$.data.agreed").value(false));
		assertThat(events()).containsExactly(Map.of("decision", "AGREED", "event_sequence", 1L),
			Map.of("decision", "WITHDRAWN", "event_sequence", 2L));
		// 철회는 마지막으로 동의한 버전으로 남는다
		assertThat(jdbc.queryForObject("""
			SELECT policy_document_version_id FROM user_consent_events WHERE user_id = ? AND decision = 'WITHDRAWN'
			""", UUID.class, userId)).isEqualTo(current);
	}

	@Test
	void 같은_X_Request_Id로_동의한_뒤_철회해도_둘_다_기록된다() throws Exception {
		// X-Request-Id는 클라이언트가 보낸 형식 맞는 값을 그대로 쓴다(추적용). 이력 중복 방지에 쓰지 않는다
		String requestId = RequestIdContext.newRequestId();
		as(put(CONSENT).header(RequestIdContext.HEADER, requestId).contentType(MediaType.APPLICATION_JSON)
			.content("{\"agreed\":true,\"policyDocumentVersionId\":\"" + current + "\"}")).andExpect(status().isOk());
		as(put(CONSENT).header(RequestIdContext.HEADER, requestId).contentType(MediaType.APPLICATION_JSON)
			.content("{\"agreed\":false}")).andExpect(status().isOk()).andExpect(jsonPath("$.data.agreed").value(false));

		assertThat(jdbc.queryForList("""
			SELECT decision, request_id FROM user_consent_events WHERE user_id = ? ORDER BY event_sequence
			""", userId)).containsExactly(Map.of("decision", "AGREED", "request_id", requestId),
			Map.of("decision", "WITHDRAWN", "request_id", requestId));
	}

	@Test
	void 새_버전이_나와도_철회할_때까지_동의가_유지된다() throws Exception {
		consent(true, current).andExpect(status().isOk());
		UUID newer = insertPolicy("0 seconds");

		as(get(PATH)).andExpect(jsonPath("$.data.emailConsent.agreed").value(true))
			.andExpect(jsonPath("$.data.emailConsent.agreedPolicyDocumentVersionId").value(current.toString()))
			.andExpect(jsonPath("$.data.emailConsent.currentPolicyDocumentVersionId").value(newer.toString()));
	}

	@Test
	void 지금_적용_중이_아닌_버전이나_버전_없이_동의하면_422이고_기록하지_않는다() throws Exception {
		UUID older = current;
		current = insertPolicy("0 seconds");

		consent(true, older).andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("POLICY_VERSION_OUTDATED"));
		consent(true, UUID.randomUUID()).andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("POLICY_VERSION_OUTDATED"));
		consent(true, null).andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
			.andExpect(jsonPath("$.error.fieldErrors[0].field").value("policyDocumentVersionId"));
		as(put(CONSENT).contentType(MediaType.APPLICATION_JSON).content("{}"))
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.fieldErrors[0].field").value("agreed"));
		assertThat(events()).isEmpty();
	}

	@Test
	void 이미_동의한_상태여도_버전이_없거나_지금_버전이_아니면_422다() throws Exception {
		consent(true, current).andExpect(status().isOk());
		UUID older = current;
		current = insertPolicy("0 seconds");

		consent(true, null).andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
			.andExpect(jsonPath("$.error.fieldErrors[0].field").value("policyDocumentVersionId"));
		consent(true, older).andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("POLICY_VERSION_OUTDATED"));
		// 지금 버전이면 같은 상태라 기록 없이 그대로
		consent(true, current).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.agreedPolicyDocumentVersionId").value(older.toString()));
		assertThat(events()).containsExactly(Map.of("decision", "AGREED", "event_sequence", 1L));
	}

	@Test
	void 잠금을_기다리는_사이_탈퇴가_커밋되면_401이고_기록하지_않는다() throws Exception {
		MockHttpServletResponse response = consentWhileLocked(() -> jdbc.update(
			"UPDATE users SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?", userId));

		assertThat(response.getStatus()).isEqualTo(401);
		assertThat(events()).isEmpty();
	}

	@Test
	void 잠금을_기다리는_사이_새_약관이_시행되면_옛_버전_동의는_422이고_기록하지_않는다() throws Exception {
		MockHttpServletResponse response = consentWhileLocked(() -> insertPolicy("0 seconds"));

		assertThat(response.getStatus()).isEqualTo(422);
		assertThat(response.getContentAsString()).contains("POLICY_VERSION_OUTDATED");
		assertThat(events()).isEmpty();
	}

	// 탈퇴처럼 계정 행을 먼저 잠근 채 지금 버전으로 동의를 보내고, 요청이 잠금을 기다리는 동안 whileWaiting을 한 뒤 커밋한다
	private MockHttpServletResponse consentWhileLocked(Runnable whileWaiting) {
		CompletableFuture<MockHttpServletResponse> waiting = tx.execute(s -> {
			jdbc.queryForObject("SELECT id FROM users WHERE id = ? FOR UPDATE", UUID.class, userId);
			UUID version = current;
			CompletableFuture<MockHttpServletResponse> request = CompletableFuture.supplyAsync(() -> {
				try {
					return consent(true, version).andReturn().getResponse();
				} catch (Exception e) {
					throw new IllegalStateException(e);
				}
			});
			awaitBlockedOnLock();
			whileWaiting.run();
			return request;
		});
		return waiting.join();
	}

	// 다른 연결이 이 트랜잭션이 쥔 계정 행 잠금을 기다릴 때까지(최대 10초).
	// 잠금을 쥔 트랜잭션 안에서 묻기 때문에 매번 pg_stat_clear_snapshot()을 부른다. PostgreSQL은 pg_stat_activity를 트랜잭션에서
	// 처음 읽을 때 한 번만 가져와 두므로, 요청이 잠금에 닿기 전에 처음 물으면 그 뒤로 계속 대기자가 없는 것으로 보였다(간헐 실패 원인,
	// 2026-11-13 PostgreSQL 16에서 확인). 함께 쓰는 시험 DB라 다른 연결의 잠금 대기를 세지 않도록 이 세션이 막은 연결만 센다.
	private void awaitBlockedOnLock() {
		long deadline = System.currentTimeMillis() + 10_000;
		while (System.currentTimeMillis() < deadline) {
			jdbc.execute("SELECT pg_stat_clear_snapshot()");
			Integer blocked = jdbc.queryForObject("""
				SELECT count(*) FROM pg_stat_activity
				WHERE pg_backend_pid() = ANY(pg_blocking_pids(pid))
				""", Integer.class);
			if (blocked != null && blocked > 0) {
				return;
			}
			try {
				Thread.sleep(50);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException(e);
			}
		}
		throw new IllegalStateException("동의 요청이 계정 행 잠금을 기다리지 않았습니다.");
	}

	@Test
	void 동시에_두_번_동의해도_한_번만_기록된다() throws Exception {
		List<CompletableFuture<Integer>> requests = List.of(1, 2).stream()
			.map(i -> CompletableFuture.supplyAsync(() -> {
				try {
					return consent(true, current).andReturn().getResponse().getStatus();
				} catch (Exception e) {
					throw new IllegalStateException(e);
				}
			})).toList();

		assertThat(requests.stream().map(CompletableFuture::join)).containsExactly(200, 200);
		assertThat(events()).containsExactly(Map.of("decision", "AGREED", "event_sequence", 1L));
	}

	@Test
	void 가입_때_남긴_알림_메일_동의도_설정_조회에_보인다() throws Exception {
		// 가입(6.2)은 동의한 버전마다 AGREED를 남긴다(PolicyConsentApiTest). 그 이력을 같은 판단으로 읽는다
		jdbc.update("""
			INSERT INTO user_consent_events (id, user_id, policy_document_version_id, decision, occurred_at, request_id,
			                                 event_sequence)
			VALUES (?, ?, ?, 'AGREED', now(), 'req-signup', 1)
			""", IdGenerator.newId(), userId, current);

		as(get(PATH)).andExpect(jsonPath("$.data.emailConsent.agreed").value(true));
	}

	@Test
	void 서비스_운영자는_403이고_탈퇴_계정은_401이다() throws Exception {
		jdbc.update("UPDATE users SET service_role = 'OPERATOR' WHERE id = ?", userId);
		consent(true, current).andExpect(status().isForbidden());
		UUID withdrawn = users.save(User.signUp("gone-" + UUID.randomUUID() + "@sai42.co.kr", "회원",
			"{bcrypt}not-used", Instant.now())).getId();
		jdbc.update("UPDATE users SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?", withdrawn);
		mockMvc.perform(put(CONSENT).header(DevAuthenticationFilter.HEADER, withdrawn.toString())
				.contentType(MediaType.APPLICATION_JSON).content("{\"agreed\":false}"))
			.andExpect(status().isUnauthorized());
		assertThat(events()).isEmpty();
	}

	private ResultActions consent(boolean agreed, UUID versionId) throws Exception {
		String body = versionId == null ? "{\"agreed\":" + agreed + "}"
			: "{\"agreed\":" + agreed + ",\"policyDocumentVersionId\":\"" + versionId + "\"}";
		return as(put(CONSENT).contentType(MediaType.APPLICATION_JSON).content(body));
	}

	private ResultActions as(MockHttpServletRequestBuilder request) throws Exception {
		return mockMvc.perform(request.header(DevAuthenticationFilter.HEADER, userId.toString()));
	}

	private List<Map<String, Object>> events() {
		return jdbc.queryForList("""
			SELECT decision, event_sequence FROM user_consent_events WHERE user_id = ? ORDER BY event_sequence
			""", userId);
	}

	// 시작 시각 = DB 지금 - startsAgo. 0초면 지금까지 넣은 것 중 가장 늦게 시작한다(지금 적용 중)
	// 시작 시각은 DB 시각 기준이고 "지금 버전" 판단은 앱 시계라, 컨테이너 시계가 조금 앞서면 방금 넣은 버전이 아직 시작 전이 된다.
	// 1분 일찍 시작하게 해 시계 차이를 흡수한다(넣은 순서대로 늦게 시작하는 것은 그대로)
	private UUID insertPolicy(String startsAgo) {
		UUID id = IdGenerator.newId();
		String content = "# 알림 메일 수신 안내 " + id;
		jdbc.update("""
			INSERT INTO policy_document_versions (id, policy_type, version, title, content, content_hash, is_required,
			                                      effective_at)
			VALUES (?, 'EMAIL_NOTIFICATION', ?, '알림 메일 수신', ?, encode(sha256(convert_to(?, 'UTF8')), 'hex'), false,
			        clock_timestamp() - interval '1 minute' - CAST(? AS interval))
			""", id, "test-" + id, content, content, startsAgo);
		return id;
	}
}

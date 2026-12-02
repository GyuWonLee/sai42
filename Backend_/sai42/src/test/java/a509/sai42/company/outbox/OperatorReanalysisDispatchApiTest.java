package a509.sai42.company.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.outbox.OutboxDelivery;
import a509.sai42.common.outbox.OutboxSupport;
import a509.sai42.common.outbox.ReanalysisRequestGateway;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.CompanyRepository;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;
import tools.jackson.databind.json.JsonMapper;

/**
 * 운영자 재분석 요청(138) 목록·다시 보내기.
 */
@IntegrationTest
@AutoConfigureMockMvc
class OperatorReanalysisDispatchApiTest {

	private static final String PATH = OperatorReanalysisDispatchController.PATH;

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	@Autowired
	CompanyRepository companies;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate transactionTemplate;

	@Autowired
	OutboxSupport support;

	@Autowired
	JsonMapper jsonMapper;

	private UUID companyId;
	private UUID operatorId;

	@BeforeEach
	void setUp() {
		companyId = createCompany();
		operatorId = createUser();
		jdbc.update("UPDATE users SET service_role = 'OPERATOR' WHERE id = ?", operatorId);
	}

	@Test
	void 목록은_최신순이고_상태_기업으로_거르며_커서로_다음_쪽을_읽고_준비_안_됨을_표시한다() throws Exception {
		UUID failed = insert("FAILED", 8, "IllegalStateException: down", "3 hours");
		UUID waiting = insert("QUEUED", 0, "NOT_READY PROFILE_NOT_FINALIZED: behind", "2 hours");
		UUID retrying = insert("QUEUED", 2, "IllegalStateException: timeout", "1 hour");
		insert(createCompany(), "FAILED", 8, "IllegalStateException: other", "10 minutes");

		String firstPage = as(operatorId, get(PATH).param("companyId", companyId.toString()).param("size", "2"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.items.length()").value(2))
			.andExpect(jsonPath("$.data.items[0].dispatchRequestId").value(retrying.toString()))
			.andExpect(jsonPath("$.data.items[0].notReady").value(false))
			.andExpect(jsonPath("$.data.items[1].dispatchRequestId").value(waiting.toString()))
			.andExpect(jsonPath("$.data.items[1].notReady").value(true))
			.andExpect(jsonPath("$.data.items[1].companyName").value("테스트"))
			.andExpect(jsonPath("$.data.hasNext").value(true))
			.andReturn().getResponse().getContentAsString();
		String cursor = jsonMapper.readTree(firstPage).path("data").path("nextCursor").asString();
		as(operatorId, get(PATH).param("companyId", companyId.toString()).param("size", "2").param("cursor", cursor))
			.andExpect(jsonPath("$.data.items.length()").value(1))
			.andExpect(jsonPath("$.data.items[0].dispatchRequestId").value(failed.toString()))
			.andExpect(jsonPath("$.data.items[0].lastError").value("IllegalStateException: down"))
			.andExpect(jsonPath("$.data.hasNext").value(false));
		as(operatorId, get(PATH).param("companyId", companyId.toString()).param("status", "FAILED"))
			.andExpect(jsonPath("$.data.items.length()").value(1))
			.andExpect(jsonPath("$.data.items[0].dispatchRequestId").value(failed.toString()));
		as(operatorId, get(PATH).param("status", "DONE")).andExpect(status().isBadRequest());
	}

	@Test
	void FAILED를_다시_보내면_시도_횟수_0으로_대기하고_감사가_남고_발송기가_다시_보낸다() throws Exception {
		UUID failed = insert("FAILED", 8, "IllegalStateException: down", "1 hour");

		as(operatorId, post(PATH + "/{id}/requeues", failed))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.deliveryStatus").value("QUEUED"))
			.andExpect(jsonPath("$.data.attemptCount").value(0))
			.andExpect(jsonPath("$.data.lastError").value("IllegalStateException: down"))
			.andExpect(jsonPath("$.data.nextRetryAt").doesNotExist());

		Map<String, Object> audit = jdbc.queryForMap("""
			SELECT operator_user_id, company_id, target_type, action_type, before_state_json::text AS before_state,
			       after_state_json::text AS after_state
			FROM operator_audit_logs WHERE target_id = ?
			""", failed);
		assertThat(audit.get("operator_user_id")).isEqualTo(operatorId);
		assertThat(audit.get("company_id")).isEqualTo(companyId);
		assertThat(audit.get("target_type")).isEqualTo(OperatorReanalysisDispatchService.TARGET_TYPE);
		assertThat(audit.get("action_type")).isEqualTo(OperatorReanalysisDispatchService.REQUEUED);
		assertThat(jsonMapper.readTree((String) audit.get("before_state")).path("attemptCount").asInt()).isEqualTo(8);
		assertThat(jsonMapper.readTree((String) audit.get("after_state")).path("deliveryStatus").asString())
			.isEqualTo("QUEUED");

		// 다른 테스트가 남긴 대기 행이 이번 선점에 끼지 않게 미룬다
		jdbc.update("""
			UPDATE company_outbox_events SET next_retry_at = now() + interval '1 day'
			WHERE delivery_status = 'QUEUED' AND id <> ?
			""", failed);
		UUID jobId = UUID.randomUUID();
		ReanalysisRequestGateway gateway = (request, originalJson) -> new OutboxDelivery(jobId, "CREATED");
		CompanyOutboxDispatcher dispatcher = new CompanyOutboxDispatcher(support,
			new StaticListableBeanFactory(Map.of("gateway", gateway)).getBeanProvider(ReanalysisRequestGateway.class),
			jsonMapper);
		dispatcher.dispatchBatch();
		assertThat(jdbc.queryForObject("SELECT delivery_status FROM company_outbox_events WHERE id = ?", String.class,
			failed)).isEqualTo("DELIVERED");
	}

	@Test
	void FAILED가_아니면_409_없으면_404_운영자가_아니면_403과_거부_감사() throws Exception {
		UUID queued = insert("QUEUED", 1, "IllegalStateException: timeout", "1 hour");

		as(operatorId, post(PATH + "/{id}/requeues", queued)).andExpect(status().isConflict());
		assertThat(jdbc.queryForObject("SELECT attempt_count FROM company_outbox_events WHERE id = ?", Integer.class,
			queued)).isEqualTo(1);
		as(operatorId, post(PATH + "/{id}/requeues", UUID.randomUUID())).andExpect(status().isNotFound());
		assertThat(jdbc.queryForObject("SELECT count(*) FROM operator_audit_logs WHERE target_id = ?", Long.class,
			queued)).isZero();

		UUID member = createUser();
		UUID failed = insert("FAILED", 8, "IllegalStateException: down", "1 hour");
		as(member, get(PATH)).andExpect(status().isForbidden());
		as(member, post(PATH + "/{id}/requeues", failed)).andExpect(status().isForbidden());
		assertThat(jdbc.queryForObject("SELECT delivery_status FROM company_outbox_events WHERE id = ?", String.class,
			failed)).isEqualTo("FAILED");
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM operator_audit_logs
			WHERE operator_user_id = ? AND target_id = ? AND action_type = 'OPERATOR_ACCESS_DENIED'
			""", Long.class, member, failed)).isEqualTo(1);
	}

	// 상태별 요청 한 행. age만큼 전에 만든 것으로 둔다(최신순 확인용)
	private UUID insert(String deliveryStatus, int attemptCount, String lastError, String age) {
		return insert(companyId, deliveryStatus, attemptCount, lastError, age);
	}

	private UUID insert(UUID company, String deliveryStatus, int attemptCount, String lastError, String age) {
		UUID id = IdGenerator.newId();
		String payload = """
			{"dispatchRequestId":"%1$s","companyId":"%2$s","dataBasis":"COMPANY_SHARED",
			 "trigger":"COMPANY_PROFILE_CHANGED","changeType":"MODIFIED",
			 "changedResource":{"type":"COMPANY_PROFILE","id":"%3$s","version":3},
			 "sourceVersions":{"companyProfileVersion":3,"noticeVersionId":null,"noticeVersionNo":null},
			 "affectedNoticeIds":[],"requestedAt":"2026-11-01T09:00:00Z"}
			""".formatted(id, company, UUID.randomUUID());
		jdbc.update("""
			INSERT INTO company_outbox_events (id, producer, event_type, aggregate_type, aggregate_id, company_id,
			    data_basis, trigger_type, change_type, source_profile_version, payload_json, occurred_at, created_at,
			    delivery_status, attempt_count, last_error)
			VALUES (?, 'BE1', 'company.profile.changed.v1', 'COMPANY_PROFILE', ?, ?, 'COMPANY_SHARED',
			        'COMPANY_PROFILE_CHANGED', 'MODIFIED', 3, CAST(? AS jsonb), now() - CAST(? AS interval),
			        now() - CAST(? AS interval), ?, ?, ?)
			""", id, UUID.randomUUID(), company, payload, age, age, deliveryStatus, attemptCount, lastError);
		return id;
	}

	private ResultActions as(UUID user, MockHttpServletRequestBuilder request) throws Exception {
		return mockMvc.perform(request.header(DevAuthenticationFilter.HEADER, user.toString()));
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
}

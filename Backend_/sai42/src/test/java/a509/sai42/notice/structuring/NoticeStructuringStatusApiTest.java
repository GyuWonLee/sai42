package a509.sai42.notice.structuring;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/** 운영자용 구조화 현황 조회: 운영자만, 기간 검사, 일시 장애 시도·실패 사유 집계. */
@IntegrationTest
@AutoConfigureMockMvc
class NoticeStructuringStatusApiTest {

	private static final Instant T = Instant.parse("2026-11-05T01:00:00Z");

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	NoticeResultSetStore attempts;

	@Test
	void 운영자는_보류_사유와_기간_안의_시도_결과_실패_사유_호출_집계를_본다() throws Exception {
		UUID operator = user();
		jdbc.update("UPDATE users SET service_role = 'OPERATOR' WHERE id = ?", operator);
		UUID revision = revision();
		var transient1 = attempts.startAttempt(revision, "structuring/v2", List.of(), Instant.now());
		attempts.finishAttempt(transient1.runId(), "FAILED", Instant.now(), "AI_POSTPROCESS_UNAVAILABLE:TRANSPORT_ERROR", null);
		var rejected = attempts.startAttempt(revision, "structuring/v2", List.of(), Instant.now());
		attempts.finishAttempt(rejected.runId(), "FAILED", Instant.now(), "AI_POSTPROCESS_ERROR:REQUEST_INVALID", null);

		mockMvc.perform(get(NoticeStructuringStatusController.PATH).param("hours", "1")
				.header(DevAuthenticationFilter.HEADER, operator.toString()))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.readiness.executorEnabled").value(false))
			.andExpect(jsonPath("$.data.readiness.ledgerWritable").value(true))
			.andExpect(jsonPath("$.data.holds").isMap())
			.andExpect(jsonPath("$.data.window.uncountedAttempts").value(Matchers.greaterThanOrEqualTo(1)))
			.andExpect(jsonPath("$.data.window.attempts[?(@.key == 'FAILED')].count").value(
				Matchers.hasItem(Matchers.greaterThanOrEqualTo(2))))
			.andExpect(jsonPath("$.data.window.failureReasons[*].key").value(
				Matchers.hasItems("AI_POSTPROCESS_UNAVAILABLE", "AI_POSTPROCESS_ERROR")))
			.andExpect(jsonPath("$.data.window.calls.paidModels").isNumber())
			.andExpect(jsonPath("$.data.window.adoptedVersions").isNumber());
	}

	@Test
	void 운영자가_아니면_막고_기간이_범위_밖이면_거절한다() throws Exception {
		UUID member = user();
		mockMvc.perform(get(NoticeStructuringStatusController.PATH).header(DevAuthenticationFilter.HEADER, member.toString()))
			.andExpect(status().isForbidden());

		UUID operator = user();
		jdbc.update("UPDATE users SET service_role = 'OPERATOR' WHERE id = ?", operator);
		mockMvc.perform(get(NoticeStructuringStatusController.PATH).param("hours", "0")
				.header(DevAuthenticationFilter.HEADER, operator.toString()))
			.andExpect(status().isUnprocessableContent());
		mockMvc.perform(get(NoticeStructuringStatusController.PATH).param("hours", "721")
				.header(DevAuthenticationFilter.HEADER, operator.toString()))
			.andExpect(status().isUnprocessableContent());
	}

	private UUID user() {
		return users.save(User.signUp("status-" + UUID.randomUUID() + "@sai42.co.kr", "회원", "{bcrypt}not-used",
			Instant.now())).getId();
	}

	private UUID revision() {
		UUID opportunity = IdGenerator.newId();
		String key = "R26ST" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", opportunity, key, Timestamp.from(T), Timestamp.from(T), key);
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    schema_version, structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
			    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status, finalized_at)
			VALUES (?, ?, 1, '000', '현황 시험', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', 'FINALIZED', ?)
			""", id, opportunity, "in-" + id, "cn-" + id, Timestamp.from(T));
		return id;
	}
}

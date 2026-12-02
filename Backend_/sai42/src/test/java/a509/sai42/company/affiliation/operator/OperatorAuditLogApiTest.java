package a509.sai42.company.affiliation.operator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.jayway.jsonpath.JsonPath;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 운영 감사 이력 조회. 다른 테스트 기록과 섞이지 않게 이 테스트에서 만든 대상 ID·운영자로 거른다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class OperatorAuditLogApiTest {

	private static final String PATH = "/api/v1/operator/audit-logs";

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	@Autowired
	JdbcTemplate jdbc;

	private UUID operatorId;
	private UUID otherOperatorId;
	private UUID targetId;
	private Instant base;

	@BeforeEach
	void setUp() {
		operatorId = createOperator("감사운영자");
		otherOperatorId = createOperator("다른운영자");
		targetId = UUID.randomUUID();
		base = Instant.now().minus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MICROS);
		insert(operatorId, "AFFILIATION_VIEWED", base, null, null);
		insert(otherOperatorId, "AFFILIATION_REJECTED", base.plusSeconds(60), "{\"status\":\"OPERATOR_REVIEW_PENDING\"}",
			"{\"status\":\"REJECTED\"}");
		insert(operatorId, "AFFILIATION_DOCUMENT_VIEWED", base.plusSeconds(120), null, null);
	}

	@Test
	void 대상의_처리_이력을_최신순으로_나눠_보여_준다() throws Exception {
		String first = as(operatorId, get(PATH).param("targetType", "AFFILIATION_REQUEST")
				.param("targetId", targetId.toString()).param("size", "2"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.items.length()").value(2))
			.andExpect(jsonPath("$.data.items[0].actionType").value("AFFILIATION_DOCUMENT_VIEWED"))
			.andExpect(jsonPath("$.data.items[0].operator.name").value("감사운영자"))
			.andExpect(jsonPath("$.data.items[0].company").doesNotExist())
			.andExpect(jsonPath("$.data.items[1].actionType").value("AFFILIATION_REJECTED"))
			.andExpect(jsonPath("$.data.items[1].beforeState.status").value("OPERATOR_REVIEW_PENDING"))
			.andExpect(jsonPath("$.data.items[1].afterState.status").value("REJECTED"))
			.andExpect(jsonPath("$.data.items[1].reason").value("사유"))
			.andExpect(jsonPath("$.data.hasNext").value(true))
			.andReturn().getResponse().getContentAsString();

		as(operatorId, get(PATH).param("targetType", "AFFILIATION_REQUEST").param("targetId", targetId.toString())
				.param("size", "2").param("cursor", JsonPath.<String>read(first, "$.data.nextCursor")))
			.andExpect(jsonPath("$.data.items.length()").value(1))
			.andExpect(jsonPath("$.data.items[0].actionType").value("AFFILIATION_VIEWED"))
			.andExpect(jsonPath("$.data.hasNext").value(false));
	}

	@Test
	void 운영자_행위_종류_기간으로_거른다() throws Exception {
		as(operatorId, get(PATH).param("targetId", targetId.toString()).param("operatorId", otherOperatorId.toString()))
			.andExpect(jsonPath("$.data.items.length()").value(1))
			.andExpect(jsonPath("$.data.items[0].operator.name").value("다른운영자"));
		as(operatorId, get(PATH).param("targetId", targetId.toString()).param("actionType", "AFFILIATION_VIEWED"))
			.andExpect(jsonPath("$.data.items.length()").value(1));
		// from은 포함, to는 포함하지 않음
		as(operatorId, get(PATH).param("targetId", targetId.toString()).param("from", base.plusSeconds(60).toString())
				.param("to", base.plusSeconds(120).toString()))
			.andExpect(jsonPath("$.data.items.length()").value(1))
			.andExpect(jsonPath("$.data.items[0].actionType").value("AFFILIATION_REJECTED"));
	}

	@Test
	void 조회한_사실과_조건을_남기고_운영자가_아니면_403이다() throws Exception {
		as(operatorId, get(PATH).param("targetId", targetId.toString()).param("actionType", "AFFILIATION_VIEWED"))
			.andExpect(status().isOk());

		List<Map<String, Object>> viewed = jdbc.queryForList("""
			SELECT target_id, after_state_json->>'targetId' AS target, after_state_json->>'actionType' AS action,
			       after_state_json->>'operatorId' IS NOT NULL AS has_operator
			FROM operator_audit_logs WHERE operator_user_id = ? AND action_type = 'AUDIT_LOGS_VIEWED'
			""", operatorId);
		assertThat(viewed).singleElement().satisfies(row -> {
			assertThat(row.get("target_id")).isEqualTo(operatorId);
			assertThat(row.get("target")).isEqualTo(targetId.toString());
			assertThat(row.get("action")).isEqualTo("AFFILIATION_VIEWED");
			assertThat(row.get("has_operator")).isEqualTo(false);
		});

		UUID member = users.save(User.signUp("member-" + UUID.randomUUID() + "@sai42.co.kr", "회원", "{bcrypt}not-used",
			Instant.now())).getId();
		as(member, get(PATH)).andExpect(status().isForbidden());
		as(operatorId, get(PATH).param("cursor", "잘못된커서")).andExpect(status().isUnprocessableEntity());
	}

	@Test
	void 없는_기업으로_조회해도_조회_기록은_남고_기업_칸은_비운다() throws Exception {
		UUID missingCompany = UUID.randomUUID();
		as(operatorId, get(PATH).param("companyId", missingCompany.toString()))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.items.length()").value(0));

		Map<String, Object> viewed = jdbc.queryForMap("""
			SELECT company_id, after_state_json ->> 'companyId' AS requested
			FROM operator_audit_logs WHERE operator_user_id = ? AND action_type = 'AUDIT_LOGS_VIEWED'
			""", operatorId);
		assertThat(viewed.get("company_id")).isNull();
		assertThat(viewed.get("requested")).isEqualTo(missingCompany.toString());
	}

	private void insert(UUID operator, String action, Instant occurredAt, String before, String after) {
		jdbc.update("""
			INSERT INTO operator_audit_logs (id, operator_user_id, target_type, target_id, action_type, before_state_json,
			    after_state_json, reason, request_id, occurred_at)
			VALUES (?, ?, 'AFFILIATION_REQUEST', ?, ?, CAST(? AS jsonb), CAST(? AS jsonb), ?, 'req-test', ?)
			""", IdGenerator.newId(), operator, targetId, action, before, after, before == null ? null : "사유",
			Timestamp.from(occurredAt));
	}

	private ResultActions as(UUID userId, MockHttpServletRequestBuilder request) throws Exception {
		return mockMvc.perform(request.header(DevAuthenticationFilter.HEADER, userId.toString()));
	}

	private UUID createOperator(String name) {
		UUID id = users.save(User.signUp("operator-" + UUID.randomUUID() + "@sai42.co.kr", name, "{bcrypt}not-used",
			Instant.now())).getId();
		jdbc.update("UPDATE users SET service_role = 'OPERATOR' WHERE id = ?", id);
		return id;
	}
}

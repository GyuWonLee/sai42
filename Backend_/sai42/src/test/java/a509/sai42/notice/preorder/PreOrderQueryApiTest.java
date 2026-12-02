package a509.sai42.notice.preorder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.notice.preorder.PreOrderWriter.Source;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;
import tools.jackson.databind.json.JsonMapper;

/**
 * 사전 탐색 정보 조회 API(NTC-009). 저장은 {@link PreOrderWriter}로 하고, 다른 테스트 자료와 섞이지 않게 검색어로 좁힌다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class PreOrderQueryApiTest {

	private static final Instant T = Instant.parse("2026-11-06T05:00:00Z");

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	PreOrderWriter writer;

	@Autowired
	JsonMapper jsonMapper;

	UUID userId;
	String tag;
	String num;

	@BeforeEach
	void setUp() {
		userId = users.save(User.signUp("user-" + UUID.randomUUID() + "@sai42.co.kr", "회원", "{bcrypt}not-used",
			Instant.now())).getId();
		tag = UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		num = String.format("%06d", java.util.concurrent.ThreadLocalRandom.current().nextInt(1_000_000));
	}

	@Test
	void 발주계획_목록_상세와_공고에_연결된_사전_탐색_정보를_돌려준다() throws Exception {
		String noticeNo = "R26BK" + num + "01";
		UUID noticeId = notice(noticeNo);
		Map<String, String> plan = new LinkedHashMap<>();
		plan.put("orderPlanUntyNo", "R26DD" + tag);
		plan.put("orderPlanSno", "0");
		plan.put("bizNm", tag + " 전자도서관 용역");
		plan.put("bsnsDivNm", "기술용역");
		plan.put("orderInsttNm", "서울특별시교육청");
		plan.put("orderYear", "2026");
		plan.put("orderMnth", "12");
		plan.put("prcrmntMethd", "자체조달");
		plan.put("sumOrderAmt", "231600000");
		plan.put("specItemNm1", "규격1");
		plan.put("specItemCntnts1", "내용1");
		plan.put("nticeDt", "2026-11-06 14:39:14");
		plan.put("bidNtceNoList", noticeNo);
		writer.storeOrderPlan(new Source(apiCall(), 1, 0, T), jsonMapper.valueToTree(plan));
		Map<String, String> spec = new LinkedHashMap<>();
		spec.put("bfSpecRgstNo", "R26BD" + tag);
		spec.put("prdctClsfcNoNm", tag + " 사전규격 용역");
		spec.put("orderInsttNm", "경찰청");
		spec.put("asignBdgtAmt", "96644000");
		spec.put("specDocFileUrl1", "https://www.g2b.go.kr/file1");
		spec.put("rgstDt", "2026-11-05 07:36:25");
		writer.storePreSpec(new Source(apiCall(), 1, 0, T), jsonMapper.valueToTree(spec));
		UUID planId = jdbc.queryForObject("SELECT id FROM order_plan WHERE plan_unified_no = ?", UUID.class,
			"R26DD" + tag);
		UUID specId = jdbc.queryForObject("SELECT id FROM pre_spec WHERE registration_no = ?", UUID.class,
			"R26BD" + tag);

		mockMvc.perform(get("/api/v1/pre-notices/order-plans").param("keyword", tag).header(
				DevAuthenticationFilter.HEADER, userId.toString()))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.items.length()").value(1))
			.andExpect(jsonPath("$.data.items[0].kind").value("ORDER_PLAN"))
			.andExpect(jsonPath("$.data.items[0].procurementMethod").value("SELF"))
			.andExpect(jsonPath("$.data.items[0].demandAgencyName").value("서울특별시교육청"))
			.andExpect(jsonPath("$.data.items[0].totalAmount").value(231600000))
			.andExpect(jsonPath("$.data.items[0].linkedNoticeIds[0]").value(noticeId.toString()))
			.andExpect(jsonPath("$.data.hasNext").value(false));

		mockMvc.perform(get("/api/v1/pre-notices/order-plans/" + planId).header(DevAuthenticationFilter.HEADER,
				userId.toString()))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.summary.businessName").value(tag + " 전자도서관 용역"))
			.andExpect(jsonPath("$.data.amounts[0].type").value("SUM_ORDER"))
			.andExpect(jsonPath("$.data.specItems[0].name").value("규격1"))
			.andExpect(jsonPath("$.data.notices[0].noticeNo").value(noticeNo))
			.andExpect(jsonPath("$.data.notices[0].linkMethod").value("SOURCE_NOTICE_NO_LIST"));

		mockMvc.perform(get("/api/v1/pre-notices/pre-specs").param("keyword", tag).header(
				DevAuthenticationFilter.HEADER, userId.toString()))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.items[0].kind").value("PRE_SPEC"))
			.andExpect(jsonPath("$.data.items[0].noticeAgencyName").value("경찰청"))
			.andExpect(jsonPath("$.data.items[0].linkedNoticeIds.length()").value(0));
		mockMvc.perform(get("/api/v1/pre-notices/pre-specs/" + specId).header(DevAuthenticationFilter.HEADER,
				userId.toString()))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.attachments[0].url").value("https://www.g2b.go.kr/file1"));

		var notices = mockMvc.perform(get("/api/v1/notices/" + noticeId + "/pre-notices").header(
				DevAuthenticationFilter.HEADER, userId.toString()))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.orderPlans.length()").value(1))
			.andExpect(jsonPath("$.data.preSpecs.length()").value(0))
			.andReturn();
		assertThat(notices.getResponse().getContentAsString()).contains(planId.toString());
	}

	@Test
	void 없는_자료는_404_잘못된_cursor는_422() throws Exception {
		mockMvc.perform(get("/api/v1/pre-notices/order-plans/" + UUID.randomUUID()).header(
				DevAuthenticationFilter.HEADER, userId.toString()))
			.andExpect(status().isNotFound());
		mockMvc.perform(get("/api/v1/pre-notices/pre-specs").param("cursor", "abc").header(
				DevAuthenticationFilter.HEADER, userId.toString()))
			.andExpect(status().isUnprocessableContent());
	}

	private UUID apiCall() {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO api_call (id, source_system, service_name, operation_name, schema_version, adapter_version,
			                      mapping_version, policy_version, request_params_json, request_scope_json,
			                      requested_at, call_status, response_availability, response_metadata_json)
			VALUES (?, 'G2B', 'OrderPlanSttusService', 'getOrderPlanSttusListServc', 'v1', 'v1', 'v1', 'v1',
			        '{}'::jsonb, '{}'::jsonb, now(), 'IN_PROGRESS', 'NOT_STORED', '{}'::jsonb)
			""", id);
		return id;
	}

	/** 002 공고 + FINALIZED 003 1건(공고 상세 조회 대상). */
	private UUID notice(String noticeNo) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", id, noticeNo, Timestamp.from(T), Timestamp.from(T), noticeNo);
		UUID revision = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    notice_published_at, schema_version, structure_version, input_hash, canonical_hash, canonical_payload,
			    input_source_refs_json, input_components_json, quality_state_json, overall_status, current_transition_seq,
			    history_completeness, revision_status, finalized_at)
			VALUES (?, ?, 1, '000', ?, ?, 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', 'FINALIZED', ?)
			""", revision, id, "공고 " + noticeNo, Timestamp.from(T), "in-" + revision, "cn-" + revision,
			Timestamp.from(T));
		return id;
	}
}

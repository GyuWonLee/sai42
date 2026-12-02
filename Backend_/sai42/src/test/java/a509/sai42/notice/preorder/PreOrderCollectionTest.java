package a509.sai42.notice.preorder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.integration.procurement.preorder.PreOrderApiClient;
import a509.sai42.integration.support.ExternalLookupConfig.ExternalLookupProperties;
import a509.sai42.integration.support.ExternalLookupConfig.LookupRestClientFactory;
import a509.sai42.integration.support.ExternalLookupException;
import a509.sai42.integration.support.RecordedLookup;
import a509.sai42.notice.preorder.PreOrderCollectionService.Summary;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.json.JsonMapper;

/**
 * NTC-009 수집 → 저장 → 본공고 연결. 응답 항목은 2026-11-06 실호출 응답(발주계획·사전규격)의 필드를 줄여 쓴 것이다.
 */
@IntegrationTest
class PreOrderCollectionTest {

	private static final String BASE = "http://pre-order.test/ao";
	private static final Instant T = Instant.parse("2026-11-06T05:00:00Z");

	@Autowired
	RecordedLookup recordedLookup;

	@Autowired
	PreOrderWriter writer;

	@Autowired
	JsonMapper jsonMapper;

	@Autowired
	JdbcTemplate jdbc;

	MockRestServiceServer server;
	PreOrderCollectionService service;
	String tag;
	String num;

	@BeforeEach
	void setUp() {
		RestClient.Builder builder = RestClient.builder();
		server = MockRestServiceServer.bindTo(builder).build();
		PreOrderApiClient client = new PreOrderApiClient(LookupRestClientFactory.using(builder),
			new ExternalLookupProperties("test-key", null, null, null), recordedLookup, BASE);
		service = new PreOrderCollectionService(client, writer, Clock.systemUTC(), 2, 10);
		tag = UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		num = String.format("%06d", java.util.concurrent.ThreadLocalRandom.current().nextInt(1_000_000));
	}

	@Test
	void 발주계획을_쪽을_넘겨_저장하고_같은_내용은_다시_쓰지_않으며_바뀌면_관측_버전을_올린다() {
		Map<String, String> first = plan("R26DD" + tag + "1", "자체조달", "231600000");
		Map<String, String> second = plan("R26DD" + tag + "2", "중앙조달", "10000000");
		Map<String, String> third = plan("R26DD" + tag + "3", "", "5000000");
		expectPlans(1, 3, first, second);
		expectPlans(2, 3, third);
		// 시험 DB는 다른 시험과 함께 쓴다: 041 확인은 이 시험이 시작한 뒤 생긴 행만
		java.sql.Timestamp started = jdbc.queryForObject("SELECT clock_timestamp()", java.sql.Timestamp.class);

		Summary summary = service.collectOrderPlans(YearMonth.of(2026, 11), YearMonth.of(2026, 12));

		server.verify();
		assertThat(summary.pages()).isEqualTo(2);
		assertThat(summary.created()).isEqualTo(3);
		Map<String, Object> row = jdbc.queryForMap("SELECT * FROM order_plan WHERE plan_unified_no = ?",
			first.get("orderPlanUntyNo"));
		assertThat(row).containsEntry("procurement_method", "SELF").containsEntry("plan_year", 2026)
			.containsEntry("plan_month", 11).containsEntry("observation_version", 1L)
			.containsEntry("is_notice_published", false).containsEntry("business_name", first.get("bizNm"));
		UUID planId = (UUID) row.get("id");
		assertThat(jdbc.queryForList("""
			SELECT amount_type || '=' || amount_raw || '/' || currency FROM order_plan_amount
			WHERE order_plan_id = ? ORDER BY amount_type
			""", String.class, planId)).containsExactly("CONTRACT=0/KRW", "SUM_ORDER=231600000/KRW",
			"THIS_YEAR_CONTRACT=0.0/KRW");
		assertThat(jdbc.queryForObject("SELECT role || ':' || source_organization_name FROM order_plan_organization "
			+ "WHERE order_plan_id = ?", String.class, planId)).isEqualTo("DEMAND_AGENCY:서울특별시교육청");
		assertThat(jdbc.queryForObject("SELECT procurement_method FROM order_plan WHERE plan_unified_no = ?",
			String.class, second.get("orderPlanUntyNo"))).isEqualTo("CENTRAL");
		assertThat(jdbc.queryForObject("SELECT procurement_method FROM order_plan WHERE plan_unified_no = ?",
			String.class, third.get("orderPlanUntyNo"))).isEqualTo("UNKNOWN");
		// 041 요청 파라미터: 발주년월 조회(인증키는 남지 않음)
		Map<String, Object> call = jdbc.queryForMap("""
			SELECT request_params_json::text AS params, call_status FROM api_call
			WHERE operation_name = 'getOrderPlanSttusListServc' AND request_params_json ->> 'pageNo' = '1' AND created_at >= ?
			ORDER BY requested_at DESC LIMIT 1
			""", started);
		assertThat(call.get("params").toString()).contains("\"orderBgnYm\": \"202611\"").doesNotContain("serviceKey");

		// 같은 내용 → UNCHANGED, 금액이 바뀌면 → 관측 2
		server.reset();
		Map<String, String> changed = new LinkedHashMap<>(first);
		changed.put("sumOrderAmt", "250000000");
		expectPlans(1, 2, first, changed.equals(first) ? first : second);
		Summary again = service.collectOrderPlans(YearMonth.of(2026, 11), YearMonth.of(2026, 12));
		assertThat(again.unchanged()).isEqualTo(2);
		server.reset();
		expectPlans(1, 1, changed);
		assertThat(service.collectOrderPlans(YearMonth.of(2026, 11), YearMonth.of(2026, 11)).updated()).isEqualTo(1);
		assertThat(jdbc.queryForObject("SELECT observation_version FROM order_plan WHERE id = ?", Long.class, planId))
			.isEqualTo(2L);
		assertThat(jdbc.queryForObject("SELECT amount_raw FROM order_plan_amount WHERE order_plan_id = ? "
			+ "AND observation_version = 2 AND amount_type = 'SUM_ORDER'", String.class, planId)).isEqualTo("250000000");
		assertThat(jdbc.queryForObject("SELECT jsonb_array_length(source_refs_json) FROM order_plan WHERE id = ?",
			Integer.class, planId)).isEqualTo(2);
	}

	@Test
	void 사전규격은_원천_공고번호가_있는_공고만_잇고_늦게_수집된_공고는_나중에_이으며_목록에서_빠지면_끈다() {
		String collected = "R26BK" + num + "01";
		String later = "R26BK" + num + "02";
		UUID collectedNotice = notice(collected);
		Map<String, String> spec = spec("R26BD" + tag, collected + "-000," + later + ",사업-1");
		expectSpecs(spec);

		Summary summary = service.collectPreSpecs(LocalDateTime.of(2026, 11, 5, 0, 0),
			LocalDateTime.of(2026, 11, 6, 23, 59));

		assertThat(summary.created()).isEqualTo(1);
		UUID specId = jdbc.queryForObject("SELECT id FROM pre_spec WHERE registration_no = ?", UUID.class,
			spec.get("bfSpecRgstNo"));
		assertThat(jdbc.queryForList("""
			SELECT parse_status || ':' || match_method FROM procurement_notice_link_evidence WHERE pre_spec_id = ?
			ORDER BY source_list_index
			""", String.class, specId)).containsExactly("SUCCEEDED:EXACT_NOTICE_NO", "SUCCEEDED:EXACT_NOTICE_NO",
			"FAILED:NONE");
		assertThat(activeLinks(specId)).containsExactly(collectedNotice);
		assertThat(jdbc.queryForObject("""
			SELECT link_method || ':' || verification_status FROM pre_spec_notice_link WHERE pre_spec_id = ?
			""", String.class, specId)).isEqualTo("SOURCE_NOTICE_NO_LIST:UNVERIFIED");
		assertThat(jdbc.queryForList("SELECT attachment_seq FROM pre_spec_attachment WHERE pre_spec_id = ? "
			+ "ORDER BY attachment_seq", Integer.class, specId)).containsExactly(1, 2);
		assertThat(jdbc.queryForList("SELECT role FROM pre_spec_organization WHERE pre_spec_id = ? ORDER BY role",
			String.class, specId)).containsExactly("DEMAND_AGENCY", "NOTICE_AGENCY");

		// 공고가 나중에 수집되면 다음 연결 시도에서 잇는다
		UUID laterNotice = notice(later);
		assertThat(writer.linkPending()).isGreaterThanOrEqualTo(1);
		assertThat(activeLinks(specId)).containsExactlyInAnyOrder(collectedNotice, laterNotice);

		// 새 관측 목록에서 빠진 공고의 자동 연결은 끈다
		server.reset();
		expectSpecs(spec(spec.get("bfSpecRgstNo"), later));
		service.collectPreSpecs(LocalDateTime.of(2026, 11, 5, 0, 0), LocalDateTime.of(2026, 11, 6, 23, 59));
		assertThat(activeLinks(specId)).containsExactly(laterNotice);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM pre_spec_notice_link WHERE pre_spec_id = ?",
			Integer.class, specId)).isEqualTo(2);
	}

	@Test
	void 사전규격_조회_기간이_길면_6일_단위로_나눠_오래된_구간부터_받는다() {
		// 30일을 한 번에 조회하면 나라장터가 07 입력범위값 초과 에러를 준다(2026-11-10 개정: 조회기간 1개월 → 7일)
		Map<String, String> first = spec("R26BD" + tag + "A", "");
		Map<String, String> last = spec("R26BD" + tag + "B", "");
		String[][] ranges = {{"202611010000", "202611070000"}, {"202611070000", "202611130000"},
			{"202611130000", "202611150000"}};
		for (int i = 0; i < ranges.length; i++) {
			String body = i == 0 ? response(1, first) : i == ranges.length - 1 ? response(1, last) : response(0);
			server.expect(requestTo(allOf(startsWith(BASE + "/HrcspSsstndrdInfoService/getPublicPrcureThngInfoServc"),
				org.hamcrest.Matchers.containsString("inqryBgnDt=" + ranges[i][0]),
				org.hamcrest.Matchers.containsString("inqryEndDt=" + ranges[i][1]))))
				.andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
		}

		Summary summary = service.collectPreSpecs(LocalDateTime.of(2026, 11, 1, 0, 0), LocalDateTime.of(2026, 11, 15, 0, 0));

		server.verify();
		assertThat(summary.pages()).isEqualTo(3);
		assertThat(summary.created()).isEqualTo(2);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM pre_spec WHERE registration_no IN (?, ?)", Integer.class,
			first.get("bfSpecRgstNo"), last.get("bfSpecRgstNo"))).isEqualTo(2);
	}

	@Test
	void 발주계획의_공고번호_차수_붙임_형식도_본공고에_잇고_차수를_근거에_남긴다() {
		String noticeNo = "R26BK" + num + "05";
		UUID notice = notice(noticeNo);
		Map<String, String> item = plan("R26DD" + tag + "9", "자체조달", "1000");
		item.put("ntceNticeYn", "Y");
		item.put("bidNtceNoList", noticeNo + "000");
		expectPlans(1, 1, item);

		service.collectOrderPlans(YearMonth.of(2026, 11), YearMonth.of(2026, 11));

		UUID planId = jdbc.queryForObject("SELECT id FROM order_plan WHERE plan_unified_no = ?", UUID.class,
			item.get("orderPlanUntyNo"));
		assertThat(jdbc.queryForList("SELECT opportunity_id FROM order_plan_notice_link WHERE order_plan_id = ? "
			+ "AND is_active", UUID.class, planId)).containsExactly(notice);
		assertThat(jdbc.queryForObject("""
			SELECT raw_values_json -> 'values' ->> 'notice_order' FROM procurement_notice_link_evidence
			WHERE order_plan_id = ?
			""", String.class, planId)).isEqualTo("000");
	}

	@Test
	void 발주계획과_사전규격이_같은_공고번호를_명시하면_017로_잇고_더_이상_명시하지_않으면_끈다() {
		String noticeNo = "R26BK" + num + "07";
		Map<String, String> spec = spec("R26BD" + tag + "L", noticeNo);
		expectSpecs(spec);
		service.collectPreSpecs(LocalDateTime.of(2026, 11, 5, 0, 0), LocalDateTime.of(2026, 11, 6, 23, 59));
		Map<String, String> plan = plan("R26DD" + tag + "L", "자체조달", "1000");
		plan.put("bidNtceNoList", noticeNo + "000");
		server.reset();
		expectPlans(1, 1, plan);
		service.collectOrderPlans(YearMonth.of(2026, 11), YearMonth.of(2026, 11));

		UUID specId = jdbc.queryForObject("SELECT id FROM pre_spec WHERE registration_no = ?", UUID.class,
			spec.get("bfSpecRgstNo"));
		UUID planId = jdbc.queryForObject("SELECT id FROM order_plan WHERE plan_unified_no = ?", UUID.class,
			plan.get("orderPlanUntyNo"));
		assertThat(jdbc.queryForObject("""
			SELECT link_method || ':' || verification_status || ':' || (basis_refs_json -> 0 ->> 'notice_no')
			FROM order_plan_pre_spec_link WHERE order_plan_id = ? AND pre_spec_id = ? AND is_active
			""", String.class, planId, specId)).isEqualTo("SOURCE_NOTICE_NO_LIST:UNVERIFIED:" + noticeNo);
		// 본공고(002)가 아직 없어도 둘끼리는 잇는다. 다시 돌려도 새 행이 생기지 않는다
		assertThat(writer.linkPending()).isZero();

		// 공고번호는 그대로 명시하지만 발주계획이 새로 관측되면(근거가 바뀌면) 옛 연결을 끄고 새 근거로 다시 남긴다
		Map<String, String> reobserved = new LinkedHashMap<>(plan);
		reobserved.put("sumOrderAmt", "2000");
		server.reset();
		expectPlans(1, 1, reobserved);
		service.collectOrderPlans(YearMonth.of(2026, 11), YearMonth.of(2026, 11));
		assertThat(jdbc.queryForObject("SELECT observation_version FROM order_plan WHERE id = ?", Long.class, planId))
			.isEqualTo(2L);
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM order_plan_pre_spec_link WHERE order_plan_id = ? AND pre_spec_id = ?
			""", Integer.class, planId, specId)).isEqualTo(2);
		assertThat(jdbc.queryForObject("""
			SELECT (l.basis_refs_json -> 0 ->> 'order_plan_evidence_id') = e.id::text
			FROM order_plan_pre_spec_link l JOIN order_plan p ON p.id = l.order_plan_id
			JOIN procurement_notice_link_evidence e ON e.order_plan_id = p.id
			 AND (e.match_basis_json ->> 'observation_version')::bigint = p.observation_version
			WHERE l.order_plan_id = ? AND l.pre_spec_id = ? AND l.is_active
			""", Boolean.class, planId, specId)).isTrue();
		assertThat(writer.linkPending()).isZero();

		// 발주계획 새 관측에서 그 공고번호가 빠지면 자동 연결을 끈다
		Map<String, String> changed = new LinkedHashMap<>(reobserved);
		changed.put("bidNtceNoList", "");
		server.reset();
		expectPlans(1, 1, changed);
		service.collectOrderPlans(YearMonth.of(2026, 11), YearMonth.of(2026, 11));
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM order_plan_pre_spec_link WHERE order_plan_id = ? AND pre_spec_id = ? AND is_active
			""", Integer.class, planId, specId)).isZero();
	}

	@Test
	void 연결_근거의_부모가_다르면_DB가_거절한다() {
		Map<String, String> spec = spec("R26BD" + tag + "X", "R26BK" + num + "09");
		expectSpecs(spec);
		service.collectPreSpecs(LocalDateTime.of(2026, 11, 5, 0, 0), LocalDateTime.of(2026, 11, 6, 23, 59));
		UUID evidence = jdbc.queryForObject("""
			SELECT e.id FROM procurement_notice_link_evidence e JOIN pre_spec s ON s.id = e.pre_spec_id
			WHERE s.registration_no = ?
			""", UUID.class, spec.get("bfSpecRgstNo"));
		UUID otherSpec = IdGenerator.newId();
		jdbc.update("INSERT INTO pre_spec (id, source_system, registration_no, observation_version, source_refs_json) "
			+ "VALUES (?, 'G2B', ?, 1, '[]'::jsonb)", otherSpec, "OTHER" + tag);
		UUID notice = notice("R26BK" + num + "10");

		assertThatThrownBy(() -> jdbc.update("""
			INSERT INTO pre_spec_notice_link (id, pre_spec_id, opportunity_id, procurement_notice_link_evidence_id,
			    link_method, verification_status, linked_at, is_active, basis_refs_json)
			VALUES (?, ?, ?, ?, 'MANUAL', 'UNVERIFIED', now(), true, '[]'::jsonb)
			""", IdGenerator.newId(), otherSpec, notice, evidence))
			.hasMessageContaining("pre_spec_id");
	}

	@Test
	void 원천_오류_코드는_정상_0건으로_두지_않고_041에_원천_오류로_남긴다() {
		server.expect(requestTo(startsWith(BASE + "/OrderPlanSttusService/getOrderPlanSttusListServc")))
			.andRespond(withSuccess("{\"response\":{\"header\":{\"resultCode\":\"08\",\"resultMsg\":\"필수값 입력 에러\"}}}",
				MediaType.APPLICATION_JSON));
		java.sql.Timestamp started = jdbc.queryForObject("SELECT clock_timestamp()", java.sql.Timestamp.class);

		assertThatThrownBy(() -> service.collectOrderPlans(YearMonth.of(2027, 1), YearMonth.of(2027, 1)))
			.isInstanceOf(ExternalLookupException.class);
		assertThat(jdbc.queryForObject("""
			SELECT call_status || ':' || api_result_code FROM api_call
			WHERE operation_name = 'getOrderPlanSttusListServc' AND request_params_json ->> 'orderBgnYm' = '202701'
			  AND created_at >= ?
			ORDER BY requested_at DESC LIMIT 1
			""", String.class, started)).isEqualTo("PROVIDER_ERROR:08");
	}

	// ------------------------------------------------------------------ 도우미

	private List<UUID> activeLinks(UUID specId) {
		return jdbc.queryForList("SELECT opportunity_id FROM pre_spec_notice_link WHERE pre_spec_id = ? AND is_active "
			+ "ORDER BY linked_at", UUID.class, specId);
	}

	private UUID notice(String noticeNo) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", id, noticeNo, Timestamp.from(T), Timestamp.from(T), noticeNo);
		return id;
	}

	@SafeVarargs
	private void expectPlans(int pageNo, long total, Map<String, String>... items) {
		server.expect(requestTo(allOf(startsWith(BASE + "/OrderPlanSttusService/getOrderPlanSttusListServc"),
				containsString("pageNo=" + pageNo), containsString("inqryDiv=1"), containsString("orderBgnYm="),
				containsString("serviceKey=test-key"))))
			.andRespond(withSuccess(response(total, items), MediaType.APPLICATION_JSON));
	}

	@SafeVarargs
	private void expectSpecs(Map<String, String>... items) {
		server.expect(requestTo(allOf(startsWith(BASE + "/HrcspSsstndrdInfoService/getPublicPrcureThngInfoServc"),
				containsString("inqryBgnDt=202611050000"), containsString("inqryEndDt=202611062359"))))
			.andRespond(withSuccess(response(items.length, items), MediaType.APPLICATION_JSON));
	}

	@SafeVarargs
	private String response(long total, Map<String, String>... items) {
		return jsonMapper.writeValueAsString(Map.of("response", Map.of(
			"header", Map.of("resultCode", "00", "resultMsg", "정상"),
			"body", Map.of("items", List.of(items), "numOfRows", 2, "pageNo", 1, "totalCount", total))));
	}

	private static Map<String, String> plan(String unifiedNo, String method, String sum) {
		Map<String, String> item = new LinkedHashMap<>();
		item.put("bsnsDivCd", "05");
		item.put("bsnsDivNm", "기술용역");
		item.put("bsnsTyNm", "신규(단기)");
		item.put("orderYear", "2026");
		item.put("orderMnth", "11");
		item.put("orderInsttCd", "7010000");
		item.put("orderInsttNm", "서울특별시교육청");
		item.put("orderPlanSno", "0");
		item.put("prcrmntMethd", method);
		item.put("bizNm", "전자도서관 구독형 전자책 서비스 용역 " + unifiedNo);
		item.put("cntrctMthdNm", "일반경쟁");
		item.put("orderContrctAmt", "0");
		item.put("sumOrderAmt", sum);
		item.put("sumOrderDolAmt", "");
		item.put("orderThtmContrctAmt", "0.0");
		item.put("ntceNticeYn", "N");
		item.put("nticeDt", "2026-11-06 14:39:14");
		item.put("orderPlanUntyNo", unifiedNo);
		item.put("bidNtceNoList", "");
		item.put("orderPlanDtlUrl", "https://www.g2b.go.kr/link/PRPA015_01/single/?oderPlanNo=" + unifiedNo);
		item.put("atchFileExistnceYn", "N");
		return item;
	}

	private static Map<String, String> spec(String registrationNo, String noticeNoList) {
		Map<String, String> item = new LinkedHashMap<>();
		item.put("bsnsDivNm", "기술용역");
		item.put("refNo", "경비과-4756");
		item.put("prdctClsfcNoNm", "해안경계 과학화 시스템 유지보수 용역");
		item.put("orderInsttNm", "경찰청 전남경찰청");
		item.put("rlDminsttNm", "경찰청 전남경찰청");
		item.put("asignBdgtAmt", "96644000");
		item.put("rcptDt", "2026-11-05 07:36:27");
		item.put("opninRgstClseDt", "2026-11-10 23:59:00");
		item.put("swBizObjYn", "N");
		item.put("bfSpecRgstNo", registrationNo);
		item.put("specDocFileUrl1", "https://www.g2b.go.kr/file?bfSpecRegNo=" + registrationNo + "&fileSeq=1");
		item.put("specDocFileUrl2", "https://www.g2b.go.kr/file?bfSpecRegNo=" + registrationNo + "&fileSeq=2");
		item.put("specDocFileUrl3", "");
		item.put("rgstDt", "2026-11-05 07:36:25");
		item.put("chgDt", "2026-11-05 07:36:27");
		item.put("bidNtceNoList", noticeNoList);
		return item;
	}
}

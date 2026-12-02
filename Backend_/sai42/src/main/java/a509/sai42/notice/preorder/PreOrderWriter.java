package a509.sai42.notice.preorder;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.integration.procurement.preorder.PreOrderApiClient;
import a509.sai42.integration.support.LookupJson;
import a509.sai42.notice.version.NoticeCanonicalJson;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 사전규격(018)·발주계획(016) 원천 한 건 저장(NTC-009). 항목마다 한 트랜잭션.
 *
 * <ul>
 *   <li>관측 버전: 원천 항목 전체(빈 값 제외, 키 정렬)의 SHA-256이 마지막 관측과 같으면 아무것도 쓰지 않는다(UNCHANGED).
 *       다르면 observation_version을 올리고 본 행을 갱신하며, 하위 관측(021·034·035~039)은 새 버전으로 추가한다.
 *       마지막 관측 해시는 source_refs_json 마지막 원소의 {@code content_hash}에 둔다.</li>
 *   <li>본공고 연결: 원천 {@code bidNtceNoList}의 칸마다 040 근거를 남기고, 같은 공고번호의 공고(002 ANNOUNCEMENT)가
 *       이미 있으면 019·020을 SOURCE_NOTICE_NO_LIST로 잇는다. 아직 없으면 근거만 두고 {@link #linkPending()}이 나중에 잇는다.
 *       새 관측의 목록에서 빠진 공고의 자동 연결은 끈다(is_active=false). 이름·금액 유사로 추정 연결하지 않는다.</li>
 *   <li>연결의 verification_status는 UNVERIFIED다(원천이 번호를 명시했지만 사람이 확인한 것은 아님), confidence 1.</li>
 * </ul>
 */
@Component
public class PreOrderWriter {

	static final String SOURCE_SYSTEM = PreOrderApiClient.SOURCE;
	static final ZoneId SOURCE_ZONE = ZoneId.of("Asia/Seoul");
	private static final List<DateTimeFormatter> DATE_TIMES = List.of(
		DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"), DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));

	/** 발주계획 금액 원천 필드 → 035 amount_type, 통화. 합산·추정하지 않는다. */
	static final Map<String, String[]> ORDER_PLAN_AMOUNTS = amounts();

	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper jsonMapper;

	public PreOrderWriter(NamedParameterJdbcTemplate jdbc, JsonMapper jsonMapper) {
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
	}

	/**
	 * @param apiCallId 041 호출
	 * @param pageNo    응답 쪽 번호(1부터)
	 * @param itemIndex 응답 items 배열 위치
	 */
	public record Source(UUID apiCallId, int pageNo, int itemIndex, Instant observedAt) {

		String locator() {
			return "/response/body/items/" + itemIndex;
		}
	}

	public enum Outcome { CREATED, UPDATED, UNCHANGED, SKIPPED }

	// ------------------------------------------------------------------ 018 사전규격

	@Transactional
	public Outcome storePreSpec(Source source, JsonNode item) {
		String registrationNo = LookupJson.text(item, "bfSpecRgstNo");
		if (registrationNo == null) {
			return Outcome.SKIPPED;
		}
		Map<String, String> values = values(item);
		String hash = NoticeCanonicalJson.sha256Hex(values);
		Map<String, Object> current = current("pre_spec", "registration_no = :key", Map.of("key", registrationNo));
		if (current != null && hash.equals(current.get("hash"))) {
			return Outcome.UNCHANGED;
		}
		long version = current == null ? 1 : ((Number) current.get("observation_version")).longValue() + 1;
		UUID id = current == null ? IdGenerator.newId() : (UUID) current.get("id");
		MapSqlParameterSource p = new MapSqlParameterSource()
			.addValue("id", id).addValue("source", SOURCE_SYSTEM).addValue("no", registrationNo)
			.addValue("division", values.get("bsnsDivNm")).addValue("ref", values.get("refNo"))
			.addValue("product", values.get("prdctClsfcNoNm"))
			.addValue("budget", amount(values.get("asignBdgtAmt")))
			.addValue("received", time(values.get("rcptDt")))
			.addValue("opinionDeadline", time(values.get("opninRgstClseDt")))
			.addValue("sw", yesNo(values.get("swBizObjYn")))
			.addValue("registered", time(values.get("rgstDt")))
			.addValue("changed", time(values.get("chgDt")))
			.addValue("details", values.get("prdctDtlList") == null ? null
				: json(Map.of("raw", values.get("prdctDtlList"))))
			.addValue("version", version)
			.addValue("refJson", json(List.of(sourceRef(source, "/", hash, version))))
			.addValue("raw", json(rawValues(values)));
		if (current == null) {
			jdbc.update("""
				INSERT INTO pre_spec (id, source_system, registration_no, business_division_name, reference_no,
				    product_classification_name, assigned_budget, received_at, opinion_deadline_at, is_software_business,
				    source_registered_at, source_changed_at, product_details_json, observation_version, source_refs_json,
				    raw_values_json)
				VALUES (:id, :source, :no, :division, :ref, :product, :budget, :received, :opinionDeadline, :sw,
				    :registered, :changed, CAST(:details AS jsonb), :version, CAST(:refJson AS jsonb), CAST(:raw AS jsonb))
				""", p);
		} else {
			jdbc.update("""
				UPDATE pre_spec SET business_division_name = :division, reference_no = :ref,
				    product_classification_name = :product, assigned_budget = :budget, received_at = :received,
				    opinion_deadline_at = :opinionDeadline, is_software_business = :sw, source_registered_at = :registered,
				    source_changed_at = :changed, product_details_json = CAST(:details AS jsonb),
				    observation_version = :version, source_refs_json = source_refs_json || CAST(:refJson AS jsonb),
				    raw_values_json = CAST(:raw AS jsonb)
				WHERE id = :id
				""", p);
		}
		for (int seq = 1; seq <= 5; seq++) {
			String url = values.get("specDocFileUrl" + seq);
			if (url == null) {
				continue;
			}
			jdbc.update("""
				INSERT INTO pre_spec_attachment (id, pre_spec_id, attachment_seq, observation_version, source_url,
				    source_refs_json, observed_at)
				VALUES (:id, :spec, :seq, :version, :url, CAST(:refs AS jsonb), :at)
				""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("spec", id)
				.addValue("seq", seq).addValue("version", version).addValue("url", url)
				.addValue("refs", json(List.of(sourceRef(source, "/specDocFileUrl" + seq, null, version))))
				.addValue("at", Timestamp.from(source.observedAt())));
		}
		organization("pre_spec_organization", "pre_spec_id", id, "NOTICE_AGENCY", values.get("orderInsttNm"),
			values.get("ofclNm"), values.get("ofclTelNo"), "/orderInsttNm", source, version);
		organization("pre_spec_organization", "pre_spec_id", id, "DEMAND_AGENCY", values.get("rlDminsttNm"),
			null, null, "/rlDminsttNm", source, version);
		linkNotices(Parent.PRE_SPEC, id, values.get("bidNtceNoList"), source, version);
		return current == null ? Outcome.CREATED : Outcome.UPDATED;
	}

	// ------------------------------------------------------------------ 016 발주계획

	@Transactional
	public Outcome storeOrderPlan(Source source, JsonNode item) {
		String unifiedNo = LookupJson.text(item, "orderPlanUntyNo");
		String sequence = LookupJson.text(item, "orderPlanSno");
		String businessName = LookupJson.text(item, "bizNm");
		if (unifiedNo == null || sequence == null || businessName == null) {
			return Outcome.SKIPPED;
		}
		Map<String, String> values = values(item);
		String hash = NoticeCanonicalJson.sha256Hex(values);
		Map<String, Object> current = current("order_plan", "plan_unified_no = :key AND plan_sequence = :seq",
			Map.of("key", unifiedNo, "seq", sequence));
		if (current != null && hash.equals(current.get("hash"))) {
			return Outcome.UNCHANGED;
		}
		long version = current == null ? 1 : ((Number) current.get("observation_version")).longValue() + 1;
		UUID id = current == null ? IdGenerator.newId() : (UUID) current.get("id");
		MapSqlParameterSource p = new MapSqlParameterSource()
			.addValue("id", id).addValue("source", SOURCE_SYSTEM).addValue("no", unifiedNo).addValue("seq", sequence)
			.addValue("name", businessName)
			.addValue("divCode", values.get("bsnsDivCd")).addValue("divName", values.get("bsnsDivNm"))
			.addValue("typeCode", values.get("bsnsTyCd")).addValue("typeName", values.get("bsnsTyNm"))
			.addValue("year", integer(values.get("orderYear"), 1900, 2200))
			.addValue("month", integer(values.get("orderMnth"), 1, 12))
			.addValue("published", time(values.get("nticeDt")))
			.addValue("changed", time(values.get("chgDt")))
			.addValue("method", procurementMethod(values.get("prcrmntMethd")))
			.addValue("contract", values.get("cntrctMthdNm"))
			.addValue("spec", values.get("specCntnts")).addValue("usage", values.get("usgCntnts"))
			.addValue("remarks", values.get("rmrkCntnts")).addValue("url", values.get("orderPlanDtlUrl"))
			.addValue("noticePublished", yesNo(values.get("ntceNticeYn")))
			.addValue("attachment", yesNo(values.get("atchFileExistnceYn")))
			.addValue("noticeList", values.get("bidNtceNoList"))
			.addValue("version", version)
			.addValue("refJson", json(List.of(sourceRef(source, "/", hash, version))));
		if (current == null) {
			jdbc.update("""
				INSERT INTO order_plan (id, source_system, plan_unified_no, plan_sequence, business_name,
				    business_division_code, business_division_name, business_type_code, business_type_name, plan_year,
				    plan_month, published_at, source_changed_at, procurement_method, contract_method_name,
				    specification_text, usage_text, remarks, detail_url, is_notice_published, has_attachment,
				    notice_no_list_raw, observation_version, source_refs_json)
				VALUES (:id, :source, :no, :seq, :name, :divCode, :divName, :typeCode, :typeName, :year, :month,
				    :published, :changed, :method, :contract, :spec, :usage, :remarks, :url, :noticePublished,
				    :attachment, :noticeList, :version, CAST(:refJson AS jsonb))
				""", p);
		} else {
			jdbc.update("""
				UPDATE order_plan SET business_name = :name, business_division_code = :divCode,
				    business_division_name = :divName, business_type_code = :typeCode, business_type_name = :typeName,
				    plan_year = :year, plan_month = :month, published_at = :published, source_changed_at = :changed,
				    procurement_method = :method, contract_method_name = :contract, specification_text = :spec,
				    usage_text = :usage, remarks = :remarks, detail_url = :url, is_notice_published = :noticePublished,
				    has_attachment = :attachment, notice_no_list_raw = :noticeList, observation_version = :version,
				    source_refs_json = source_refs_json || CAST(:refJson AS jsonb)
				WHERE id = :id
				""", p);
		}
		ORDER_PLAN_AMOUNTS.forEach((field, typeAndCurrency) -> {
			String raw = values.get(field);
			if (raw == null) {
				return;
			}
			jdbc.update("""
				INSERT INTO order_plan_amount (id, order_plan_id, amount_type, amount, amount_raw, currency,
				    observation_version, api_call_id, record_locator, source_ref_json, source_field_path)
				VALUES (:id, :plan, :type, :amount, :raw, :currency, :version, :call, :locator, CAST(:ref AS jsonb),
				    :path)
				""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("plan", id)
				.addValue("type", typeAndCurrency[0]).addValue("amount", amount(raw)).addValue("raw", raw)
				.addValue("currency", typeAndCurrency[1]).addValue("version", version)
				.addValue("call", source.apiCallId()).addValue("locator", source.locator())
				.addValue("ref", json(sourceRef(source, "/" + field, null, null))).addValue("path", "/" + field));
		});
		orderPlanProduct(id, values, source, version);
		orderPlanSpecItems(id, values, source, version);
		orderPlanConstruction(id, values, source, version);
		organization("order_plan_organization", "order_plan_id", id, "DEMAND_AGENCY", values.get("orderInsttNm"),
			values.get("ofclNm"), values.get("telNo"), "/orderInsttNm", source, version);
		linkNotices(Parent.ORDER_PLAN, id, values.get("bidNtceNoList"), source, version);
		return current == null ? Outcome.CREATED : Outcome.UPDATED;
	}

	private void orderPlanProduct(UUID planId, Map<String, String> v, Source source, long version) {
		if (v.get("prdctClsfcNo") == null && v.get("prdctClsfcNoNm") == null && v.get("dtilPrdctClsfcNo") == null
			&& v.get("dtilPrdctClsfcNoNm") == null) {
			return;
		}
		jdbc.update("""
			INSERT INTO order_plan_product (id, order_plan_id, product_classification_no, product_classification_name,
			    detail_product_no, detail_product_name, quantity_numeric, quantity_text, unit, usage_text, item_order,
			    observation_version, api_call_id, record_locator, source_ref_json, source_field_path)
			VALUES (:id, :plan, :no, :name, :dno, :dname, :qty, :qtyText, :unit, :usage, 0, :version, :call, :locator,
			    CAST(:ref AS jsonb), '/prdctClsfcNo')
			""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("plan", planId)
			.addValue("no", v.get("prdctClsfcNo")).addValue("name", v.get("prdctClsfcNoNm"))
			.addValue("dno", v.get("dtilPrdctClsfcNo")).addValue("dname", v.get("dtilPrdctClsfcNoNm"))
			.addValue("qty", amount(v.get("qtyCntnts"))).addValue("qtyText", v.get("qtyCntnts"))
			.addValue("unit", v.get("unit")).addValue("usage", v.get("usgCntnts")).addValue("version", version)
			.addValue("call", source.apiCallId()).addValue("locator", source.locator())
			.addValue("ref", json(sourceRef(source, "/prdctClsfcNo", null, null))));
	}

	private void orderPlanSpecItems(UUID planId, Map<String, String> v, Source source, long version) {
		for (int i = 1; i <= 5; i++) {
			String name = v.get("specItemNm" + i);
			if (name == null) {
				continue;
			}
			jdbc.update("""
				INSERT INTO order_plan_spec_item (id, order_plan_id, item_order, item_name, item_contents,
				    source_name_field, source_contents_field, observation_version, api_call_id, record_locator,
				    source_ref_json, source_field_path)
				VALUES (:id, :plan, :order, :name, :contents, :nameField, :contentsField, :version, :call, :locator,
				    CAST(:ref AS jsonb), :nameField)
				""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("plan", planId)
				.addValue("order", i - 1).addValue("name", name).addValue("contents", v.get("specItemCntnts" + i))
				.addValue("nameField", "/specItemNm" + i).addValue("contentsField", "/specItemCntnts" + i)
				.addValue("version", version).addValue("call", source.apiCallId()).addValue("locator", source.locator())
				.addValue("ref", json(sourceRef(source, "/specItemNm" + i, null, null))));
		}
	}

	private void orderPlanConstruction(UUID planId, Map<String, String> v, Source source, long version) {
		if (v.get("cnstwkRgnNm") == null && v.get("cnsttyDivNm") == null && v.get("bdgtDivCd") == null
			&& v.get("dsgnDocRdngPlceNm") == null && v.get("rcritRgstNo") == null) {
			return;
		}
		Map<String, Object> raw = new LinkedHashMap<>();
		if (v.get("cnstwkPrdCntnts") != null) {
			raw.put("cnstwkPrdCntnts", v.get("cnstwkPrdCntnts"));
		}
		if (v.get("dsgnDocRdngPrdCntnts") != null) {
			raw.put("dsgnDocRdngPrdCntnts", v.get("dsgnDocRdngPrdCntnts"));
		}
		jdbc.update("""
			INSERT INTO order_plan_construction_detail (id, order_plan_id, construction_region_name,
			    construction_type_name, budget_division_code, design_reading_place, recruit_registration_no,
			    observation_refs_json, api_call_id, record_locator, source_ref_json, raw_values_json)
			VALUES (:id, :plan, :region, :type, :budget, :place, :recruit, CAST(:refs AS jsonb), :call, :locator,
			    CAST(:ref AS jsonb), CAST(:raw AS jsonb))
			ON CONFLICT (order_plan_id) DO UPDATE SET construction_region_name = EXCLUDED.construction_region_name,
			    construction_type_name = EXCLUDED.construction_type_name,
			    budget_division_code = EXCLUDED.budget_division_code,
			    design_reading_place = EXCLUDED.design_reading_place,
			    recruit_registration_no = EXCLUDED.recruit_registration_no,
			    observation_refs_json = order_plan_construction_detail.observation_refs_json
			        || EXCLUDED.observation_refs_json,
			    api_call_id = EXCLUDED.api_call_id, record_locator = EXCLUDED.record_locator,
			    source_ref_json = EXCLUDED.source_ref_json, raw_values_json = EXCLUDED.raw_values_json
			""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("plan", planId)
			.addValue("region", v.get("cnstwkRgnNm")).addValue("type", v.get("cnsttyDivNm"))
			.addValue("budget", v.get("bdgtDivCd")).addValue("place", v.get("dsgnDocRdngPlceNm"))
			.addValue("recruit", v.get("rcritRgstNo"))
			.addValue("refs", json(List.of(Map.of("observation_version", version, "api_call_id",
				source.apiCallId().toString(), "record_locator", source.locator()))))
			.addValue("call", source.apiCallId()).addValue("locator", source.locator())
			.addValue("ref", json(sourceRef(source, "/cnstwkRgnNm", null, null)))
			.addValue("raw", json(rawValues(raw))));
	}

	private void organization(String table, String parentColumn, UUID parentId, String role, String name,
		String contactName, String contactTel, String field, Source source, long version) {
		if (name == null) {
			return;
		}
		String extra = table.equals("order_plan_organization") ? ", source_organization_code" : "";
		String extraValue = table.equals("order_plan_organization") ? ", :code" : "";
		jdbc.update("""
			INSERT INTO %s (id, %s, role, source_organization_name, contact_name, contact_tel, observation_version,
			    api_call_id, record_locator, source_ref_json, source_field_path%s)
			VALUES (:id, :parent, :role, :name, :contact, :tel, :version, :call, :locator, CAST(:ref AS jsonb), :path%s)
			""".formatted(table, parentColumn, extra, extraValue), new MapSqlParameterSource()
			.addValue("id", IdGenerator.newId()).addValue("parent", parentId).addValue("role", role)
			.addValue("name", name).addValue("contact", contactName).addValue("tel", contactTel)
			.addValue("version", version).addValue("call", source.apiCallId()).addValue("locator", source.locator())
			.addValue("ref", json(sourceRef(source, field, null, null))).addValue("path", field)
			.addValue("code", null));
	}

	// ------------------------------------------------------------------ 040 근거·019/020 연결

	enum Parent {
		PRE_SPEC("pre_spec_id", "pre_spec_notice_link", "pre_spec"),
		ORDER_PLAN("order_plan_id", "order_plan_notice_link", "order_plan");

		final String column;
		final String linkTable;
		final String table;

		Parent(String column, String linkTable, String table) {
			this.column = column;
			this.linkTable = linkTable;
			this.table = table;
		}
	}

	private void linkNotices(Parent parent, UUID parentId, String rawList, Source source, long version) {
		List<NoticeNoList.Entry> entries = NoticeNoList.parse(rawList);
		Set<String> listed = new LinkedHashSet<>();
		for (NoticeNoList.Entry entry : entries) {
			Map<String, Object> values = new LinkedHashMap<>();
			values.put("source_token", entry.token()); // "token"은 인증키 이름이라 공통 검사가 거절한다
			values.put("notice_no_list_raw", rawList);
			if (entry.parsed()) {
				values.put("notice_no", entry.noticeNo());
				if (entry.noticeOrder() != null) {
					values.put("notice_order", entry.noticeOrder());
				}
				listed.add(entry.noticeNo());
			}
			Map<String, Object> raw = new LinkedHashMap<>();
			raw.put("schema_version", 1);
			raw.put("parse_status", entry.parsed() ? "SUCCEEDED" : "FAILED");
			raw.put("values", values);
			if (!entry.parsed()) {
				raw.put("error_code", "UNPARSEABLE_NOTICE_NO");
			}
			Map<String, Object> basis = new LinkedHashMap<>();
			basis.put("observation_version", version);
			if (entry.parsed()) {
				basis.put("notice_no", entry.noticeNo());
			}
			UUID evidenceId = IdGenerator.newId();
			jdbc.update("""
				INSERT INTO procurement_notice_link_evidence (id, %s, api_call_id, source_list_index, parse_status,
				    match_method, confidence, match_basis_json, record_locator, source_ref_json, raw_values_json)
				VALUES (:id, :parent, :call, :index, :status, :method, :confidence, CAST(:basis AS jsonb), :locator,
				    CAST(:ref AS jsonb), CAST(:raw AS jsonb))
				""".formatted(parent.column), new MapSqlParameterSource().addValue("id", evidenceId)
				.addValue("parent", parentId).addValue("call", source.apiCallId()).addValue("index", entry.index())
				.addValue("status", entry.parsed() ? "SUCCEEDED" : "FAILED")
				.addValue("method", entry.parsed() ? "EXACT_NOTICE_NO" : "NONE")
				.addValue("confidence", entry.parsed() ? BigDecimal.ONE : null).addValue("basis", json(basis))
				.addValue("locator", source.locator())
				.addValue("ref", json(sourceRef(source, "/bidNtceNoList", null, null)))
				.addValue("raw", json(raw)));
		}
		// 새 관측 목록에서 빠진 공고의 자동 연결은 끈다(수동 연결은 그대로)
		jdbc.update("""
			UPDATE %1$s l SET is_active = false
			FROM opportunity o
			WHERE l.%2$s = :parent AND l.is_active AND l.link_method = 'SOURCE_NOTICE_NO_LIST'
			  AND o.id = l.opportunity_id AND NOT (o.notice_no = ANY (string_to_array(:listed, ',')))
			""".formatted(parent.linkTable, parent.column), new MapSqlParameterSource().addValue("parent", parentId)
			.addValue("listed", String.join(",", listed)));
		linkPending(parent, parentId);
	}

	/** 근거는 있으나 공고가 늦게 수집돼 아직 잇지 못한 자동 연결을 잇는다. @return 새로 이은 연결 수 */
	@Transactional
	public int linkPending() {
		return linkPending(Parent.PRE_SPEC, null) + linkPending(Parent.ORDER_PLAN, null) + linkOrderPlanPreSpecs();
	}

	/**
	 * 017 발주계획 ↔ 사전규격 자동 연결(BE3 11-07 동의). 둘의 <b>현재 관측</b> 근거(040)가 같은 공고번호를 원천에서 명시할 때만
	 * 잇는다(SOURCE_NOTICE_NO_LIST, UNVERIFIED, confidence 1). 이름·금액·기관 유사로 추정하지 않는다. 더 이상 공고번호를 함께
	 * 명시하지 않게 된 자동 연결은 끈다(수동 연결은 그대로). 017은 BE3 고정 입력에 넣지 않고 139 이벤트도 내지 않는다.
	 *
	 * @return 새로 이은 연결 수
	 */
	int linkOrderPlanPreSpecs() {
		String shared = """
			SELECT op.order_plan_id, ps.pre_spec_id, op.notice_no,
			       op.evidence_id AS plan_evidence_id, ps.evidence_id AS spec_evidence_id
			FROM (SELECT e.order_plan_id, e.id AS evidence_id, e.match_basis_json ->> 'notice_no' AS notice_no
			      FROM procurement_notice_link_evidence e JOIN order_plan p ON p.id = e.order_plan_id
			      WHERE e.match_method = 'EXACT_NOTICE_NO' AND e.parse_status = 'SUCCEEDED'
			        AND (e.match_basis_json ->> 'observation_version')::bigint = p.observation_version) op
			JOIN (SELECT e.pre_spec_id, e.id AS evidence_id, e.match_basis_json ->> 'notice_no' AS notice_no
			      FROM procurement_notice_link_evidence e JOIN pre_spec s ON s.id = e.pre_spec_id
			      WHERE e.match_method = 'EXACT_NOTICE_NO' AND e.parse_status = 'SUCCEEDED'
			        AND (e.match_basis_json ->> 'observation_version')::bigint = s.observation_version) ps
			  ON ps.notice_no = op.notice_no
			""";
		// 공고번호를 더 이상 함께 명시하지 않거나, 연결은 그대로인데 근거(현재 관측의 근거 행)가 바뀐 자동 연결은 끈다.
		// 근거가 바뀐 쌍은 아래에서 새 근거로 다시 남긴다(basis_refs_json이 늘 현재 근거를 가리키게)
		jdbc.update("""
			UPDATE order_plan_pre_spec_link l SET is_active = false
			WHERE l.is_active AND l.link_method = 'SOURCE_NOTICE_NO_LIST'
			  AND NOT EXISTS (SELECT 1 FROM (%s) x WHERE x.order_plan_id = l.order_plan_id AND x.pre_spec_id = l.pre_spec_id
			                    AND x.notice_no = l.basis_refs_json -> 0 ->> 'notice_no'
			                    AND x.plan_evidence_id::text = l.basis_refs_json -> 0 ->> 'order_plan_evidence_id'
			                    AND x.spec_evidence_id::text = l.basis_refs_json -> 0 ->> 'pre_spec_evidence_id')
			""".formatted(shared), new MapSqlParameterSource());
		List<Map<String, Object>> pairs = jdbc.queryForList("""
			SELECT DISTINCT ON (x.order_plan_id, x.pre_spec_id) x.* FROM (%s) x
			WHERE NOT EXISTS (SELECT 1 FROM order_plan_pre_spec_link l
			                  WHERE l.order_plan_id = x.order_plan_id AND l.pre_spec_id = x.pre_spec_id AND l.is_active)
			ORDER BY x.order_plan_id, x.pre_spec_id, x.notice_no
			""".formatted(shared), new MapSqlParameterSource());
		int linked = 0;
		for (Map<String, Object> pair : pairs) {
			Map<String, Object> basis = new LinkedHashMap<>();
			basis.put("notice_no", pair.get("notice_no"));
			basis.put("order_plan_evidence_id", pair.get("plan_evidence_id").toString());
			basis.put("pre_spec_evidence_id", pair.get("spec_evidence_id").toString());
			linked += jdbc.update("""
				INSERT INTO order_plan_pre_spec_link (id, order_plan_id, pre_spec_id, link_method, confidence,
				    verification_status, linked_at, is_active, basis_refs_json)
				VALUES (:id, :plan, :spec, 'SOURCE_NOTICE_NO_LIST', 1, 'UNVERIFIED', now(), true, CAST(:basis AS jsonb))
				ON CONFLICT (order_plan_id, pre_spec_id) WHERE is_active DO NOTHING
				""", new MapSqlParameterSource().addValue("id", IdGenerator.newId())
				.addValue("plan", pair.get("order_plan_id")).addValue("spec", pair.get("pre_spec_id"))
				.addValue("basis", json(List.of(basis))));
		}
		return linked;
	}

	private int linkPending(Parent parent, UUID onlyParent) {
		// 현재 관측 버전의 근거만 쓴다(옛 목록으로 다시 잇지 않는다)
		List<Map<String, Object>> pending = jdbc.queryForList("""
			SELECT DISTINCT ON (e.%2$s, o.id) e.%2$s AS parent_id, o.id AS opportunity_id, e.id AS evidence_id,
			       e.api_call_id, e.match_basis_json ->> 'notice_no' AS notice_no
			FROM procurement_notice_link_evidence e
			JOIN %3$s p ON p.id = e.%2$s
			JOIN opportunity o ON o.source_system = :source AND o.notice_no = e.match_basis_json ->> 'notice_no'
			                  AND o.unit_type = 'ANNOUNCEMENT'
			WHERE e.match_method = 'EXACT_NOTICE_NO' AND e.parse_status = 'SUCCEEDED'
			  AND (e.match_basis_json ->> 'observation_version')::bigint = p.observation_version
			  AND (CAST(:only AS uuid) IS NULL OR e.%2$s = CAST(:only AS uuid))
			  AND NOT EXISTS (SELECT 1 FROM %1$s l WHERE l.%2$s = e.%2$s AND l.opportunity_id = o.id AND l.is_active)
			ORDER BY e.%2$s, o.id, e.created_at DESC
			""".formatted(parent.linkTable, parent.column, parent.table), new MapSqlParameterSource()
			.addValue("source", SOURCE_SYSTEM).addValue("only", onlyParent));
		int linked = 0;
		for (Map<String, Object> row : pending) {
			Map<String, Object> basis = new LinkedHashMap<>();
			basis.put("evidence_id", row.get("evidence_id").toString());
			basis.put("api_call_id", row.get("api_call_id").toString());
			basis.put("notice_no", row.get("notice_no"));
			linked += jdbc.update("""
				INSERT INTO %1$s (id, %2$s, opportunity_id, procurement_notice_link_evidence_id, link_method,
				    confidence, verification_status, linked_at, is_active, basis_refs_json)
				VALUES (:id, :parent, :opportunity, :evidence, 'SOURCE_NOTICE_NO_LIST', 1, 'UNVERIFIED', now(), true,
				    CAST(:basis AS jsonb))
				ON CONFLICT (%2$s, opportunity_id) WHERE is_active DO NOTHING
				""".formatted(parent.linkTable, parent.column), new MapSqlParameterSource()
				.addValue("id", IdGenerator.newId()).addValue("parent", row.get("parent_id"))
				.addValue("opportunity", row.get("opportunity_id")).addValue("evidence", row.get("evidence_id"))
				.addValue("basis", json(List.of(basis))));
		}
		return linked;
	}

	// ------------------------------------------------------------------ 도우미

	private Map<String, Object> current(String table, String where, Map<String, ?> keys) {
		List<Map<String, Object>> rows = jdbc.queryForList("""
			SELECT id, observation_version, source_refs_json -> -1 ->> 'content_hash' AS hash
			FROM %s WHERE source_system = :source AND %s FOR UPDATE
			""".formatted(table, where), new MapSqlParameterSource(keys).addValue("source", SOURCE_SYSTEM));
		return rows.isEmpty() ? null : rows.getFirst();
	}

	/** 원천 항목의 빈 값이 아닌 문자열 필드(키 정렬). 관측 해시·raw_values_json의 대상. */
	static Map<String, String> values(JsonNode item) {
		Map<String, String> values = new TreeMap<>();
		for (String name : item.propertyNames()) {
			String text = LookupJson.text(item, name);
			if (text != null) {
				values.put(name, text);
			}
		}
		return values;
	}

	private static Map<String, Object> sourceRef(Source source, String field, String hash, Long version) {
		Map<String, Object> ref = new LinkedHashMap<>();
		ref.put("schema_version", 1);
		ref.put("api_call_id", source.apiCallId().toString());
		ref.put("record_locator", source.locator());
		ref.put("source_field_path", field);
		ref.put("page_no", source.pageNo());
		ref.put("item_index", source.itemIndex());
		if (hash != null) {
			ref.put("content_hash", hash);
		}
		if (version != null) {
			ref.put("observation_version", version);
		}
		return ref;
	}

	private static Map<String, Object> rawValues(Map<String, ?> values) {
		Map<String, Object> raw = new LinkedHashMap<>();
		raw.put("schema_version", 1);
		raw.put("parse_status", "SUCCEEDED");
		raw.put("source_format", "json");
		raw.put("values", values);
		return raw;
	}

	static String procurementMethod(String raw) {
		if (raw == null) {
			return "UNKNOWN";
		}
		return switch (raw.strip()) {
			case "중앙조달" -> "CENTRAL";
			case "자체조달" -> "SELF";
			default -> "UNKNOWN";
		};
	}

	static BigDecimal amount(String raw) {
		if (raw == null) {
			return null;
		}
		try {
			BigDecimal value = new BigDecimal(raw.replace(",", "").strip());
			return value.signum() < 0 ? null : value;
		} catch (NumberFormatException e) {
			return null;
		}
	}

	static Integer integer(String raw, int min, int max) {
		if (raw == null) {
			return null;
		}
		try {
			int value = Integer.parseInt(raw.strip());
			return value < min || value > max ? null : value;
		} catch (NumberFormatException e) {
			return null;
		}
	}

	static Boolean yesNo(String raw) {
		if ("Y".equalsIgnoreCase(raw)) {
			return true;
		}
		return "N".equalsIgnoreCase(raw) ? false : null;
	}

	/** 원천 일시(한국 시각) → timestamptz. 형식이 다르면 null(추정하지 않음). */
	static Timestamp time(String raw) {
		if (raw == null) {
			return null;
		}
		for (DateTimeFormatter format : DATE_TIMES) {
			try {
				return Timestamp.from(LocalDateTime.parse(raw, format).atZone(SOURCE_ZONE).toInstant());
			} catch (DateTimeParseException ignored) {
				// 다음 형식
			}
		}
		try {
			return Timestamp.from(LocalDate.parse(raw).atStartOfDay(SOURCE_ZONE).toInstant());
		} catch (DateTimeParseException e) {
			return null;
		}
	}

	private String json(Object value) {
		return jsonMapper.writeValueAsString(value);
	}

	private static Map<String, String[]> amounts() {
		Map<String, String[]> map = new LinkedHashMap<>();
		map.put("sumOrderAmt", new String[] {"SUM_ORDER", "KRW"});
		map.put("orderContrctAmt", new String[] {"CONTRACT", "KRW"});
		map.put("orderGovsplyMtrcst", new String[] {"GOVERNMENT_SUPPLY_MATERIAL", "KRW"});
		map.put("orderEtcAmt", new String[] {"ETC", "KRW"});
		map.put("orderThtmContrctAmt", new String[] {"THIS_YEAR_CONTRACT", "KRW"});
		map.put("orderNtntrsAuxAmt", new String[] {"NATIONAL_SUBSIDY", "KRW"});
		map.put("sumOrderDolAmt", new String[] {"SUM_ORDER_USD", "USD"});
		return Map.copyOf(map);
	}
}

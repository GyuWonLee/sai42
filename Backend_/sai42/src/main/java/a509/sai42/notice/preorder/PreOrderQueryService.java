package a509.sai42.notice.preorder;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.response.CursorPage;
import a509.sai42.common.response.ErrorBody.FieldErrorDetail;
import a509.sai42.notice.query.NoticeQueryService;

/**
 * 사전 탐색 정보(사전규격·발주계획) 조회(NTC-009). 본공고 추천 판정과 섞지 않는 별도 목록이다.
 *
 * <ul>
 *   <li>목록은 최신 등록·공개순, cursor는 다음 위치(offset) 숫자 문자열이다. 원천이 기간 재조회로 계속 쌓이는 자료라
 *       정렬 키 기반 cursor 대신 단순 위치를 쓴다(목록 사이에 새 자료가 들어오면 겹칠 수 있음).</li>
 *   <li>값은 현재(마지막) 관측 기준이다. 기관·첨부·금액은 현재 observation_version의 행만 보여 준다.</li>
 *   <li>본공고 연결은 활성(is_active) 연결만, 원천 공고번호 목록으로 이은 자동 연결과 수동 연결을 함께 보여 준다.</li>
 * </ul>
 */
@Service
public class PreOrderQueryService {

	private final NamedParameterJdbcTemplate jdbc;
	private final NoticeQueryService notices;

	public PreOrderQueryService(NamedParameterJdbcTemplate jdbc, NoticeQueryService notices) {
		this.jdbc = jdbc;
		this.notices = notices;
	}

	// ------------------------------------------------------------------ 사전규격

	private static final String PRE_SPEC_COLUMNS = """
		s.id, s.registration_no, s.product_classification_name, s.business_division_name, s.reference_no,
		s.assigned_budget, s.received_at, s.opinion_deadline_at, s.is_software_business, s.source_registered_at,
		s.source_changed_at, s.observation_version, s.raw_values_json -> 'values' ->> 'bidNtceNoList' AS notice_no_list,
		(SELECT o.source_organization_name FROM pre_spec_organization o WHERE o.pre_spec_id = s.id
		   AND o.observation_version = s.observation_version AND o.role = 'NOTICE_AGENCY' LIMIT 1) AS notice_agency,
		(SELECT o.source_organization_name FROM pre_spec_organization o WHERE o.pre_spec_id = s.id
		   AND o.observation_version = s.observation_version AND o.role = 'DEMAND_AGENCY' LIMIT 1) AS demand_agency
		""";

	@Transactional(readOnly = true)
	public CursorPage<PreSpecItem> preSpecs(String keyword, String cursor, int size) {
		int offset = offset(cursor);
		MapSqlParameterSource p = new MapSqlParameterSource().addValue("kw", like(keyword))
			.addValue("limit", size + 1).addValue("offset", offset);
		List<PreSpecItem> rows = jdbc.query("""
			SELECT %s FROM pre_spec s
			WHERE CAST(:kw AS text) IS NULL OR s.product_classification_name ILIKE CAST(:kw AS text) ESCAPE '\\'
			   OR s.registration_no ILIKE CAST(:kw AS text) ESCAPE '\\'
			ORDER BY coalesce(s.source_registered_at, s.created_at) DESC, s.id DESC
			LIMIT :limit OFFSET :offset
			""".formatted(PRE_SPEC_COLUMNS), p, (rs, n) -> preSpecItem(rs));
		return page(withLinks(rows), size, offset);
	}

	@Transactional(readOnly = true)
	public PreSpecDetail preSpec(UUID id) {
		List<PreSpecItem> rows = jdbc.query("SELECT %s FROM pre_spec s WHERE s.id = :id".formatted(PRE_SPEC_COLUMNS),
			new MapSqlParameterSource("id", id), (rs, n) -> preSpecItem(rs));
		if (rows.isEmpty()) {
			throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);
		}
		PreSpecItem item = withLinks(rows).getFirst();
		List<Attachment> attachments = jdbc.query("""
			SELECT a.attachment_seq, a.source_url, d.download_status
			FROM pre_spec_attachment a JOIN pre_spec s ON s.id = a.pre_spec_id
			LEFT JOIN pre_spec_documents d ON d.pre_spec_attachment_id = a.id
			WHERE a.pre_spec_id = :id AND a.observation_version = s.observation_version ORDER BY a.attachment_seq
			""", new MapSqlParameterSource("id", id), (rs, n) -> new Attachment(rs.getInt(1), rs.getString(2), rs.getString(3)));
		Map<String, Object> extra = jdbc.queryForMap("""
			SELECT reference_no, is_software_business, raw_values_json -> 'values' ->> 'bidNtceNoList' AS notice_no_list
			FROM pre_spec WHERE id = :id
			""", new MapSqlParameterSource("id", id));
		return new PreSpecDetail(item, (String) extra.get("reference_no"), (Boolean) extra.get("is_software_business"),
			(String) extra.get("notice_no_list"), attachments, linkedNotices(PreOrderWriter.Parent.PRE_SPEC, id),
			related("SELECT order_plan_id FROM order_plan_pre_spec_link WHERE pre_spec_id = :id AND is_active", id));
	}

	// ------------------------------------------------------------------ 발주계획

	private static final String ORDER_PLAN_COLUMNS = """
		p.id, p.plan_unified_no, p.plan_sequence, p.business_name, p.business_division_name, p.business_type_name,
		p.plan_year, p.plan_month, p.procurement_method, p.contract_method_name, p.published_at, p.source_changed_at,
		p.is_notice_published, p.has_attachment, p.detail_url, p.observation_version,
		(SELECT o.source_organization_name FROM order_plan_organization o WHERE o.order_plan_id = p.id
		   AND o.observation_version = p.observation_version AND o.role = 'DEMAND_AGENCY' LIMIT 1) AS demand_agency,
		(SELECT a.amount FROM order_plan_amount a WHERE a.order_plan_id = p.id
		   AND a.observation_version = p.observation_version AND a.amount_type = 'SUM_ORDER' LIMIT 1) AS total_amount
		""";

	@Transactional(readOnly = true)
	public CursorPage<OrderPlanItem> orderPlans(String keyword, String cursor, int size) {
		int offset = offset(cursor);
		MapSqlParameterSource p = new MapSqlParameterSource().addValue("kw", like(keyword))
			.addValue("limit", size + 1).addValue("offset", offset);
		List<OrderPlanItem> rows = jdbc.query("""
			SELECT %s FROM order_plan p
			WHERE CAST(:kw AS text) IS NULL OR p.business_name ILIKE CAST(:kw AS text) ESCAPE '\\'
			   OR p.plan_unified_no ILIKE CAST(:kw AS text) ESCAPE '\\'
			ORDER BY coalesce(p.published_at, p.created_at) DESC, p.id DESC
			LIMIT :limit OFFSET :offset
			""".formatted(ORDER_PLAN_COLUMNS), p, (rs, n) -> orderPlanItem(rs));
		return page(withPlanLinks(rows), size, offset);
	}

	@Transactional(readOnly = true)
	public OrderPlanDetail orderPlan(UUID id) {
		List<OrderPlanItem> rows = jdbc.query("SELECT %s FROM order_plan p WHERE p.id = :id"
			.formatted(ORDER_PLAN_COLUMNS), new MapSqlParameterSource("id", id), (rs, n) -> orderPlanItem(rs));
		if (rows.isEmpty()) {
			throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);
		}
		OrderPlanItem item = withPlanLinks(rows).getFirst();
		MapSqlParameterSource byId = new MapSqlParameterSource("id", id);
		Map<String, Object> extra = jdbc.queryForMap("""
			SELECT specification_text, usage_text, remarks, notice_no_list_raw FROM order_plan WHERE id = :id
			""", byId);
		List<Amount> amounts = jdbc.query("""
			SELECT a.amount_type, a.amount, a.amount_raw, a.currency FROM order_plan_amount a
			JOIN order_plan p ON p.id = a.order_plan_id AND a.observation_version = p.observation_version
			WHERE a.order_plan_id = :id ORDER BY a.amount_type
			""", byId, (rs, n) -> new Amount(rs.getString(1), rs.getBigDecimal(2), rs.getString(3), rs.getString(4)));
		List<SpecItem> specItems = jdbc.query("""
			SELECT i.item_name, i.item_contents FROM order_plan_spec_item i
			JOIN order_plan p ON p.id = i.order_plan_id AND i.observation_version = p.observation_version
			WHERE i.order_plan_id = :id ORDER BY i.item_order
			""", byId, (rs, n) -> new SpecItem(rs.getString(1), rs.getString(2)));
		List<Product> products = jdbc.query("""
			SELECT i.product_classification_no, i.product_classification_name, i.detail_product_no,
			       i.detail_product_name, i.quantity_text, i.unit FROM order_plan_product i
			JOIN order_plan p ON p.id = i.order_plan_id AND i.observation_version = p.observation_version
			WHERE i.order_plan_id = :id ORDER BY i.item_order
			""", byId, (rs, n) -> new Product(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
			rs.getString(5), rs.getString(6)));
		return new OrderPlanDetail(item, (String) extra.get("specification_text"), (String) extra.get("usage_text"),
			(String) extra.get("remarks"), (String) extra.get("notice_no_list_raw"), amounts, specItems, products,
			linkedNotices(PreOrderWriter.Parent.ORDER_PLAN, id),
			related("SELECT pre_spec_id FROM order_plan_pre_spec_link WHERE order_plan_id = :id AND is_active", id));
	}

	// ------------------------------------------------------------------ 공고 → 사전 탐색 정보

	@Transactional(readOnly = true)
	public NoticePreOrders forNotice(UUID userId, UUID noticeId) {
		notices.get(userId, noticeId); // 공고 존재·공개 여부 확인(없으면 404)
		MapSqlParameterSource p = new MapSqlParameterSource("notice", noticeId);
		List<PreSpecItem> specs = jdbc.query("""
			SELECT %s FROM pre_spec s
			WHERE EXISTS (SELECT 1 FROM pre_spec_notice_link l WHERE l.pre_spec_id = s.id AND l.opportunity_id = :notice
			              AND l.is_active)
			ORDER BY coalesce(s.source_registered_at, s.created_at) DESC, s.id DESC
			""".formatted(PRE_SPEC_COLUMNS), p, (rs, n) -> preSpecItem(rs));
		List<OrderPlanItem> plans = jdbc.query("""
			SELECT %s FROM order_plan p
			WHERE EXISTS (SELECT 1 FROM order_plan_notice_link l WHERE l.order_plan_id = p.id
			              AND l.opportunity_id = :notice AND l.is_active)
			ORDER BY coalesce(p.published_at, p.created_at) DESC, p.id DESC
			""".formatted(ORDER_PLAN_COLUMNS), p, (rs, n) -> orderPlanItem(rs));
		return new NoticePreOrders(noticeId, withLinks(specs), withPlanLinks(plans));
	}

	// ------------------------------------------------------------------ 도우미

	/** 017 활성 연결의 상대 id(하나의 UUID 칸을 고르는 SQL, 파라미터 :id). */
	private List<UUID> related(String sql, UUID id) {
		return jdbc.queryForList(sql + " ORDER BY linked_at", new MapSqlParameterSource("id", id), UUID.class);
	}

	private List<LinkedNotice> linkedNotices(PreOrderWriter.Parent parent, UUID id) {
		return jdbc.query("""
			SELECT l.opportunity_id, o.notice_no, l.link_method, l.verification_status, l.linked_at
			FROM %s l JOIN opportunity o ON o.id = l.opportunity_id
			WHERE l.%s = :id AND l.is_active ORDER BY l.linked_at, o.notice_no
			""".formatted(parent.linkTable, parent.column), new MapSqlParameterSource("id", id),
			(rs, n) -> new LinkedNotice(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
				rs.getString(4), instant(rs, 5)));
	}

	private List<PreSpecItem> withLinks(List<PreSpecItem> rows) {
		Map<UUID, List<UUID>> links = links(PreOrderWriter.Parent.PRE_SPEC, rows.stream().map(PreSpecItem::id).toList());
		return rows.stream().map(r -> r.withNotices(links.getOrDefault(r.id(), List.of()))).toList();
	}

	private List<OrderPlanItem> withPlanLinks(List<OrderPlanItem> rows) {
		Map<UUID, List<UUID>> links = links(PreOrderWriter.Parent.ORDER_PLAN,
			rows.stream().map(OrderPlanItem::id).toList());
		return rows.stream().map(r -> r.withNotices(links.getOrDefault(r.id(), List.of()))).toList();
	}

	private Map<UUID, List<UUID>> links(PreOrderWriter.Parent parent, List<UUID> ids) {
		Map<UUID, List<UUID>> links = new LinkedHashMap<>();
		if (ids.isEmpty()) {
			return links;
		}
		jdbc.query("""
			SELECT %2$s, opportunity_id FROM %1$s WHERE %2$s IN (:ids) AND is_active ORDER BY linked_at
			""".formatted(parent.linkTable, parent.column), new MapSqlParameterSource("ids", ids), rs -> {
			links.computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>())
				.add(rs.getObject(2, UUID.class));
		});
		return links;
	}

	private static PreSpecItem preSpecItem(ResultSet rs) throws SQLException {
		return new PreSpecItem("PRE_SPEC", rs.getObject("id", UUID.class), rs.getString("registration_no"),
			rs.getString("product_classification_name"), rs.getString("business_division_name"),
			rs.getString("notice_agency"), rs.getString("demand_agency"), rs.getBigDecimal("assigned_budget"),
			instant(rs, "received_at"), instant(rs, "opinion_deadline_at"), instant(rs, "source_registered_at"),
			instant(rs, "source_changed_at"), List.of());
	}

	private static OrderPlanItem orderPlanItem(ResultSet rs) throws SQLException {
		return new OrderPlanItem("ORDER_PLAN", rs.getObject("id", UUID.class), rs.getString("plan_unified_no"),
			rs.getString("plan_sequence"), rs.getString("business_name"), rs.getString("business_division_name"),
			rs.getString("business_type_name"), rs.getString("demand_agency"),
			(Integer) rs.getObject("plan_year"), (Integer) rs.getObject("plan_month"),
			rs.getString("procurement_method"), rs.getString("contract_method_name"),
			rs.getBigDecimal("total_amount"), instant(rs, "published_at"), instant(rs, "source_changed_at"),
			(Boolean) rs.getObject("is_notice_published"), (Boolean) rs.getObject("has_attachment"),
			rs.getString("detail_url"), List.of());
	}

	private static Instant instant(ResultSet rs, String column) throws SQLException {
		java.sql.Timestamp t = rs.getTimestamp(column);
		return t == null ? null : t.toInstant();
	}

	private static Instant instant(ResultSet rs, int column) throws SQLException {
		java.sql.Timestamp t = rs.getTimestamp(column);
		return t == null ? null : t.toInstant();
	}

	private static <T> CursorPage<T> page(List<T> rows, int size, int offset) {
		boolean hasNext = rows.size() > size;
		List<T> items = hasNext ? rows.subList(0, size) : rows;
		return new CursorPage<>(items, hasNext ? String.valueOf(offset + size) : null, hasNext);
	}

	private static int offset(String cursor) {
		if (cursor == null || cursor.isBlank()) {
			return 0;
		}
		try {
			int offset = Integer.parseInt(cursor);
			if (offset < 0 || offset > 100_000) {
				throw new NumberFormatException();
			}
			return offset;
		} catch (NumberFormatException e) {
			throw new BusinessException(CommonErrorCode.VALIDATION_ERROR, CommonErrorCode.VALIDATION_ERROR.message(),
				List.of(new FieldErrorDetail("cursor", "올바르지 않은 cursor입니다.")));
		}
	}

	private static String like(String keyword) {
		if (keyword == null || keyword.isBlank()) {
			return null;
		}
		return "%" + keyword.strip().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
	}

	// ------------------------------------------------------------------ 응답

	/**
	 * @param kind            항상 PRE_SPEC(본공고와 구분 표시용)
	 * @param title           사전규격 품명(원천 prdctClsfcNoNm, 사업명 역할)
	 * @param linkedNoticeIds 활성 연결된 본공고 id(공고 상세 API의 noticeId)
	 */
	public record PreSpecItem(String kind, UUID id, String registrationNo, String title, String businessDivisionName,
							  String noticeAgencyName, String demandAgencyName, BigDecimal assignedBudget,
							  Instant receivedAt, Instant opinionDeadlineAt, Instant registeredAt, Instant changedAt,
							  List<UUID> linkedNoticeIds) {

		PreSpecItem withNotices(List<UUID> ids) {
			return new PreSpecItem(kind, id, registrationNo, title, businessDivisionName, noticeAgencyName,
				demandAgencyName, assignedBudget, receivedAt, opinionDeadlineAt, registeredAt, changedAt, List.copyOf(ids));
		}
	}

	/** @param relatedOrderPlanIds 같은 공고번호를 원천에서 함께 명시한 발주계획(017 자동 연결) */
	public record PreSpecDetail(PreSpecItem summary, String referenceNo, Boolean softwareBusiness,
								String noticeNoListRaw, List<Attachment> attachments, List<LinkedNotice> notices,
								List<UUID> relatedOrderPlanIds) {
	}

	/**
	 * @param procurementMethod CENTRAL(중앙조달)·SELF(자체조달)·UNKNOWN
	 * @param totalAmount       발주 합계 금액(원천 sumOrderAmt, 원). 없으면 null
	 */
	public record OrderPlanItem(String kind, UUID id, String planUnifiedNo, String planSequence, String businessName,
								String businessDivisionName, String businessTypeName, String demandAgencyName,
								Integer planYear, Integer planMonth, String procurementMethod,
								String contractMethodName, BigDecimal totalAmount, Instant publishedAt,
								Instant changedAt, Boolean noticePublished, Boolean hasAttachment, String detailUrl,
								List<UUID> linkedNoticeIds) {

		OrderPlanItem withNotices(List<UUID> ids) {
			return new OrderPlanItem(kind, id, planUnifiedNo, planSequence, businessName, businessDivisionName,
				businessTypeName, demandAgencyName, planYear, planMonth, procurementMethod, contractMethodName,
				totalAmount, publishedAt, changedAt, noticePublished, hasAttachment, detailUrl, List.copyOf(ids));
		}
	}

	/** @param relatedPreSpecIds 같은 공고번호를 원천에서 함께 명시한 사전규격(017 자동 연결) */
	public record OrderPlanDetail(OrderPlanItem summary, String specificationText, String usageText, String remarks,
								  String noticeNoListRaw, List<Amount> amounts, List<SpecItem> specItems,
								  List<Product> products, List<LinkedNotice> notices, List<UUID> relatedPreSpecIds) {
	}

	/** @param downloadStatus 서버 저장 상태(PENDING·DOWNLOADED·URL_INVALID·FAILED), 아직 다운로드 대상이 아니면 null */
	public record Attachment(int seq, String url, String downloadStatus) {
	}

	public record Amount(String type, BigDecimal amount, String raw, String currency) {
	}

	public record SpecItem(String name, String contents) {
	}

	public record Product(String classificationNo, String classificationName, String detailNo, String detailName,
						  String quantity, String unit) {
	}

	/**
	 * @param linkMethod SOURCE_NOTICE_NO_LIST(원천이 공고번호를 명시) 또는 MANUAL
	 */
	public record LinkedNotice(UUID noticeId, String noticeNo, String linkMethod, String verificationStatus,
							   Instant linkedAt) {
	}

	public record NoticePreOrders(UUID noticeId, List<PreSpecItem> preSpecs, List<OrderPlanItem> orderPlans) {
	}
}

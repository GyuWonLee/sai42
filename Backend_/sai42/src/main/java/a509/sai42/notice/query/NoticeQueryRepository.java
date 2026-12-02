package a509.sai42.notice.query;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import a509.sai42.notice.status.NoticeStatus;

/**
 * 공고 목록·상세 조회 SQL(API 7.1·7.2, ERD 002·003).
 *
 * <ul>
 *   <li>공개 대상 = {@code unit_type = ANNOUNCEMENT} 공고의 <b>최신 FINALIZED 003</b>(ERD 4.1 v_latest_revision과 같은 규칙:
 *       revision_no 최대, DRAFT 제외). 취소 공고는 제외하지 않는다(7.2: 취소 공고 상세 허용, 7.1: status CANCELLED).</li>
 *   <li>API status는 7.1 우선순위 표를 SQL CASE로 계산한다(필터·정렬에 쓰기 위해). 대표 마감은 {@code deadlines} CTE 한 곳에서
 *       만들며, 후보·필수 판정 정책(3.12) 합의 전이라 NULL(미확정)이다. 정책이 확정되면 그 CTE만 교체한다.</li>
 *   <li>키셋 cursor: 정렬 키(NULLS LAST) + 공고 id 오름차순. 같은 정렬 키·null 키도 중복·누락 없이 잇는다.</li>
 * </ul>
 */
@Repository
public class NoticeQueryRepository {

	private static final String BASE = """
		WITH latest AS (
		    SELECT DISTINCT ON (r.opportunity_id) r.opportunity_id, r.id AS revision_id, r.revision_no,
		           r.source_notice_order, r.notice_title, r.business_division_name, r.notice_published_at, r.updated_at
		    FROM opportunity_revision r
		    WHERE r.revision_status = 'FINALIZED'
		    ORDER BY r.opportunity_id, r.revision_no DESC
		), deadlines AS (
		    -- 대표 마감 v1(notice-deadline/v1, BE2 잠정): 123의 필수 마감 후보(입찰 마감) 중 가장 이른 ends_at.
		    -- 필수 후보가 없거나 하나라도 시각을 읽지 못했으면 NULL(미확정 → UNKNOWN). 다른 후보로 대신 고르지 않는다
		    SELECT l.revision_id,
		           CASE WHEN count(d.id) > 0 AND bool_and(d.interpretation_status = 'SUCCEEDED' AND d.ends_at IS NOT NULL)
		                THEN min(d.ends_at) END AS effective_deadline
		    FROM latest l
		    LEFT JOIN opportunity_deadlines d ON d.opportunity_revision_id = l.revision_id AND d.is_required IS TRUE
		         AND d.requirement_policy_version = 'notice-deadline/v1'
		    GROUP BY l.revision_id
		), amounts AS (
		    -- 추정금액 = 025 ESTIMATED_PRICE(원천 presmptPrce). 배정예산·VAT로 대체하지 않는다. 행이 없거나 숫자로 못 읽었으면 NULL
		    SELECT l.revision_id, a.amount, a.currency FROM latest l
		    LEFT JOIN LATERAL (
		        SELECT na.amount, na.currency FROM notice_amount na
		        WHERE na.opportunity_revision_id = l.revision_id AND na.amount_type = 'ESTIMATED_PRICE'
		        ORDER BY na.canonical_item_id LIMIT 1) a ON true
		), organizations AS (
		    -- 기관 = 024 NOTICE_AGENCY(원천 ntceInsttNm)의 이 공고 원문 이름. 수요기관으로 대체하지 않는다. 행이 없으면 NULL
		    SELECT l.revision_id, g.source_organization_name AS organization_name FROM latest l
		    LEFT JOIN LATERAL (
		        SELECT n.source_organization_name FROM notice_organization n
		        WHERE n.opportunity_revision_id = l.revision_id AND n.role = 'NOTICE_AGENCY'
		        ORDER BY n.canonical_item_id LIMIT 1) g ON true
		), listed AS (
		    SELECT o.id, o.notice_no, o.record_status, l.revision_id, l.revision_no, l.source_notice_order,
		           l.notice_title, l.business_division_name, l.notice_published_at, l.updated_at,
		           d.effective_deadline, a.amount,
		           -- 통화: 저장값(025) 그대로, 비어 있으면 나라장터(G2B) 출처만 응답에서 KRW(원천 규칙, BE3 11-12 합의 — 저장 값은 그대로)
		           CASE WHEN a.amount IS NOT NULL AND a.currency IS NULL AND o.source_system = 'G2B' THEN 'KRW'
		                ELSE a.currency END AS amount_currency, g.organization_name,
		           CASE WHEN o.record_status = 'CANCELLED' THEN 'CANCELLED'
		                WHEN d.effective_deadline IS NULL THEN 'UNKNOWN'
		                WHEN CAST(:now AS timestamptz) < d.effective_deadline THEN 'OPEN'
		                ELSE 'CLOSED' END AS api_status,
		           -- 정정 여부 v1(BE2 잠정 2026-11-06): 공개 버전이 2개 이상이거나 현재 차수가 000이 아님(정정공고는 차수가 오른다)
		           ((SELECT count(*) FROM opportunity_revision x
		             WHERE x.opportunity_id = o.id AND x.revision_status = 'FINALIZED') > 1
		            OR (l.source_notice_order ~ '^[0-9]+$' AND CAST(l.source_notice_order AS numeric) > 0)) AS corrected
		    FROM opportunity o
		    JOIN latest l ON l.opportunity_id = o.id
		    JOIN deadlines d ON d.revision_id = l.revision_id
		    JOIN amounts a ON a.revision_id = l.revision_id
		    JOIN organizations g ON g.revision_id = l.revision_id
		    WHERE o.unit_type = 'ANNOUNCEMENT'
		)
		""";

	private final NamedParameterJdbcTemplate jdbc;

	public NoticeQueryRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * @param limit 가져올 최대 행 수(호출자가 size+1을 넘겨 hasNext를 판단)
	 */
	public List<Row> findList(Criteria criteria, Instant now, int limit) {
		Objects.requireNonNull(criteria, "criteria");
		MapSqlParameterSource params = new MapSqlParameterSource().addValue("now", Timestamp.from(now))
			.addValue("limit", limit);
		List<String> where = new ArrayList<>();
		if (criteria.keyword() != null) {
			where.add("notice_title ILIKE :keyword ESCAPE '\\'");
			params.addValue("keyword", "%" + escapeLike(criteria.keyword()) + "%");
		}
		if (!criteria.statuses().isEmpty()) {
			where.add("api_status IN (:statuses)");
			params.addValue("statuses", criteria.statuses().stream().map(Enum::name).toList());
		}
		if (criteria.deadlineFrom() != null) {
			where.add("effective_deadline >= :deadlineFrom");
			params.addValue("deadlineFrom", Timestamp.from(criteria.deadlineFrom()));
		}
		if (criteria.deadlineToExclusive() != null) {
			where.add("effective_deadline < :deadlineTo");
			params.addValue("deadlineTo", Timestamp.from(criteria.deadlineToExclusive()));
		}
		if (!criteria.regions().isEmpty()) {
			// 참가 가능 지역(NTC-008): 선택한 시·도(또는 하위 지역)가 020에 있거나, 조건 조회로 지역 제한 없음(EMPTY)이 확인된 공고.
			// 확인되지 않은 공고(제한 조건 저장 전 버전 등)는 추측하지 않고 뺀다
			where.add("""
				(EXISTS (SELECT 1 FROM notice_region_limit rl
				         WHERE rl.opportunity_revision_id = listed.revision_id
				           AND rl.region_name LIKE ANY (ARRAY[:regionPatterns]))
				 OR EXISTS (SELECT 1 FROM opportunity_revision rr
				            WHERE rr.id = listed.revision_id
				              AND rr.input_components_json -> 'components' -> 'participation_region' ->> 'status' = 'EMPTY'))
				""");
			params.addValue("regionPatterns", NoticeRegions.likePatterns(criteria.regions()));
		}
		if (!criteria.scopes().isEmpty()) {
			// 서비스 범위(NTC-002 v1, 124). 분류되지 않은 버전은 추측하지 않고 뺀다
			where.add("""
				EXISTS (SELECT 1 FROM opportunity_classifications sc
				        WHERE sc.opportunity_revision_id = listed.revision_id AND sc.scope_status IN (:scopes))
				""");
			params.addValue("scopes", criteria.scopes().stream().map(Enum::name).toList());
		}
		if (!criteria.industries().isEmpty()) {
			// TECH 관심 분야(124 범위 안 코드): 같은 코드, 선택한 그룹의 세부, 선택한 세부의 그룹만 판단 — 추천 필터와 같은 규칙
			where.add("""
				EXISTS (SELECT 1 FROM opportunity_classifications ic
				        CROSS JOIN LATERAL jsonb_array_elements(ic.business_field_codes_json) e
				        WHERE ic.opportunity_revision_id = listed.revision_id AND ic.scope_status = 'IN_SERVICE_SCOPE'
				          AND (e ->> 'code' IN (:industries) OR e ->> 'parentCode' IN (:industries)
				               OR (e ->> 'parentCode' IS NULL AND e ->> 'code' IN (
				                   SELECT p.field_code FROM business_fields f JOIN business_fields p ON p.id = f.parent_field_id
				                   WHERE f.field_code IN (:industries)))))
				""");
			params.addValue("industries", criteria.industries());
		}
		SortSpec sort = SortSpec.of(criteria.sort());
		if (criteria.after() != null) {
			where.add(sort.keysetPredicate(criteria.after(), params));
		}
		String sql = BASE + "SELECT * FROM listed" + (where.isEmpty() ? "" : " WHERE " + String.join(" AND ", where))
			+ " ORDER BY " + sort.orderBy() + " LIMIT :limit";
		return jdbc.query(sql, params, NoticeQueryRepository::row);
	}

	/** 공고의 현재 공개 버전(최신 FINALIZED). 없으면 empty(공고가 없거나 FINALIZED 버전 없음). */
	public Optional<Row> findCurrent(UUID noticeId, Instant now) {
		return jdbc.query(BASE + "SELECT * FROM listed WHERE id = :id",
			new MapSqlParameterSource().addValue("now", Timestamp.from(now)).addValue("id", noticeId),
			NoticeQueryRepository::row).stream().findFirst();
	}

	/**
	 * 여러 공고의 현재 공개 버전 행을 한 번에 읽는다(저장 목록·준비 현황의 상태·대표 마감, SAV-003·PRE-006). 공개 버전이 없거나
	 * 공고(ANNOUNCEMENT)가 아닌 id는 결과에 없다.
	 */
	public List<Row> findCurrentAll(java.util.Collection<UUID> noticeIds, Instant now) {
		if (noticeIds.isEmpty()) {
			return List.of();
		}
		return jdbc.query(BASE + "SELECT * FROM listed WHERE id IN (:ids)",
			new MapSqlParameterSource().addValue("now", Timestamp.from(now)).addValue("ids", noticeIds),
			NoticeQueryRepository::row);
	}

	/** 공고 버전(003)의 확정 시각. 확정 전이거나 없는 버전은 결과에 없다. */
	public java.util.Map<UUID, Instant> findFinalizedAt(java.util.Collection<UUID> revisionIds) {
		java.util.Map<UUID, Instant> result = new java.util.HashMap<>();
		if (revisionIds.isEmpty()) {
			return result;
		}
		jdbc.query("""
			SELECT id, finalized_at FROM opportunity_revision
			WHERE id IN (:ids) AND revision_status = 'FINALIZED'
			""", new MapSqlParameterSource("ids", revisionIds), rs -> {
			result.put(rs.getObject("id", UUID.class), rs.getTimestamp("finalized_at").toInstant());
		});
		return result;
	}

	/** 사용자가 그 기업 문맥에서 숨긴 공고(149 is_hidden). */
	public java.util.Set<UUID> findHidden(UUID userId, UUID companyId, java.util.Collection<UUID> noticeIds) {
		if (noticeIds.isEmpty()) {
			return java.util.Set.of();
		}
		return new java.util.HashSet<>(jdbc.queryForList("""
			SELECT opportunity_id FROM user_notice_states
			WHERE user_id = :user AND company_id = :company AND is_hidden AND opportunity_id IN (:ids)
			""", new MapSqlParameterSource("user", userId).addValue("company", companyId).addValue("ids", noticeIds),
			UUID.class));
	}

	/** 002 공고(ANNOUNCEMENT) 존재 여부. 공개 버전 유무와 무관하다. */
	public boolean existsAnnouncement(UUID noticeId) {
		Integer count = jdbc.queryForObject(
			"SELECT count(*) FROM opportunity WHERE id = :id AND unit_type = 'ANNOUNCEMENT'",
			new MapSqlParameterSource("id", noticeId), Integer.class);
		return count != null && count > 0;
	}

	/**
	 * 공고(ANNOUNCEMENT)에 연결된 신청 단위(APPLICATION_UNIT) — ERD 4.3 v_opportunity_application_units와 같은 연결:
	 * 신청 단위의 최신 FINALIZED 버전의 {@code parent_opportunity_revision_id}가 이 공고의 버전을 가리킨다.
	 * FINALIZED 버전이 없는 신청 단위는 분석·준비 대상이 아니므로 넣지 않는다. 원천 단위 키·id 순.
	 */
	public List<UnitRow> findApplicationUnits(UUID noticeId) {
		return jdbc.query("""
			SELECT c.id, c.source_unit_key, c.record_status, cr.id AS revision_id, cr.source_notice_order, cr.notice_title
			FROM opportunity c
			JOIN LATERAL (SELECT r.id, r.source_notice_order, r.notice_title, r.parent_opportunity_revision_id
			              FROM opportunity_revision r
			              WHERE r.opportunity_id = c.id AND r.revision_status = 'FINALIZED'
			              ORDER BY r.revision_no DESC LIMIT 1) cr ON true
			JOIN opportunity_revision pr ON pr.id = cr.parent_opportunity_revision_id
			WHERE c.unit_type = 'APPLICATION_UNIT' AND pr.opportunity_id = :id
			ORDER BY c.source_unit_key, c.id
			""", new MapSqlParameterSource("id", noticeId), (rs, i) -> new UnitRow(rs.getObject("id", UUID.class),
			rs.getObject("revision_id", UUID.class), rs.getString("source_notice_order"), rs.getString("source_unit_key"),
			rs.getString("notice_title"), rs.getString("record_status")));
	}

	/** 공고 버전의 서비스 범위 분류(124). 분류 전이면 empty. 관심 분야는 코드만(저장 순서). */
	public java.util.Optional<NoticeViews.ServiceScope> findServiceScope(UUID revisionId) {
		return java.util.Optional.ofNullable(findServiceScopes(List.of(revisionId)).get(revisionId));
	}

	/** 여러 공고 버전의 서비스 범위 분류(목록 한 페이지). 분류 전인 버전은 결과에 없다. */
	public java.util.Map<UUID, NoticeViews.ServiceScope> findServiceScopes(java.util.Collection<UUID> revisionIds) {
		java.util.Map<UUID, NoticeViews.ServiceScope> scopes = new java.util.HashMap<>();
		if (revisionIds.isEmpty()) {
			return scopes;
		}
		jdbc.query("""
			SELECT opportunity_revision_id, scope_status, classification_reason, rules_version,
			       ARRAY(SELECT e ->> 'code' FROM jsonb_array_elements(business_field_codes_json) WITH ORDINALITY AS t(e, n)
			             ORDER BY n) AS codes
			FROM opportunity_classifications WHERE opportunity_revision_id IN (:revs)
			""", new MapSqlParameterSource("revs", revisionIds), rs -> {
			scopes.put(rs.getObject("opportunity_revision_id", UUID.class), new NoticeViews.ServiceScope(
				rs.getString("scope_status"), rs.getString("classification_reason"),
				java.util.Arrays.asList((String[]) rs.getArray("codes").getArray()), rs.getString("rules_version")));
		});
		return scopes;
	}

	/** 공고 버전의 일정(123) — 시작·마감 중 이른 시각 순, 시각이 없으면 뒤. */
	public List<ScheduleRow> findSchedules(UUID revisionId) {
		return jdbc.query("""
			SELECT item_id, source_schedule_key, schedule_type, starts_at, ends_at, is_required, schedule_raw,
			       interpretation_status
			FROM opportunity_deadlines WHERE opportunity_revision_id = :rev
			ORDER BY COALESCE(starts_at, ends_at) NULLS LAST, item_id
			""", new MapSqlParameterSource("rev", revisionId), (rs, i) -> {
			Timestamp starts = rs.getTimestamp("starts_at");
			Timestamp ends = rs.getTimestamp("ends_at");
			return new ScheduleRow(rs.getString("item_id"), rs.getString("source_schedule_key"),
				rs.getString("schedule_type"), starts == null ? null : starts.toInstant(),
				ends == null ? null : ends.toInstant(), (Boolean) rs.getObject("is_required"), rs.getString("schedule_raw"),
				rs.getString("interpretation_status"));
		});
	}

	/** 공고 상세 원문 링크 = 003 canonical v2 {@code link/NOTICE_DETAIL} 값(원천 bidNtceDtlUrl 원문). v1 버전·값 없음이면 null. */
	public String findOriginalUrl(UUID revisionId) {
		return jdbc.queryForObject("""
			SELECT canonical_payload -> 'link/NOTICE_DETAIL' ->> 'value' FROM opportunity_revision WHERE id = :rev
			""", new MapSqlParameterSource("rev", revisionId), String.class);
	}

	/**
	 * 면허 제한(028 그룹 → 029 항목 → 030 허용 업종) — 그룹 번호·항목 순번(숫자 순, 숫자가 아니면 뒤로)·업종 순. 업종이 없는
	 * 그룹·항목도 한 행(업종 칸 NULL)으로 준다.
	 */
	public List<LicenseRow> findLicenseLimits(UUID revisionId) {
		return jdbc.query("""
			SELECT g.source_group_no, g.logical_operator, g.review_required, l.source_limit_no, i.industry_name,
			       i.industry_code, i.source_token, i.parse_status
			FROM notice_license_limit_group g
			LEFT JOIN notice_license_limit l ON l.notice_license_limit_group_id = g.id
			LEFT JOIN notice_allowed_industry i ON i.notice_license_limit_id = l.id
			WHERE g.opportunity_revision_id = :rev
			ORDER BY CASE WHEN g.source_group_no ~ '^[0-9]{1,18}$' THEN g.source_group_no::bigint END NULLS LAST,
			         g.source_group_no,
			         CASE WHEN l.source_limit_no ~ '^[0-9]{1,18}$' THEN l.source_limit_no::bigint END NULLS LAST,
			         l.source_limit_no, i.item_order NULLS LAST
			""", new MapSqlParameterSource("rev", revisionId), (rs, i) -> new LicenseRow(rs.getString("source_group_no"),
			rs.getString("logical_operator"), rs.getBoolean("review_required"), rs.getString("source_limit_no"),
			rs.getString("industry_name"), rs.getString("industry_code"), rs.getString("source_token"),
			rs.getString("parse_status")));
	}

	/** 참가 가능 지역(020) — 원천 순번 순(숫자 순, 숫자가 아니면 뒤로). */
	public List<String> findRegionLimits(UUID revisionId) {
		return jdbc.queryForList("""
			SELECT region_name FROM notice_region_limit WHERE opportunity_revision_id = :rev
			ORDER BY CASE WHEN source_limit_no ~ '^[0-9]{1,18}$' THEN source_limit_no::bigint END NULLS LAST, source_limit_no
			""", new MapSqlParameterSource("rev", revisionId), String.class);
	}

	/** 기초금액(017) — 입찰 분류 번호 순(숫자 순, 숫자가 아니면 뒤로). */
	public List<BaseAmountRow> findBaseAmounts(UUID revisionId) {
		return jdbc.query("""
			SELECT b.bid_classification_no, b.base_amount, b.base_amount_raw, b.opened_at, b.reserve_rate_min, b.reserve_rate_max,
			       -- 통화: 저장값 그대로, 비어 있으면 나라장터(G2B) 출처만 응답에서 KRW(목록 금액과 같은 규칙)
			       CASE WHEN b.currency IS NULL AND o.source_system = 'G2B' THEN 'KRW' ELSE b.currency END AS currency
			FROM notice_base_amount b
			JOIN opportunity_revision r ON r.id = b.opportunity_revision_id
			JOIN opportunity o ON o.id = r.opportunity_id
			WHERE b.opportunity_revision_id = :rev
			ORDER BY CASE WHEN b.bid_classification_no ~ '^[0-9]{1,18}$' THEN b.bid_classification_no::bigint END NULLS LAST,
			         b.canonical_item_id
			""", new MapSqlParameterSource("rev", revisionId), (rs, i) -> new BaseAmountRow(
			rs.getString("bid_classification_no"), rs.getBigDecimal("base_amount"), rs.getString("base_amount_raw"),
			rs.getString("currency"), instant(rs.getTimestamp("opened_at")), rs.getBigDecimal("reserve_rate_min"),
			rs.getBigDecimal("reserve_rate_max")));
	}

	private static Instant instant(java.sql.Timestamp value) {
		return value == null ? null : value.toInstant();
	}

	public record BaseAmountRow(String classificationNo, java.math.BigDecimal amount, String raw, String currency,
								Instant openedAt, java.math.BigDecimal rateMin, java.math.BigDecimal rateMax) {
	}

	public record LicenseRow(String groupNo, String logicalOperator, boolean reviewRequired, String limitNo,
							 String industryName, String industryCode, String raw, String parseStatus) {
	}

	/** 123 일정 한 행. */
	public record ScheduleRow(String itemId, String sourceField, String scheduleType, Instant startsAt, Instant endsAt,
							  Boolean required, String raw, String interpretationStatus) {
	}

	/** 공고에 연결된 신청 단위 한 건(최신 FINALIZED 버전 기준). */
	public record UnitRow(UUID id, UUID revisionId, String sourceNoticeOrder, String sourceUnitKey, String title,
						  String recordStatus) {
	}

	private static Row row(ResultSet rs, int rowNum) throws SQLException {
		Timestamp published = rs.getTimestamp("notice_published_at");
		Timestamp updated = rs.getTimestamp("updated_at");
		Timestamp deadline = rs.getTimestamp("effective_deadline");
		BigDecimal amount = rs.getBigDecimal("amount");
		return new Row(rs.getObject("id", UUID.class), rs.getString("notice_no"), rs.getString("record_status"),
			rs.getObject("revision_id", UUID.class), rs.getLong("revision_no"), rs.getString("source_notice_order"),
			rs.getString("notice_title"), rs.getString("business_division_name"),
			published == null ? null : published.toInstant(), updated == null ? null : updated.toInstant(),
			deadline == null ? null : deadline.toInstant(), amount, rs.getString("amount_currency"),
			rs.getString("organization_name"), NoticeStatus.valueOf(rs.getString("api_status")),
			rs.getBoolean("corrected"));
	}

	private static String escapeLike(String text) {
		return text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
	}

	/**
	 * 목록·상세 공통 행. {@code apiStatus}는 SQL이 계산한 7.1 상태이며 서비스가 같은 입력으로 다시 계산해 대조한다.
	 */
	/** 사용자의 그 기업 문맥 마지막 열람 버전 번호(149). 연 적 없는 공고는 결과에 없다. */
	java.util.Map<UUID, Long> findLastSeenRevisions(UUID userId, UUID companyId, java.util.Collection<UUID> noticeIds) {
		java.util.Map<UUID, Long> seen = new java.util.HashMap<>();
		if (noticeIds.isEmpty()) {
			return seen;
		}
		jdbc.query("""
			SELECT opportunity_id, last_seen_revision_no FROM user_notice_states
			WHERE user_id = :user AND company_id = :company AND opportunity_id IN (:ids) AND last_seen_revision_no IS NOT NULL
			""", new MapSqlParameterSource("user", userId).addValue("company", companyId).addValue("ids", noticeIds),
			rs -> {
				seen.put(rs.getObject("opportunity_id", UUID.class), rs.getLong("last_seen_revision_no"));
			});
		return seen;
	}

	/** 사용자의 그 기업 문맥 활성 저장 공고(120). */
	java.util.Set<UUID> findSavedNotices(UUID userId, UUID companyId, java.util.Collection<UUID> noticeIds) {
		if (noticeIds.isEmpty()) {
			return java.util.Set.of();
		}
		return new java.util.HashSet<>(jdbc.queryForList("""
			SELECT DISTINCT opportunity_id FROM saved_opportunities
			WHERE saved_by_user_id = :user AND company_id = :company AND is_active AND opportunity_id IN (:ids)
			""", new MapSqlParameterSource("user", userId).addValue("company", companyId).addValue("ids", noticeIds),
			UUID.class));
	}

	public record Row(UUID noticeId, String noticeNo, String recordStatus, UUID revisionId, long revisionNo,
					  String sourceNoticeOrder, String title, String businessDivisionName, Instant publishedAt,
					  Instant updatedAt, Instant effectiveDeadline, BigDecimal amount, String amountCurrency,
					  String organization, NoticeStatus apiStatus, boolean corrected) {

		/** 현재 정렬의 키 값(cursor용). 없으면 null. */
		String sortValue(NoticeSort sort) {
			return switch (sort) {
				case PUBLISHED_DESC -> publishedAt == null ? null : publishedAt.toString();
				case DEADLINE_ASC -> effectiveDeadline == null ? null : effectiveDeadline.toString();
				case AMOUNT_DESC -> amount == null ? null : amount.toPlainString();
			};
		}
	}

	/**
	 * @param keyword            공고명 검색어(null이면 전체). 기관 검색은 기관 필드 계약 후
	 * @param statuses           비어 있으면 전체(UNKNOWN 포함)
	 * @param deadlineFrom       대표 마감 시작(포함, UTC)
	 * @param deadlineToExclusive 대표 마감 종료(제외, UTC)
	 * @param after              이전 페이지 마지막 위치(정렬 키 값·공고 id). 첫 페이지면 null
	 * @param regions            참가 가능 지역 시·도 정식 명칭({@link NoticeRegions}). 비어 있으면 지역으로 거르지 않는다
	 * @param scopes             서비스 범위(124). 비어 있으면 거르지 않는다
	 * @param industries         TECH 관심 분야 코드(059). 비어 있으면 거르지 않는다
	 */
	public record Criteria(String keyword, Set<NoticeStatus> statuses, Instant deadlineFrom, Instant deadlineToExclusive,
						   NoticeSort sort, Position after, List<String> regions, List<NoticeScope> scopes,
						   List<String> industries) {

		public Criteria {
			Objects.requireNonNull(sort, "sort");
			statuses = Set.copyOf(statuses);
			regions = regions == null ? List.of() : List.copyOf(regions);
			scopes = scopes == null ? List.of() : List.copyOf(scopes);
			industries = industries == null ? List.of() : List.copyOf(industries);
		}

		public Criteria(String keyword, Set<NoticeStatus> statuses, Instant deadlineFrom, Instant deadlineToExclusive,
			NoticeSort sort, Position after, List<String> regions) {
			this(keyword, statuses, deadlineFrom, deadlineToExclusive, sort, after, regions, List.of(), List.of());
		}

		public Criteria(String keyword, Set<NoticeStatus> statuses, Instant deadlineFrom, Instant deadlineToExclusive,
			NoticeSort sort, Position after) {
			this(keyword, statuses, deadlineFrom, deadlineToExclusive, sort, after, List.of());
		}
	}

	/** 059 TECH 코드(그룹·세부, 활성)가 아닌 값. */
	public List<String> unknownTechFieldCodes(List<String> codes) {
		if (codes.isEmpty()) {
			return List.of();
		}
		List<String> known = jdbc.queryForList("""
			SELECT field_code FROM business_fields WHERE field_kind = 'TECH' AND is_active AND field_code IN (:codes)
			""", new MapSqlParameterSource("codes", codes), String.class);
		return codes.stream().filter(c -> !known.contains(c)).toList();
	}

	/**
	 * @param sortValue 정렬 키 값(ISO 시각 또는 숫자 문자열). 정렬 키가 null인 항목이면 null
	 */
	public record Position(String sortValue, UUID id) {

		public Position {
			Objects.requireNonNull(id, "id");
		}
	}

	// 정렬별 SQL 식·방향·키셋 조건
	private enum SortSpec {
		PUBLISHED_DESC("notice_published_at", false, true),
		DEADLINE_ASC("effective_deadline", true, true),
		AMOUNT_DESC("amount", false, false);

		private final String expression;
		private final boolean ascending;
		private final boolean timestamp;

		SortSpec(String expression, boolean ascending, boolean timestamp) {
			this.expression = expression;
			this.ascending = ascending;
			this.timestamp = timestamp;
		}

		static SortSpec of(NoticeSort sort) {
			return valueOf(sort.name());
		}

		String orderBy() {
			return expression + (ascending ? " ASC" : " DESC") + " NULLS LAST, id ASC";
		}

		/**
		 * (정렬 키, id) 다음 위치. 키가 null인 항목은 항상 마지막이므로, 키가 있는 위치 뒤에는 "더 뒤인 키 OR 같은 키의 뒤 id OR null 키"가,
		 * null 키 위치 뒤에는 "null 키의 뒤 id"만 온다.
		 */
		String keysetPredicate(Position after, MapSqlParameterSource params) {
			params.addValue("afterId", after.id());
			if (after.sortValue() == null) {
				return "(" + expression + " IS NULL AND id > :afterId)";
			}
			params.addValue("afterKey", timestamp ? Timestamp.from(Instant.parse(after.sortValue()))
				: new BigDecimal(after.sortValue()));
			String beyond = expression + (ascending ? " > " : " < ") + ":afterKey";
			return "(" + beyond + " OR (" + expression + " = :afterKey AND id > :afterId) OR " + expression + " IS NULL)";
		}
	}
}

package a509.sai42.company.profile.view;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import a509.sai42.user.UserDisplayNames;
import a509.sai42.company.profile.ProfileSourceTypes;
import tools.jackson.databind.json.JsonMapper;

/**
 * 프로필 항목(051 대표값)의 화면용 부가 정보. 대표값의 PRIMARY 입력(052)을 따라간다.
 * 공공 관측(049)이면 관측 시각, 회원 보완(050)이면 제출 시각과 입력자 이름(탈퇴 회원은 "탈퇴한 회원")이다.
 * `company` 모듈 내부 조회다(분석 입력 계약 CompanyProfileQueryService는 바꾸지 않는다).
 */
@Component
public class ProfileItemDetails {

	public static final String WITHDRAWN_NAME = UserDisplayNames.WITHDRAWN_NAME;

	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper jsonMapper;

	ProfileItemDetails(NamedParameterJdbcTemplate jdbc, JsonMapper jsonMapper) {
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
	}

	/**
	 * @param itemIds ProfileItem.itemId(= 051 resolved_profile_values.id)
	 * @return itemId별 부가 정보. PRIMARY 입력이 없는 항목은 빠진다
	 */
	Map<UUID, Detail> find(Collection<UUID> itemIds) {
		if (itemIds.isEmpty()) {
			return Map.of();
		}
		Map<UUID, Detail> details = new HashMap<>();
		jdbc.query("""
			SELECT s.resolved_profile_value_id, COALESCE(u.submitted_at, o.observed_at) AS checked_at,
			       %s AS author_name
			FROM resolved_profile_value_sources s
			LEFT JOIN source_observations o ON o.id = s.source_observation_id
			LEFT JOIN user_supplements u ON u.id = s.user_supplement_id
			LEFT JOIN users a ON a.id = u.author_user_id
			WHERE s.resolved_profile_value_id IN (:ids) AND s.input_role = 'PRIMARY'
			""".formatted(UserDisplayNames.sql("a")), new MapSqlParameterSource("ids", itemIds), rs -> {
			Timestamp checkedAt = rs.getTimestamp("checked_at");
			details.put(rs.getObject("resolved_profile_value_id", UUID.class),
				new Detail(checkedAt == null ? null : checkedAt.toInstant(), rs.getString("author_name"), null, null));
		});
		conflicts(itemIds).forEach((itemId, conflict) -> details.computeIfPresent(itemId,
			(id, detail) -> new Detail(detail.lastCheckedAt(), detail.authorName(), conflict, null)));
		memberItems(itemIds).forEach((itemId, memberItem) -> details.computeIfPresent(itemId,
			(id, detail) -> new Detail(detail.lastCheckedAt(), detail.authorName(), detail.conflict(), memberItem)));
		return details;
	}

	/**
	 * 회원 입력 항목(050)의 지금 최신 판. 최신 판이 ACTIVE일 때만 준다(6.11 수정·삭제 조건과 같음).
	 *
	 * @param itemIds 050 item_id(회원 입력 수행 이력의 recordId)
	 * @return item_id별 수정·삭제용 번호
	 */
	Map<UUID, MemberItem> latestMemberItems(UUID companyId, Collection<UUID> itemIds) {
		if (itemIds.isEmpty()) {
			return Map.of();
		}
		Map<UUID, MemberItem> items = new HashMap<>();
		jdbc.query("""
			SELECT item_id, item_version FROM (
			    SELECT DISTINCT ON (item_id) item_id, item_version, item_status
			    FROM user_supplements
			    WHERE company_id = :companyId AND item_id IN (:ids)
			    ORDER BY item_id, item_version DESC
			) latest
			WHERE item_status = 'ACTIVE'
			""", new MapSqlParameterSource("companyId", companyId).addValue("ids", itemIds), rs -> {
			UUID itemId = rs.getObject("item_id", UUID.class);
			items.put(itemId, new MemberItem(itemId, rs.getLong("item_version")));
		});
		return items;
	}

	// 대표값의 입력 중 회원 보완값(대표·보조·충돌 모두)과 그 항목의 지금 최신 판. 지운 항목(최신 판 DELETED)은 뺀다.
	// 한 대표값에 회원 항목이 여럿이면 최근 제출한 것 하나(정상 흐름에서는 범위마다 하나)
	private Map<UUID, MemberItem> memberItems(Collection<UUID> valueIds) {
		Map<UUID, MemberItem> items = new HashMap<>();
		jdbc.query("""
			SELECT DISTINCT ON (s.resolved_profile_value_id) s.resolved_profile_value_id, u.item_id, latest.item_version
			FROM resolved_profile_value_sources s
			JOIN user_supplements u ON u.id = s.user_supplement_id
			JOIN LATERAL (
			    SELECT n.item_version, n.item_status FROM user_supplements n
			    WHERE n.company_id = u.company_id AND n.item_id = u.item_id
			    ORDER BY n.item_version DESC
			    LIMIT 1
			) latest ON TRUE
			WHERE s.resolved_profile_value_id IN (:ids) AND latest.item_status = 'ACTIVE'
			ORDER BY s.resolved_profile_value_id, u.submitted_at DESC
			""", new MapSqlParameterSource("ids", valueIds), rs -> {
			items.put(rs.getObject("resolved_profile_value_id", UUID.class),
				new MemberItem(rs.getObject("item_id", UUID.class), rs.getLong("item_version")));
		});
		return items;
	}

	// 충돌(CONFLICT) 항목의 사유와 대표값이 아닌 쪽 값(첫 CONFLICTING 입력). 공공 대표면 회원 값, 회원 대표면 공공 값이다
	private Map<UUID, Conflict> conflicts(Collection<UUID> itemIds) {
		Map<UUID, Conflict> conflicts = new HashMap<>();
		jdbc.query("""
			SELECT DISTINCT ON (v.id) v.id, v.conflict_code, COALESCE(o.value_json, u.value_json)::text AS other_value,
			       a.source_system, a.service_name, u.supplement_type,
			       COALESCE(u.submitted_at, o.observed_at) AS other_checked_at,
			       %s AS other_author
			FROM resolved_profile_values v
			JOIN resolved_profile_value_sources s ON s.resolved_profile_value_id = v.id AND s.input_role = 'CONFLICTING'
			LEFT JOIN source_observations o ON o.id = s.source_observation_id
			LEFT JOIN api_call a ON a.id = o.api_call_id
			LEFT JOIN user_supplements u ON u.id = s.user_supplement_id
			LEFT JOIN users w ON w.id = u.author_user_id
			WHERE v.id IN (:ids) AND v.conflict_code IS NOT NULL
			ORDER BY v.id, s.source_order
			""".formatted(UserDisplayNames.sql("w")), new MapSqlParameterSource("ids", itemIds), rs -> {
			String supplementType = rs.getString("supplement_type");
			Timestamp checkedAt = rs.getTimestamp("other_checked_at");
			conflicts.put(rs.getObject("id", UUID.class), new Conflict(rs.getString("conflict_code"),
				jsonMapper.readValue(rs.getString("other_value"), Object.class),
				supplementType != null ? ProfileSourceTypes.ofSupplement(supplementType)
					: ProfileSourceTypes.ofApiCall(rs.getString("source_system"), rs.getString("service_name")),
				checkedAt == null ? null : checkedAt.toInstant(), rs.getString("other_author")));
		});
		return conflicts;
	}

	/**
	 * @param lastCheckedAt 공공 값은 관측 시각, 회원 값은 제출 시각(= 변경 시각)
	 * @param authorName    회원 값의 입력자 이름. 공공 값이면 null
	 * @param conflict      충돌 항목이면 사유와 다른 쪽 값. 아니면 null
	 * @param memberItem    회원 입력 값이 있으면 수정·삭제용 번호(6.11). 공공 값만이면 null
	 */
	record Detail(Instant lastCheckedAt, String authorName, Conflict conflict, MemberItem memberItem) {

		static final Detail NONE = new Detail(null, null, null, null);
	}

	/**
	 * 회원 입력 값을 고치거나 지울 때(API 6.11 PATCH·DELETE) 그대로 쓰는 번호.
	 *
	 * @param itemId      050 item_id(6.11 항목 ID). 조회 응답 itemId(051 대표값 번호)와 다르다
	 * @param itemVersion 지금 최신 판(6.11 itemVersion)
	 */
	public record MemberItem(UUID itemId, long itemVersion) {
	}

	/**
	 * @param code            051 conflict_code(PUBLIC_REQUIRED·PUBLIC_CHANGED_AFTER_CONFIRM)
	 * @param otherSourceType 다른 쪽 값의 출처 유형
	 * @param otherAuthorName 다른 쪽이 회원 값이면 입력자 이름, 공공 값이면 null
	 */
	record Conflict(String code, Object otherValue, String otherSourceType, Instant otherCheckedAt,
					String otherAuthorName) {
	}
}

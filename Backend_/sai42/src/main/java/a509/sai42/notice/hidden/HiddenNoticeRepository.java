package a509.sai42.notice.hidden;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 개인 숨김(ERD 149 user_notice_states의 is_hidden·hidden_at)과 숨긴 목록에 필요한 공고(002·003) 읽기.
 * 열람 컬럼(last_opened_at·last_seen_revision_no)은 건드리지 않는다(107 읽음 기록 몫).
 */
@Repository
class HiddenNoticeRepository {

	private final NamedParameterJdbcTemplate jdbc;

	HiddenNoticeRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/** 공고(ANNOUNCEMENT) 공개 여부. 없거나 ANNOUNCEMENT가 아니면 empty, FINALIZED 버전이 있으면 true. */
	Optional<Boolean> findAnnouncementFinalized(UUID noticeId) {
		return jdbc.query("""
			SELECT EXISTS (SELECT 1 FROM opportunity_revision r
			               WHERE r.opportunity_id = o.id AND r.revision_status = 'FINALIZED') AS finalized
			FROM opportunity o WHERE o.id = :id AND o.unit_type = 'ANNOUNCEMENT'
			""", new MapSqlParameterSource("id", noticeId), (rs, i) -> rs.getBoolean("finalized")).stream().findFirst();
	}

	/**
	 * 숨김. 행이 없으면 만들고, 있지만 숨기지 않은 상태면 숨긴다. 이미 숨겨져 있으면 바꾸지 않고 empty(동시 요청도 한 번만 바뀐다).
	 *
	 * @return 이번 요청으로 숨겼으면 그 hidden_at
	 */
	Optional<Instant> hideIfVisible(UUID userId, UUID companyId, UUID noticeId, Instant now) {
		return jdbc.query("""
			INSERT INTO user_notice_states (user_id, company_id, opportunity_id, is_hidden, hidden_at)
			VALUES (:user, :company, :notice, true, :now)
			ON CONFLICT (user_id, company_id, opportunity_id) DO UPDATE SET is_hidden = true, hidden_at = EXCLUDED.hidden_at
			WHERE NOT user_notice_states.is_hidden
			RETURNING hidden_at
			""", params(userId, companyId, noticeId).addValue("now", Timestamp.from(now)),
			(rs, i) -> rs.getTimestamp("hidden_at").toInstant()).stream().findFirst();
	}

	/** 현재 숨김 시각. 숨기지 않았으면 empty. */
	Optional<Instant> findHiddenAt(UUID userId, UUID companyId, UUID noticeId) {
		return jdbc.query("""
			SELECT hidden_at FROM user_notice_states
			WHERE user_id = :user AND company_id = :company AND opportunity_id = :notice AND is_hidden
			""", params(userId, companyId, noticeId), (rs, i) -> rs.getTimestamp("hidden_at").toInstant()).stream()
			.findFirst();
	}

	/** 숨김 해제. 행은 남긴다(열람 상태 보존). 숨기지 않았으면 0. */
	int unhide(UUID userId, UUID companyId, UUID noticeId) {
		return jdbc.update("""
			UPDATE user_notice_states SET is_hidden = false, hidden_at = NULL
			WHERE user_id = :user AND company_id = :company AND opportunity_id = :notice AND is_hidden
			""", params(userId, companyId, noticeId));
	}

	/**
	 * 현재 기업 문맥의 숨긴 공고 — hidden_at 내림차순, 공고 id 내림차순 키셋(ix_notice_states_hidden). 현재 공개 정보(최신 FINALIZED
	 * ANNOUNCEMENT 버전)를 함께 읽고, 공개 버전이 없으면 공고 정보는 NULL이다.
	 */
	List<ListRow> findList(UUID userId, UUID companyId, Instant afterHiddenAt, UUID afterId, int limit) {
		return jdbc.query("""
			SELECT s.opportunity_id, s.hidden_at, o.notice_no, o.record_status, v.id AS revision_id, v.notice_title
			FROM user_notice_states s
			JOIN opportunity o ON o.id = s.opportunity_id
			LEFT JOIN LATERAL (SELECT r.id, r.notice_title FROM opportunity_revision r
			                   WHERE r.opportunity_id = o.id AND r.revision_status = 'FINALIZED'
			                     AND o.unit_type = 'ANNOUNCEMENT'
			                   ORDER BY r.revision_no DESC LIMIT 1) v ON true
			WHERE s.user_id = :user AND s.company_id = :company AND s.is_hidden
			  AND (CAST(:afterAt AS timestamptz) IS NULL
			       OR (s.hidden_at, s.opportunity_id) < (CAST(:afterAt AS timestamptz), CAST(:afterId AS uuid)))
			ORDER BY s.hidden_at DESC, s.opportunity_id DESC
			LIMIT :limit
			""", new MapSqlParameterSource().addValue("user", userId).addValue("company", companyId)
			.addValue("afterAt", afterHiddenAt == null ? null : Timestamp.from(afterHiddenAt)).addValue("afterId", afterId)
			.addValue("limit", limit), (rs, i) -> new ListRow(rs.getObject("opportunity_id", UUID.class),
			rs.getTimestamp("hidden_at").toInstant(), rs.getString("notice_no"), rs.getString("record_status"),
			rs.getObject("revision_id", UUID.class), rs.getString("notice_title")));
	}

	/**
	 * 현재 기업 문맥에서 숨긴 공고 id와, 그 공고의 버전을 부모로 둔 신청 단위 id(추천 카드가 신청 단위 id로 올 때를 위해).
	 */
	java.util.Set<UUID> findHiddenWithUnits(UUID userId, UUID companyId) {
		return new java.util.HashSet<>(jdbc.queryForList("""
			SELECT s.opportunity_id FROM user_notice_states s
			WHERE s.user_id = :user AND s.company_id = :company AND s.is_hidden
			UNION
			SELECT c.opportunity_id FROM user_notice_states s
			JOIN opportunity_revision p ON p.opportunity_id = s.opportunity_id
			JOIN opportunity_revision c ON c.parent_opportunity_revision_id = p.id
			WHERE s.user_id = :user AND s.company_id = :company AND s.is_hidden
			""", new MapSqlParameterSource().addValue("user", userId).addValue("company", companyId), UUID.class));
	}

	private static MapSqlParameterSource params(UUID userId, UUID companyId, UUID noticeId) {
		return new MapSqlParameterSource().addValue("user", userId).addValue("company", companyId)
			.addValue("notice", noticeId);
	}

	record ListRow(UUID noticeId, Instant hiddenAt, String noticeNo, String recordStatus, UUID currentVersionId,
				   String title) {
	}
}

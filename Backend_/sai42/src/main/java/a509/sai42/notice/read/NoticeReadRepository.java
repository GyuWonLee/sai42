package a509.sai42.notice.read;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 공고 읽음 기록(ERD 149 user_notice_states의 last_opened_at·last_seen_revision_no). 숨김 컬럼은 건드리지 않는다(108 몫).
 */
@Repository
class NoticeReadRepository {

	private final NamedParameterJdbcTemplate jdbc;

	NoticeReadRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/** 공고(ANNOUNCEMENT)의 최신 공개(FINALIZED) 버전 번호. 공고가 없으면 empty, 공개 버전이 없으면 0. */
	Optional<Long> findLatestFinalizedRevisionNo(UUID noticeId) {
		return jdbc.query("""
			SELECT COALESCE((SELECT max(r.revision_no) FROM opportunity_revision r
			                 WHERE r.opportunity_id = o.id AND r.revision_status = 'FINALIZED'), 0) AS latest
			FROM opportunity o WHERE o.id = :id AND o.unit_type = 'ANNOUNCEMENT'
			""", new MapSqlParameterSource("id", noticeId), (rs, i) -> rs.getLong("latest")).stream().findFirst();
	}

	/** 이 공고의 FINALIZED 버전이면 그 revision_no. 다른 공고의 버전·DRAFT·없는 버전이면 empty. */
	Optional<Long> findFinalizedRevisionNo(UUID noticeId, UUID noticeVersionId) {
		return jdbc.query("""
			SELECT revision_no FROM opportunity_revision
			WHERE id = :version AND opportunity_id = :notice AND revision_status = 'FINALIZED'
			""", new MapSqlParameterSource().addValue("version", noticeVersionId).addValue("notice", noticeId),
			(rs, i) -> rs.getLong("revision_no")).stream().findFirst();
	}

	/**
	 * 열람 기록. last_seen_revision_no·last_opened_at은 줄어들지 않는다(GREATEST, ERD 149). 숨김 상태는 그대로 둔다.
	 *
	 * @return 기록 후의 값
	 */
	Seen recordSeen(UUID userId, UUID companyId, UUID noticeId, long revisionNo, Instant now) {
		return jdbc.queryForObject("""
			INSERT INTO user_notice_states (user_id, company_id, opportunity_id, last_opened_at, last_seen_revision_no)
			VALUES (:user, :company, :notice, :now, :rev)
			ON CONFLICT (user_id, company_id, opportunity_id) DO UPDATE SET
			    last_opened_at = GREATEST(COALESCE(user_notice_states.last_opened_at, EXCLUDED.last_opened_at),
			                              EXCLUDED.last_opened_at),
			    last_seen_revision_no = GREATEST(COALESCE(user_notice_states.last_seen_revision_no, 0),
			                                     EXCLUDED.last_seen_revision_no)
			RETURNING last_opened_at, last_seen_revision_no
			""", params(userId, companyId, noticeId).addValue("now", Timestamp.from(now)).addValue("rev", revisionNo),
			(rs, i) -> new Seen(rs.getTimestamp("last_opened_at").toInstant(), rs.getLong("last_seen_revision_no")));
	}

	/** 현재 열람 기록. 행이 없거나 열람한 적이 없으면 empty. */
	Optional<Seen> findSeen(UUID userId, UUID companyId, UUID noticeId) {
		return jdbc.query("""
			SELECT last_opened_at, last_seen_revision_no FROM user_notice_states
			WHERE user_id = :user AND company_id = :company AND opportunity_id = :notice
			  AND last_seen_revision_no IS NOT NULL
			""", params(userId, companyId, noticeId),
			(rs, i) -> new Seen(rs.getTimestamp("last_opened_at").toInstant(), rs.getLong("last_seen_revision_no")))
			.stream().findFirst();
	}

	private static MapSqlParameterSource params(UUID userId, UUID companyId, UUID noticeId) {
		return new MapSqlParameterSource().addValue("user", userId).addValue("company", companyId)
			.addValue("notice", noticeId);
	}

	record Seen(Instant lastOpenedAt, long lastSeenRevisionNo) {
	}
}

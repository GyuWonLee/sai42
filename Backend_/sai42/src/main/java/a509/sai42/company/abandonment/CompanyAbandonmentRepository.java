package a509.sai42.company.abandonment;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import a509.sai42.common.entity.IdGenerator;

/**
 * 마지막 연결 회원이 떠난 기업의 자료 정리 사건(ERD 156 company_abandonment_cleanups). 쓰기는 기업 잠금 아래에서 한다.
 */
@Repository
public class CompanyAbandonmentRepository {

	private final NamedParameterJdbcTemplate jdbc;

	public CompanyAbandonmentRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/** 정리 대기를 남긴다. 이미 대기 중이면 그대로 둔다(기업당 대기 1건). */
	public void recordPending(UUID companyId, Instant lastLeftAt) {
		jdbc.update("""
			INSERT INTO company_abandonment_cleanups (id, company_id, last_left_at, cleanup_status)
			VALUES (:id, :companyId, :lastLeftAt, 'PENDING')
			ON CONFLICT (company_id) WHERE cleanup_status = 'PENDING' DO NOTHING
			""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("companyId", companyId)
			.addValue("lastLeftAt", Timestamp.from(lastLeftAt)));
	}

	/** 기업의 대기 중인 정리를 잠그고 읽는다. */
	Optional<Pending> lockPending(UUID companyId) {
		return pending(companyId, "FOR UPDATE");
	}

	/** 기업의 대기 중인 정리를 잠그지 않고 읽는다(기업 잠금 전 무효화 요청 값을 정할 때). */
	Optional<Pending> findPending(UUID companyId) {
		return pending(companyId, "");
	}

	private Optional<Pending> pending(UUID companyId, String lock) {
		return jdbc.query("""
			SELECT id, last_left_at FROM company_abandonment_cleanups
			WHERE company_id = :companyId AND cleanup_status = 'PENDING'
			""" + lock, new MapSqlParameterSource("companyId", companyId), (rs, rowNum) -> new Pending(
			rs.getObject("id", UUID.class), companyId, rs.getTimestamp("last_left_at").toInstant()))
			.stream().findFirst();
	}

	/** 기업의 가장 최근 정리 사건(상태·마지막 회원이 떠난 시각). 사건이 없으면 empty. */
	Optional<Latest> latest(UUID companyId) {
		return jdbc.query("""
			SELECT cleanup_status, last_left_at FROM company_abandonment_cleanups
			WHERE company_id = :companyId
			ORDER BY id DESC
			LIMIT 1
			""", new MapSqlParameterSource("companyId", companyId), (rs, rowNum) -> new Latest(
			rs.getString("cleanup_status"), rs.getTimestamp("last_left_at").toInstant())).stream().findFirst();
	}

	/** 지금 이 기업에 연결된 사람(관리자·회원·관리자 후보·가입 승인 대기, 끝나지 않은 연결)이 있는지. */
	boolean hasCurrentConnection(UUID companyId) {
		return Boolean.TRUE.equals(jdbc.queryForObject("""
			SELECT EXISTS (SELECT 1 FROM company_members WHERE company_id = :companyId AND ended_at IS NULL)
			""", new MapSqlParameterSource("companyId", companyId), Boolean.class));
	}

	/** 보관 기간 안에 다시 연결됐다: 정리를 취소한다. */
	void cancel(UUID cleanupId, Instant now) {
		jdbc.update("""
			UPDATE company_abandonment_cleanups SET cleanup_status = 'CANCELLED', cancelled_at = :now, next_attempt_at = NULL
			WHERE id = :id AND cleanup_status = 'PENDING'
			""", new MapSqlParameterSource("id", cleanupId).addValue("now", Timestamp.from(now)));
	}

	/**
	 * 보관 기간이 지난 대기 건을 집는다. 다시 집지 않게 next_attempt_at을 점유 시각까지 미룬다(별도 트랜잭션에서 커밋).
	 *
	 * @param leftBefore 이 시각 이전에 마지막 연결이 끝난 건(지금 - 보관 기간)
	 */
	List<Pending> claimDue(Instant now, Instant leftBefore, Instant leaseUntil, int limit) {
		return jdbc.query("""
			WITH due AS (
			    SELECT id FROM company_abandonment_cleanups
			    WHERE cleanup_status = 'PENDING' AND last_left_at <= :leftBefore
			      AND (next_attempt_at IS NULL OR next_attempt_at <= :now)
			    ORDER BY last_left_at, id
			    LIMIT :limit
			    FOR UPDATE SKIP LOCKED
			)
			UPDATE company_abandonment_cleanups c SET next_attempt_at = :leaseUntil
			FROM due WHERE c.id = due.id
			RETURNING c.id, c.company_id, c.last_left_at
			""", new MapSqlParameterSource().addValue("now", Timestamp.from(now))
			.addValue("leftBefore", Timestamp.from(leftBefore)).addValue("leaseUntil", Timestamp.from(leaseUntil))
			.addValue("limit", limit), (rs, rowNum) -> new Pending(rs.getObject("id", UUID.class),
			rs.getObject("company_id", UUID.class), rs.getTimestamp("last_left_at").toInstant()));
	}

	/**
	 * 회원 설정·판단을 지운다(재확정 전). 관심 분야(058)·자동 수집 제외(152)는 지우고, 회원이 확인한 사업장 후보(048)는
	 * 미확인으로 되돌린다. 되돌리지 않으면 다시 수집한 새 후보가 떠난 회원의 승인·거절을 이어받는다(시스템 자동 판단은 그대로).
	 */
	void deleteMemberSettings(UUID companyId) {
		MapSqlParameterSource params = new MapSqlParameterSource("companyId", companyId);
		jdbc.update("DELETE FROM company_interest_fields WHERE company_id = :companyId", params);
		jdbc.update("DELETE FROM company_profile_exclusions WHERE company_id = :companyId", params);
		jdbc.update("""
			UPDATE company_match_candidates
			SET review_status = 'UNREVIEWED', reviewed_by_ref = NULL, reviewed_by_user_id = NULL, reviewed_at = NULL,
			    decision_reason = NULL
			WHERE company_id = :companyId AND reviewed_by_ref = 'user'
			""", params);
	}

	/**
	 * 공공 자료 기준 시각을 남긴다(재확정 전). 이 시각 전에 수집한 공공 자료는 프로필에 쓰지 않고, 다시 가입하면 새로 수집한다
	 * (PublicDataCutoff, ProfileSyncService.startAfterReset).
	 */
	void resetPublicData(UUID companyId, Instant now) {
		jdbc.update("UPDATE companies SET public_data_reset_at = :now WHERE id = :companyId",
			new MapSqlParameterSource("companyId", companyId).addValue("now", Timestamp.from(now)));
	}

	void markDone(UUID cleanupId, Instant now) {
		jdbc.update("""
			UPDATE company_abandonment_cleanups SET cleanup_status = 'DONE', completed_at = :now, next_attempt_at = NULL
			WHERE id = :id AND cleanup_status = 'PENDING'
			""", new MapSqlParameterSource("id", cleanupId).addValue("now", Timestamp.from(now)));
	}

	/** 정리 실패: 대기 그대로 두고 시도 수·오류 종류·다음 시도 시각을 남긴다. */
	void recordFailure(UUID cleanupId, String error, Instant nextAttemptAt) {
		jdbc.update("""
			UPDATE company_abandonment_cleanups
			SET attempt_count = attempt_count + 1, last_error = :error, next_attempt_at = :next
			WHERE id = :id AND cleanup_status = 'PENDING'
			""", new MapSqlParameterSource("id", cleanupId).addValue("error", error)
			.addValue("next", Timestamp.from(nextAttemptAt)));
	}

	/**
	 * @param status PENDING·DONE·CANCELLED(ID가 시간순이라 가장 큰 ID가 가장 최근)
	 */
	record Latest(String status, Instant lastLeftAt) {
	}

	/**
	 * @param lastLeftAt 마지막 연결이 끝난 시각
	 */
	record Pending(UUID id, UUID companyId, Instant lastLeftAt) {
	}
}

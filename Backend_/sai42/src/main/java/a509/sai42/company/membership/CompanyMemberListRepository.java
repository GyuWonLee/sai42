package a509.sai42.company.membership;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import a509.sai42.company.api.CompanyRole;

/**
 * 기업 회원 목록 조회. 정렬 순서 그대로 다음 페이지를 이어 읽는다(keyset).
 */
@Repository
class CompanyMemberListRepository {

	// 정렬 순서. 관리자가 먼저다
	private static final String ROLE_RANK = "CASE WHEN m.company_role = 'ADMIN' THEN 0 ELSE 1 END";

	private final NamedParameterJdbcTemplate jdbc;

	CompanyMemberListRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * 활성 연결(종료 안 됨)·CONNECTED·MEMBER/ADMIN이고 계정이 ACTIVE인 회원. 관리자 먼저, 그다음 연결일·ID 순이다.
	 *
	 * @param after 이전 페이지의 마지막 위치. 첫 페이지면 null
	 */
	List<ConnectedMember> findConnected(UUID companyId, Position after, int limit) {
		MapSqlParameterSource params = new MapSqlParameterSource("companyId", companyId).addValue("limit", limit);
		String afterCondition = "";
		if (after != null) {
			afterCondition = "AND (" + ROLE_RANK + ", m.joined_at, m.id) > (:rank, :joinedAt, :id)";
			params.addValue("rank", after.rank()).addValue("joinedAt", Timestamp.from(after.joinedAt()))
				.addValue("id", after.memberId());
		}
		return jdbc.query("""
			SELECT m.id, m.company_role, m.joined_at, m.domain_verified, m.version, u.display_name,
			       u.email_normalized, %1$s AS role_rank
			FROM company_members m
			JOIN users u ON u.id = m.user_id
			WHERE m.company_id = :companyId AND m.ended_at IS NULL AND m.connection_status = 'CONNECTED'
			  AND m.company_role IN ('MEMBER', 'ADMIN') AND u.account_status = 'ACTIVE'
			  %2$s
			ORDER BY role_rank, m.joined_at, m.id
			LIMIT :limit
			""".formatted(ROLE_RANK, afterCondition), params, (rs, rowNum) -> new ConnectedMember(
			rs.getObject("id", UUID.class), rs.getString("display_name"), rs.getString("email_normalized"),
			CompanyRole.valueOf(rs.getString("company_role")), rs.getTimestamp("joined_at").toInstant(),
			rs.getBoolean("domain_verified"), rs.getLong("version"), rs.getInt("role_rank")));
	}

	/**
	 * since 이후 내보냈고 아직 되돌리지 않은 회원. 최근에 내보낸 순이다.
	 * 되돌릴 수 있음 = 계정 ACTIVE이고 지금 어느 기업과도 연결(종료 안 된 행)이 없음(CompanyMemberService.restore와 같은 기준).
	 *
	 * @param after 이전 페이지의 마지막 위치. 첫 페이지면 null
	 */
	List<RemovedMember> findRemoved(UUID companyId, Instant since, RemovedPosition after, int limit) {
		MapSqlParameterSource params = new MapSqlParameterSource("companyId", companyId)
			.addValue("since", Timestamp.from(since)).addValue("limit", limit);
		String afterCondition = "";
		if (after != null) {
			afterCondition = "AND (e.occurred_at, e.member_id) < (:removedAt, :memberId)";
			params.addValue("removedAt", Timestamp.from(after.removedAt())).addValue("memberId", after.memberId());
		}
		return jdbc.query("""
			SELECT e.member_id, e.occurred_at, u.display_name, u.email_normalized,
			       u.account_status = 'ACTIVE'
			           AND NOT EXISTS (SELECT 1 FROM company_members a WHERE a.user_id = e.user_id AND a.ended_at IS NULL)
			           AS restorable
			FROM company_member_events e
			JOIN users u ON u.id = e.user_id
			WHERE e.company_id = :companyId AND e.event_type = 'MEMBER_REMOVED' AND e.occurred_at > :since
			  AND NOT EXISTS (SELECT 1 FROM company_member_events r
			                  WHERE r.related_member_id = e.member_id AND r.event_type = 'MEMBER_RESTORED')
			  %s
			ORDER BY e.occurred_at DESC, e.member_id DESC
			LIMIT :limit
			""".formatted(afterCondition), params, (rs, rowNum) -> new RemovedMember(
			rs.getObject("member_id", UUID.class), rs.getString("display_name"), rs.getString("email_normalized"),
			rs.getTimestamp("occurred_at").toInstant(), rs.getBoolean("restorable")));
	}

	record RemovedPosition(Instant removedAt, UUID memberId) {
	}

	record RemovedMember(UUID memberId, String name, String email, Instant removedAt, boolean restorable) {
	}

	/**
	 * 같은 기업 회원 선택 목록(API 6.8B): findConnected와 같은 대상의 사용자 ID·이름·역할만. 관리자 먼저, 이름순(Unicode 순),
	 * 같은 이름은 사용자 ID 순이다.
	 */
	List<DirectoryMember> findDirectory(UUID companyId, int limit) {
		return jdbc.query("""
			SELECT m.user_id, u.display_name, m.company_role
			FROM company_members m
			JOIN users u ON u.id = m.user_id
			WHERE m.company_id = :companyId AND m.ended_at IS NULL AND m.connection_status = 'CONNECTED'
			  AND m.company_role IN ('MEMBER', 'ADMIN') AND u.account_status = 'ACTIVE'
			ORDER BY %s, u.display_name COLLATE "C", m.user_id
			LIMIT :limit
			""".formatted(ROLE_RANK), new MapSqlParameterSource("companyId", companyId).addValue("limit", limit),
			(rs, rowNum) -> new DirectoryMember(rs.getObject("user_id", UUID.class), rs.getString("display_name"),
				CompanyRole.valueOf(rs.getString("company_role"))));
	}

	record DirectoryMember(UUID userId, String name, CompanyRole companyRole) {
	}

	/**
	 * @param rank 0 = 관리자, 1 = 일반 회원
	 */
	record Position(int rank, Instant joinedAt, UUID memberId) {
	}

	record ConnectedMember(UUID memberId, String name, String email, CompanyRole companyRole, Instant joinedAt,
						   boolean domainVerified, long version, int rank) {

		Position position() {
			return new Position(rank, joinedAt, memberId);
		}
	}
}

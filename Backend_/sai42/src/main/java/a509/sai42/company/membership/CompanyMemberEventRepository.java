package a509.sai42.company.membership;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 기업 회원 변경 이력(ERD 155 company_member_events). 추가 전용이라 INSERT와 조회만 한다.
 */
@Repository
class CompanyMemberEventRepository {

	private static final String COLUMNS =
		"id, company_id, event_type, member_id, user_id, related_member_id, actor_user_id, reason, occurred_at";

	private static final RowMapper<MemberEvent> ROW = (rs, rowNum) -> new MemberEvent(rs.getObject("id", UUID.class),
		rs.getObject("company_id", UUID.class), EventType.valueOf(rs.getString("event_type")),
		rs.getObject("member_id", UUID.class), rs.getObject("user_id", UUID.class),
		rs.getObject("related_member_id", UUID.class), rs.getObject("actor_user_id", UUID.class),
		rs.getString("reason"), rs.getTimestamp("occurred_at").toInstant());

	private final NamedParameterJdbcTemplate jdbc;

	CompanyMemberEventRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	void insert(MemberEvent event) {
		jdbc.update("INSERT INTO company_member_events (" + COLUMNS + """
			) VALUES (:id, :companyId, :eventType, :memberId, :userId, :relatedMemberId, :actorUserId, :reason, :occurredAt)
			""", new MapSqlParameterSource()
			.addValue("id", event.id())
			.addValue("companyId", event.companyId())
			.addValue("eventType", event.eventType().name())
			.addValue("memberId", event.memberId())
			.addValue("userId", event.userId())
			.addValue("relatedMemberId", event.relatedMemberId())
			.addValue("actorUserId", event.actorUserId())
			.addValue("reason", event.reason())
			.addValue("occurredAt", Timestamp.from(event.occurredAt())));
	}

	Optional<MemberEvent> find(UUID id, UUID companyId, EventType eventType) {
		return findOne("id = :id", "id", id, companyId, eventType);
	}

	/**
	 * 그 연결을 상대로 한 이력(되돌리기면 내보냈던 원래 연결). 같은 기업 행 잠금 아래서 만들므로 최대 1건이다.
	 */
	Optional<MemberEvent> findByRelated(UUID relatedMemberId, UUID companyId, EventType eventType) {
		return findOne("related_member_id = :relatedMemberId", "relatedMemberId", relatedMemberId, companyId,
			eventType);
	}

	private Optional<MemberEvent> findOne(String condition, String name, UUID value, UUID companyId,
		EventType eventType) {
		return jdbc.query("SELECT " + COLUMNS + " FROM company_member_events WHERE " + condition
				+ " AND company_id = :companyId AND event_type = :eventType",
			new MapSqlParameterSource(name, value).addValue("companyId", companyId)
				.addValue("eventType", eventType.name()), ROW).stream().findFirst();
	}

	/**
	 * ERD 155 ck_member_events_type과 같은 값.
	 */
	enum EventType {
		ADMIN_TRANSFERRED,
		MEMBER_REMOVED,
		MEMBER_RESTORED,
		ADMIN_CLAIM_TRANSFERRED
	}

	/**
	 * @param memberId        대상 연결(140). 관리자 이전이면 새 관리자, 내보내기면 종료한 연결, 되돌리기면 새로 만든 연결
	 * @param userId          대상 사용자
	 * @param relatedMemberId 관리자 이전이면 이전 관리자 연결, 되돌리기면 내보냈던 원래 연결, 내보내기면 null
	 * @param reason          관리자 이전 사유(선택). 다른 종류는 null
	 */
	record MemberEvent(UUID id, UUID companyId, EventType eventType, UUID memberId, UUID userId, UUID relatedMemberId,
					   UUID actorUserId, String reason, Instant occurredAt) {
	}
}

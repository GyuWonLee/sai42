package a509.sai42.company.affiliation.operator;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import a509.sai42.user.UserDisplayNames;

/**
 * 운영 감사 이력(141) 조회. 쓰기는 {@link a509.sai42.common.audit.OperatorAuditLogRepository}가 한다.
 */
@Repository
class OperatorAuditLogQueryRepository {

	private final NamedParameterJdbcTemplate jdbc;

	OperatorAuditLogQueryRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * 최신순(발생 시각, ID 역순). 조건은 모두 선택이며 null이면 걸지 않는다.
	 *
	 * @param before 이전 페이지 마지막 항목. 첫 페이지면 null
	 */
	List<Row> find(Filter filter, Position before, int limit) {
		return jdbc.query("""
			SELECT a.id, a.operator_user_id, %s AS operator_name, a.company_id, c.company_name_cache AS company_name,
			       a.target_type, a.target_id, a.action_type, a.before_state_json::text AS before_state,
			       a.after_state_json::text AS after_state, a.reason, a.request_id, a.occurred_at
			FROM operator_audit_logs a
			JOIN users u ON u.id = a.operator_user_id
			LEFT JOIN companies c ON c.id = a.company_id
			WHERE (CAST(:operatorId AS uuid) IS NULL OR a.operator_user_id = :operatorId)
			  AND (CAST(:companyId AS uuid) IS NULL OR a.company_id = :companyId)
			  AND (CAST(:targetType AS text) IS NULL OR a.target_type = :targetType)
			  AND (CAST(:targetId AS uuid) IS NULL OR a.target_id = :targetId)
			  AND (CAST(:actionType AS text) IS NULL OR a.action_type = :actionType)
			  AND (CAST(:from AS timestamptz) IS NULL OR a.occurred_at >= :from)
			  AND (CAST(:to AS timestamptz) IS NULL OR a.occurred_at < :to)
			  AND (CAST(:beforeAt AS timestamptz) IS NULL OR (a.occurred_at, a.id) < (:beforeAt, :beforeId))
			ORDER BY a.occurred_at DESC, a.id DESC
			LIMIT :limit
			""".formatted(UserDisplayNames.sql("u")), new MapSqlParameterSource()
			.addValue("operatorId", filter.operatorId()).addValue("companyId", filter.companyId())
			.addValue("targetType", filter.targetType()).addValue("targetId", filter.targetId())
			.addValue("actionType", filter.actionType()).addValue("from", timestamp(filter.from()))
			.addValue("to", timestamp(filter.to()))
			.addValue("beforeAt", before == null ? null : timestamp(before.occurredAt()))
			.addValue("beforeId", before == null ? null : before.id()).addValue("limit", limit),
			(rs, rowNum) -> new Row(rs.getObject("id", UUID.class), rs.getObject("operator_user_id", UUID.class),
				rs.getString("operator_name"), rs.getObject("company_id", UUID.class), rs.getString("company_name"),
				rs.getString("target_type"), rs.getObject("target_id", UUID.class), rs.getString("action_type"),
				rs.getString("before_state"), rs.getString("after_state"), rs.getString("reason"),
				rs.getString("request_id"), rs.getTimestamp("occurred_at").toInstant()));
	}

	private static Timestamp timestamp(Instant instant) {
		return instant == null ? null : Timestamp.from(instant);
	}

	/**
	 * @param to 이 시각 전까지(포함하지 않음)
	 */
	record Filter(UUID operatorId, UUID companyId, String targetType, UUID targetId, String actionType, Instant from,
				  Instant to) {
	}

	record Position(Instant occurredAt, UUID id) {
	}

	/**
	 * @param operatorName 기록한 사용자 이름(탈퇴면 "탈퇴한 회원")
	 * @param beforeState  JSON 객체 글자. 없으면 null
	 */
	record Row(UUID id, UUID operatorId, String operatorName, UUID companyId, String companyName, String targetType,
			   UUID targetId, String actionType, String beforeState, String afterState, String reason, String requestId,
			   Instant occurredAt) {
	}
}

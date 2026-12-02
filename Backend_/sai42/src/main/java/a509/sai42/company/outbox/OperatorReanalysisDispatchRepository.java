package a509.sai42.company.outbox;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 운영자용 `company` 재분석 요청(ERD 138) 조회. 요청 본문(payload)은 읽지 않는다.
 */
@Repository
class OperatorReanalysisDispatchRepository {

	private static final String SELECT = """
		SELECT o.id, o.company_id, c.company_name_cache AS company_name, o.event_type, o.trigger_type, o.change_type,
		o.data_basis, o.delivery_status, o.attempt_count, o.max_attempts, o.last_error, o.next_retry_at,
		o.created_at, o.delivered_at
		FROM company_outbox_events o
		LEFT JOIN companies c ON c.id = o.company_id
		""";

	private final NamedParameterJdbcTemplate jdbc;

	OperatorReanalysisDispatchRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * 최신순(만든 시각, ID). before가 있으면 그보다 앞선 행만.
	 */
	List<Row> find(String status, UUID companyId, Position before, int limit) {
		return jdbc.query(SELECT + """
			WHERE (CAST(:status AS text) IS NULL OR o.delivery_status = :status)
			  AND (CAST(:companyId AS uuid) IS NULL OR o.company_id = :companyId)
			  AND (CAST(:beforeAt AS timestamptz) IS NULL OR (o.created_at, o.id) < (:beforeAt, :beforeId))
			ORDER BY o.created_at DESC, o.id DESC
			LIMIT :limit
			""", new MapSqlParameterSource().addValue("status", status)
			.addValue("companyId", companyId)
			.addValue("beforeAt", before == null ? null : Timestamp.from(before.createdAt()))
			.addValue("beforeId", before == null ? null : before.id()).addValue("limit", limit),
			OperatorReanalysisDispatchRepository::row);
	}

	Optional<Row> findById(UUID id) {
		return jdbc.query(SELECT + "WHERE o.id = :id", new MapSqlParameterSource("id", id),
			OperatorReanalysisDispatchRepository::row).stream().findFirst();
	}

	private static Row row(ResultSet rs, int rowNum) throws SQLException {
		return new Row(rs.getObject("id", UUID.class), rs.getObject("company_id", UUID.class),
			rs.getString("company_name"), rs.getString("event_type"), rs.getString("trigger_type"),
			rs.getString("change_type"), rs.getString("data_basis"), rs.getString("delivery_status"),
			rs.getInt("attempt_count"), rs.getInt("max_attempts"), rs.getString("last_error"),
			instant(rs.getTimestamp("next_retry_at")), rs.getTimestamp("created_at").toInstant(),
			instant(rs.getTimestamp("delivered_at")));
	}

	private static Instant instant(Timestamp timestamp) {
		return timestamp == null ? null : timestamp.toInstant();
	}

	record Position(Instant createdAt, UUID id) {
	}

	record Row(UUID id, UUID companyId, String companyName, String eventType, String triggerType, String changeType,
			   String dataBasis, String deliveryStatus, int attemptCount, int maxAttempts, String lastError,
			   Instant nextRetryAt, Instant createdAt, Instant deliveredAt) {
	}
}

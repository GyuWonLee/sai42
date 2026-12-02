package a509.sai42.company.affiliation;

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
 * 종료된 소속 확인 요청(ERD 126)의 제출 서류 파기 상태(파기 3단계). 선점은 한 문장이라 저장소 작업 전에 커밋된다.
 * 결과 기록은 선점 토큰이 같을 때만 한다(잠금이 만료돼 다른 실행이 다시 잡았으면 0행).
 * 엔티티를 쓰는 처리와 겹치지 않게 version을 올린다.
 */
@Repository
class AffiliationDocumentRepository {

	private final NamedParameterJdbcTemplate jdbc;

	AffiliationDocumentRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	// 파기할 차례: 파기 대기, 재시도 시각이 된 실패, 잠금이 만료된 파기 중(그 실행이 멈췄다)
	private static final String DUE = """
		((disposal_status IN ('PENDING', 'FAILED')
		  AND (disposal_next_retry_at IS NULL OR disposal_next_retry_at <= :now))
		 OR (disposal_status = 'PROCESSING' AND disposal_lease_expires_at < :now))
		""";
	private static final String CLAIM = """
		WITH picked AS (
		    SELECT id FROM company_affiliation_requests
		    WHERE %s
		    FOR UPDATE SKIP LOCKED
		)
		UPDATE company_affiliation_requests r
		SET disposal_status = 'PROCESSING', disposal_lease_token = :token, disposal_lease_expires_at = :expiresAt,
		    version = r.version + 1
		FROM picked
		WHERE r.id = picked.id
		RETURNING r.id, r.submitted_documents_json::text AS documents, r.disposal_attempt_count
		""";

	/**
	 * 파기할 차례인 요청을 먼저 닫힌 순으로 PROCESSING으로 선점한다.
	 */
	List<DisposalTarget> claimDue(UUID leaseToken, Instant now, Instant leaseExpiresAt, int limit) {
		return claim(CLAIM.formatted(DUE + " ORDER BY closed_at, id LIMIT :limit"),
			params(leaseToken, now, leaseExpiresAt).addValue("limit", limit));
	}

	/**
	 * 이 요청이 파기할 차례면 선점한다(철회 직후 바로 파기).
	 */
	List<DisposalTarget> claimOne(UUID requestId, UUID leaseToken, Instant now, Instant leaseExpiresAt) {
		return claim(CLAIM.formatted("id = :requestId AND " + DUE),
			params(leaseToken, now, leaseExpiresAt).addValue("requestId", requestId));
	}

	private List<DisposalTarget> claim(String sql, MapSqlParameterSource params) {
		return jdbc.query(sql, params, (rs, rowNum) -> new DisposalTarget(rs.getObject("id", UUID.class),
			rs.getString("documents"), rs.getInt("disposal_attempt_count")));
	}

	private static MapSqlParameterSource params(UUID leaseToken, Instant now, Instant leaseExpiresAt) {
		return new MapSqlParameterSource().addValue("token", leaseToken).addValue("now", Timestamp.from(now))
			.addValue("expiresAt", Timestamp.from(leaseExpiresAt));
	}

	/**
	 * 모든 서류를 지웠다. 서류 목록은 저장 위치를 지우고 파기 시각을 적은 것으로 바꾼다.
	 */
	Optional<StateRow> markSucceeded(UUID requestId, UUID leaseToken, String documentsJson) {
		return recordResult("""
			UPDATE company_affiliation_requests
			SET disposal_status = 'SUCCEEDED', submitted_documents_json = CAST(:documents AS jsonb),
			    disposal_next_retry_at = NULL, disposal_lease_token = NULL, disposal_lease_expires_at = NULL,
			    version = version + 1
			WHERE id = :id AND disposal_lease_token = :token
			RETURNING %s
			""", new MapSqlParameterSource("id", requestId).addValue("token", leaseToken)
			.addValue("documents", documentsJson));
	}

	/**
	 * 서류 하나라도 지우지 못했다. 다음 시각에 다시 한다(지운 서류는 다음 시도에서 이미 지운 것으로 넘어간다).
	 *
	 * @param documentsJson 실패 사유를 적은 서류 목록. 목록을 읽지 못했으면 null(그대로 둔다)
	 */
	Optional<StateRow> markFailed(UUID requestId, UUID leaseToken, Instant nextRetryAt, String documentsJson) {
		return recordResult("""
			UPDATE company_affiliation_requests
			SET disposal_status = 'FAILED', disposal_attempt_count = disposal_attempt_count + 1,
			    disposal_next_retry_at = :nextRetryAt, disposal_lease_token = NULL, disposal_lease_expires_at = NULL,
			    submitted_documents_json = COALESCE(CAST(:documents AS jsonb), submitted_documents_json),
			    version = version + 1
			WHERE id = :id AND disposal_lease_token = :token
			RETURNING %s
			""", new MapSqlParameterSource("id", requestId).addValue("token", leaseToken)
			.addValue("nextRetryAt", Timestamp.from(nextRetryAt)).addValue("documents", documentsJson));
	}

	// 결과 기록은 이 선점 토큰으로 바꾼 행만 돌려준다(잠금을 잃어 0행이면 empty). 다시 읽지 않아 뒤따른 시도의 상태가 섞이지 않는다
	private Optional<StateRow> recordResult(String sql, MapSqlParameterSource params) {
		return jdbc.query(sql.formatted(STATE_COLUMNS), params, AffiliationDocumentRepository::stateRow).stream()
			.findFirst();
	}

	/**
	 * 운영자 수동 재시도 선점: 파기 대기·실패면 다음 재시도 시각과 관계없이 한 문장으로 선점한다. 자동 작업이 먼저 잡았거나
	 * (PROCESSING) 끝났으면 빈 목록이다. 호출한 쪽 트랜잭션에서 감사 기록과 함께 커밋한다.
	 */
	List<DisposalTarget> claimForRetry(UUID requestId, UUID leaseToken, Instant now, Instant leaseExpiresAt) {
		return claim(CLAIM.formatted("id = :requestId AND disposal_status IN ('PENDING', 'FAILED')"),
			params(leaseToken, now, leaseExpiresAt).addValue("requestId", requestId));
	}

	/**
	 * 파기 상태를 DB에서 바로 읽는다(같은 요청 안의 엔티티 캐시와 무관하게 파기 작업 결과를 본다).
	 */
	Optional<StateRow> state(UUID requestId) {
		return jdbc.query("SELECT " + STATE_COLUMNS + " FROM company_affiliation_requests WHERE id = :id",
			new MapSqlParameterSource("id", requestId), AffiliationDocumentRepository::stateRow).stream().findFirst();
	}

	private static final String STATE_COLUMNS = """
		company_id, status, disposal_status, disposal_attempt_count, disposal_next_retry_at,
		submitted_documents_json::text AS documents""";

	private static StateRow stateRow(ResultSet rs, int rowNum) throws SQLException {
		Timestamp next = rs.getTimestamp("disposal_next_retry_at");
		return new StateRow(rs.getObject("company_id", UUID.class), rs.getString("status"),
			rs.getString("disposal_status"), rs.getInt("disposal_attempt_count"),
			next == null ? null : next.toInstant(), rs.getString("documents"));
	}

	record StateRow(UUID companyId, String status, String disposalStatus, int attemptCount, Instant nextRetryAt,
					String documentsJson) {
	}

	/**
	 * @param documentsJson 제출 서류 목록(JSON 배열)
	 * @param attemptCount  지금까지 실패한 횟수
	 */
	record DisposalTarget(UUID requestId, String documentsJson, int attemptCount) {
	}
}

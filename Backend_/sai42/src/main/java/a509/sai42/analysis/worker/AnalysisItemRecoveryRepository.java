package a509.sai42.analysis.worker;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * 만료 점유 재큐잉(§2 재시작 복구, V202611091300_03). 실제 판단·전이는 {@code sp_be3_requeue_expired_analysis_item}이 잠금 아래에서 한다.
 * 운영에서는 원장 설정기의 RECOVERY 주체로 연결한 DataSource가 필요하다(그 밖의 역할은 42501). 빈은 복구 스위치가 켜질 때
 * {@code Be3LedgerConnectionConfiguration}이 recovery 전용 연결({@code sai42_be3_llm_recovery})로 만든다(11-11).
 */
public class AnalysisItemRecoveryRepository {

	public enum Outcome { REQUEUED, EXHAUSTED, LEASE_ACTIVE, HELD_ACTIVE_CALL, HELD_EXPIRED_CALL, HELD_UNKNOWN_CALL, STALE, NOT_FOUND }

	public record Candidate(UUID itemId, int attempt) {
	}

	private final NamedParameterJdbcTemplate jdbc;

	public AnalysisItemRecoveryRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/** 만료된(또는 토큰 없이 오래 멈춘) PROCESSING 항목 후보. 최종 판단은 {@link #requeue}가 잠금 아래에서 다시 한다. */
	public List<Candidate> expired(int limit, int legacyGraceSeconds) {
		if (limit < 1 || limit > 100) throw new IllegalArgumentException();
		return jdbc.query("""
			SELECT id, attempt_count FROM analysis_job_items
			WHERE item_status = 'PROCESSING'
			  AND COALESCE(lease_expires_at, updated_at + make_interval(secs => :grace)) <= clock_timestamp()
			ORDER BY COALESCE(lease_expires_at, updated_at), id LIMIT :limit
			""", Map.of("limit", limit, "grace", legacyGraceSeconds),
			(r, n) -> new Candidate(r.getObject("id", UUID.class), r.getInt("attempt_count")));
	}

	public Outcome requeue(Candidate candidate, int maxAttempts, int backoffSeconds, int legacyGraceSeconds) {
		String result = jdbc.queryForObject("SELECT sp_be3_requeue_expired_analysis_item(:item, :attempt, :max, :backoff, :grace)",
			new MapSqlParameterSource(Map.of("item", candidate.itemId(), "attempt", candidate.attempt(), "max", maxAttempts,
				"backoff", backoffSeconds, "grace", legacyGraceSeconds)), String.class);
		return Outcome.valueOf(result);
	}
}

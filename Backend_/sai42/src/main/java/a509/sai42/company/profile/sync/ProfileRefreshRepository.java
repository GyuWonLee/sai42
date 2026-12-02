package a509.sai42.company.profile.sync;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import a509.sai42.company.profile.ConnectedMembers;

/**
 * 정기 갱신 대상 기업과 출처·도메인별 마지막 성공 수집 시각(046 last_success_at, 수집 성공 때 SyncJobService가 채움).
 */
@Repository
class ProfileRefreshRepository {

	private final NamedParameterJdbcTemplate jdbc;

	ProfileRefreshRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * 이미 등록된 작업 멱등 키(유일 인덱스로 찾는다).
	 */
	Set<String> existingKeys(Collection<String> idempotencyKeys) {
		if (idempotencyKeys.isEmpty()) {
			return Set.of();
		}
		return Set.copyOf(jdbc.queryForList("""
			SELECT idempotency_key FROM external_api_sync_jobs WHERE idempotency_key IN (:keys)
			""", new MapSqlParameterSource("keys", idempotencyKeys), String.class));
	}

	/**
	 * 공공 자료 기준 시각(기업 정리, companies.public_data_reset_at). 정리한 적 없으면 empty.
	 */
	Optional<Instant> publicDataResetAt(UUID companyId) {
		return Optional.ofNullable(jdbc.queryForObject("SELECT public_data_reset_at FROM companies WHERE id = :companyId",
			new MapSqlParameterSource("companyId", companyId), Timestamp.class)).map(Timestamp::toInstant);
	}

	/**
	 * 공공 자료 기준 시각(기업 정리)이 있고 그 뒤 요청한 수집 작업이 없는 기업인지. 다시 가입하면 최초 수집을 다시 한다.
	 */
	boolean needsRebuildAfterReset(UUID companyId) {
		return Boolean.TRUE.equals(jdbc.queryForObject("""
			SELECT EXISTS (
			    SELECT 1 FROM companies c
			    WHERE c.id = :companyId AND c.public_data_reset_at IS NOT NULL
			      AND NOT EXISTS (
			        SELECT 1 FROM external_api_sync_jobs j
			        JOIN company_source_connections sc ON sc.id = j.company_source_connection_id
			        WHERE sc.company_id = c.id AND j.requested_at >= c.public_data_reset_at))
			""", new MapSqlParameterSource("companyId", companyId), Boolean.class));
	}

	/**
	 * 연결 회원이 있고 진행 중인(QUEUED·PROCESSING) 수집 작업이 없는 기업 전부. 마지막 성공이 가장 오래된 기업부터
	 * (한 번도 성공하지 않은 기업이 먼저). 주기가 된 기업 수 상한은 서비스가 센다(주기가 안 된 기업이 자리를 차지하지 않게).
	 *
	 * @return 기업 ID → ("출처/도메인" → 마지막 성공 시각). 수집한 적 없는 도메인은 들어 있지 않다
	 */
	Map<UUID, Map<String, Instant>> findTargets() {
		Map<UUID, Map<String, Instant>> targets = new LinkedHashMap<>();
		jdbc.query("""
			WITH picked AS (
			    SELECT c.id,
			           (SELECT min(sc.last_success_at) FROM company_source_connections sc WHERE sc.company_id = c.id)
			               AS oldest
			    FROM companies c
			    WHERE %s
			      AND NOT EXISTS (
			        SELECT 1 FROM external_api_sync_jobs j
			        JOIN company_source_connections sc ON sc.id = j.company_source_connection_id
			        WHERE sc.company_id = c.id AND j.job_status IN ('QUEUED', 'PROCESSING'))
			)
			SELECT p.id AS company_id, sc.source_system, sc.domain_code, sc.last_success_at
			FROM picked p
			LEFT JOIN company_source_connections sc ON sc.company_id = p.id
			ORDER BY p.oldest NULLS FIRST, p.id
			""".formatted(ConnectedMembers.exists("c.id")), new MapSqlParameterSource(), rs -> {
			Map<String, Instant> domains = targets.computeIfAbsent(rs.getObject("company_id", UUID.class),
				id -> new HashMap<>());
			Timestamp lastSuccess = rs.getTimestamp("last_success_at");
			if (rs.getString("source_system") != null && lastSuccess != null) {
				domains.put(rs.getString("source_system") + "/" + rs.getString("domain_code"), lastSuccess.toInstant());
			}
		});
		return targets;
	}
}

package a509.sai42.company.profile;

import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 확정 입력으로 쓸 수집 작업 고르기. 목록형 출처(KIPRIS 특허·NTIS 과제)는 가장 최근에 성공한 수집 작업 하나의 관측만 쓴다.
 * <ul>
 *   <li>쪽 상한을 넘으면 작업이 FAILED(PAGE_LIMIT_EXCEEDED)라 SUCCEEDED는 검색 결과 전체를 받은 수집이다. 실패한 재시도는 이전
 *       성공 작업을 대체하지 않는다(최근 시도는 수집 상태 latestAttempt로 따로 보인다)</li>
 *   <li>국민연금 사업장은 "성공한 작업들의 후보를 자료 월·완료 시각 순으로" 고르는 다른 규칙이라 쓰지 않는다
 *       (NpsEnrollmentRepository)</li>
 * </ul>
 */
@Repository
class CollectionJobRepository {

	private final NamedParameterJdbcTemplate jdbc;

	CollectionJobRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * @param operation 이 오퍼레이션을 부른 작업만(예: KIPRIS 등록 특허 조회). null이면 조건 없음
	 */
	Optional<UUID> latestSucceededJobId(UUID companyId, String sourceSystem, String operation) {
		return jdbc.queryForList("""
			SELECT j.id FROM external_api_sync_jobs j
			JOIN company_source_connections c ON c.id = j.company_source_connection_id
			WHERE c.company_id = :companyId AND j.source_system = :source AND j.job_status = 'SUCCEEDED'
			  AND %s
			  AND (CAST(:operation AS text) IS NULL OR EXISTS (
			      SELECT 1 FROM api_call a WHERE a.external_api_sync_job_id = j.id AND a.operation_name = :operation))
			ORDER BY j.completed_at DESC, j.id DESC
			LIMIT 1
			""".formatted(PublicDataCutoff.after("j.requested_at", "c.company_id")),
			new MapSqlParameterSource().addValue("companyId", companyId).addValue("source", sourceSystem)
			.addValue("operation", operation), UUID.class).stream().findFirst();
	}
}

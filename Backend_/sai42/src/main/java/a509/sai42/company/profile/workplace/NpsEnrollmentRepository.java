package a509.sai42.company.profile.workplace;

import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 국민연금 가입 확인 판정에 쓰는 사업장 후보(company_match_candidates)와 승인 후보의 월별 기록(company_employment_snapshots).
 */
@Repository
class NpsEnrollmentRepository {

	private final NamedParameterJdbcTemplate jdbc;

	NpsEnrollmentRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * 성공한 국민연금 수집에서 나온 후보. 실패한 수집(쪽 상한 초과 등)이 남긴 후보는 판정에 쓰지 않는다.
	 * 후보는 수집할 때마다 새 행이므로 자료 월 최신순, 같은 월이면 최근 성공 수집 순이다.
	 * 승인 후보면 그 후보로 남긴 월별 기록의 가입자 수를 함께 읽는다.
	 */
	List<Candidate> candidates(UUID companyId) {
		return jdbc.query("""
			SELECT c.candidate_business_key AS seq, c.candidate_identifiers_json ->> 'dataMonth' AS data_month,
			       c.review_status, (c.match_basis_json ->> 'active')::boolean AS active, s.subscriber_count
			FROM company_match_candidates c
			JOIN api_call a ON a.id = c.api_call_id
			JOIN external_api_sync_jobs j ON j.id = a.external_api_sync_job_id AND j.job_status = 'SUCCEEDED'
			LEFT JOIN LATERAL (
			    SELECT subscriber_count FROM company_employment_snapshots
			    WHERE company_match_candidate_id = c.id
			    ORDER BY basis_month DESC, created_at DESC
			    LIMIT 1
			) s ON TRUE
			WHERE c.company_id = :companyId AND c.candidate_type = :type
			ORDER BY c.candidate_identifiers_json ->> 'dataMonth' DESC, j.completed_at DESC, c.id DESC
			""", new MapSqlParameterSource("companyId", companyId).addValue("type",
			WorkplaceCandidateRepository.CANDIDATE_TYPE), (rs, rowNum) -> new Candidate(rs.getString("seq"),
			rs.getString("data_month"), rs.getString("review_status"), rs.getBoolean("active"),
			rs.getObject("subscriber_count", Long.class)));
	}

	/**
	 * @param dataMonth       자료 월(yyyyMM)
	 * @param active          그 월 자료에서 가입 중이었는지(수집 때 match_basis_json에 남긴 값)
	 * @param subscriberCount 승인 후보의 월별 기록 가입자 수. 기록이 없거나 원천이 주지 않았으면 null
	 */
	record Candidate(String seq, String dataMonth, String reviewStatus, boolean active, Long subscriberCount) {

		boolean approved() {
			return "APPROVED".equals(reviewStatus);
		}
	}
}

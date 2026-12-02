package a509.sai42.company.profile.collect;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 이전 수집에서 만든 NTIS 묶음 과제 키(090 match_basis_json.project). 묶음 내부 ID를 고정할 때 쓴다.
 */
@Repository
class NtisSeriesKeyRepository {

	private final NamedParameterJdbcTemplate jdbc;

	NtisSeriesKeyRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * 과제번호마다 그 번호가 든 묶음 과제 키. 예전 연도별 키(NTIS:번호-연도)는 묶음이 아니라서 뺀다.
	 */
	Map<String, Set<String>> findKeysByNumber(UUID companyId, Collection<String> projectNumbers) {
		Map<String, Set<String>> keys = new HashMap<>();
		if (projectNumbers.isEmpty()) {
			return keys;
		}
		jdbc.query("""
			SELECT DISTINCT r.project_number, s.match_basis_json ->> 'project' AS project_key
			FROM company_project_sources s
			JOIN company_projects p ON p.id = s.company_project_id
			JOIN company_rnd_projects r ON r.id = s.company_rnd_project_id
			WHERE p.company_id = :companyId AND r.project_number IN (:numbers)
			  AND s.match_basis_json ->> 'project' LIKE :prefix
			  AND s.match_basis_json ->> 'project' !~ '-[0-9]{4}$'
			""", new MapSqlParameterSource().addValue("companyId", companyId).addValue("numbers", projectNumbers)
			.addValue("prefix", NtisSeries.KEY_PREFIX + "%"), rs -> {
			keys.computeIfAbsent(rs.getString("project_number"), number -> new HashSet<>())
				.add(rs.getString("project_key"));
		});
		return keys;
	}
}

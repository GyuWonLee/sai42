package a509.sai42.company.profile;

import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.profile.EmployeeCountSelection.Dated;

/**
 * 직원 수 대표값({@link EmployeeCountSelection})의 "처음 나온 날"을 구하는 이력 조회. 모두 최신부터 돌려준다.
 */
@Repository
class EmployeeCountHistoryRepository {

	private final NamedParameterJdbcTemplate jdbc;

	EmployeeCountHistoryRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * 나라장터 업체 정보의 직원 수 관측(값 있는 것만). 날짜는 업체 정보 변경일(049 basis_date = chgDt), 없으면 관측일(KST).
	 * 회원이 지운 항목 값은 확정과 같은 조건으로 뺀다.
	 */
	List<Dated> g2bHistory(UUID companyId) {
		return jdbc.query("""
			SELECT (o.value_json ->> 'count')::bigint AS count,
			       COALESCE(o.basis_date, (o.observed_at AT TIME ZONE 'Asia/Seoul')::date) AS since
			FROM source_observations o
			JOIN api_call a ON a.id = o.api_call_id
			WHERE o.company_id = :companyId AND o.field_code = :field AND o.value_status = 'PRESENT'
			  AND a.service_name = 'UsrInfoService02' AND %s AND %s
			ORDER BY o.observed_at DESC, o.id DESC
			""".formatted(ProfileExclusionRepository.notExcluded("PROFILE_VALUE", ProfileExclusionRepository.VALUE_KEY),
			PublicDataCutoff.observationAfter("o")),
			new MapSqlParameterSource().addValue("companyId", companyId).addValue("field", ProfileFields.EMPLOYEE_COUNT),
			(rs, rowNum) -> new Dated(rs.getLong("count"), rs.getDate("since").toLocalDate()));
	}

	/**
	 * 회원 보완값 한 항목(item_id)의 버전 중 지금 버전까지(ACTIVE). 날짜는 입력일(KST).
	 *
	 * @param supplementId 지금 버전의 050 ID
	 */
	List<Dated> memberHistory(UUID supplementId) {
		return jdbc.query("""
			SELECT (u.value_json ->> 'count')::bigint AS count, (u.submitted_at AT TIME ZONE 'Asia/Seoul')::date AS since
			FROM user_supplements u
			JOIN user_supplements cur ON cur.id = :id
			WHERE u.company_id = cur.company_id AND u.item_id = cur.item_id AND u.item_version <= cur.item_version
			  AND u.item_status = 'ACTIVE'
			ORDER BY u.item_version DESC
			""", new MapSqlParameterSource("id", supplementId),
			(rs, rowNum) -> new Dated(rs.getLong("count"), rs.getDate("since").toLocalDate()));
	}
}

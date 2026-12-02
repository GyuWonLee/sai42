package a509.sai42.company.profile;

import java.sql.Date;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import a509.sai42.company.profile.collect.NtisProjectCollector;

/**
 * NTIS 연속 과제의 연도 행 관측(내부 항목 rndProjectYear). 확정 때 금액 구성 행마다 근거를 만든다.
 */
@Repository
class RndYearRecordRepository {

	private final NamedParameterJdbcTemplate jdbc;

	RndYearRecordRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * 수집 작업 하나가 남긴 연도 행 관측(과제번호 → 관측). 같은 번호는 수집기가 한 번만 남기지만 혹시 여럿이면 가장 최근 것.
	 */
	Map<String, YearRecord> findByJob(UUID companyId, UUID syncJobId) {
		Map<String, YearRecord> records = new LinkedHashMap<>();
		jdbc.query("""
			SELECT DISTINCT ON (o.scope_json ->> 'projectNumber') o.id, o.scope_json ->> 'projectNumber' AS project_number,
			       o.scope_json::text AS scope_json, o.value_json::text AS value_json, o.basis_date, o.verification_status
			FROM source_observations o
			JOIN api_call a ON a.id = o.api_call_id
			WHERE o.company_id = :companyId AND o.field_code = :field AND o.value_status = 'PRESENT'
			  AND a.external_api_sync_job_id = :jobId
			ORDER BY o.scope_json ->> 'projectNumber', o.observed_at DESC, o.id DESC
			""", new MapSqlParameterSource().addValue("companyId", companyId)
			.addValue("field", NtisProjectCollector.YEAR_FIELD).addValue("jobId", syncJobId), rs -> {
			Date basisDate = rs.getDate("basis_date");
			YearRecord record = new YearRecord(rs.getObject("id", UUID.class), rs.getString("project_number"),
				rs.getString("scope_json"), rs.getString("value_json"),
				basisDate == null ? null : basisDate.toLocalDate(), rs.getString("verification_status"));
			records.put(record.projectNumber(), record);
		});
		return records;
	}

	/**
	 * @param id 049 연도 행 관측 ID
	 */
	record YearRecord(UUID id, String projectNumber, String scopeJson, String valueJson, LocalDate basisDate,
					  String verificationStatus) {
	}
}

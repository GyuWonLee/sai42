package a509.sai42.company.profile;

import java.sql.Date;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import a509.sai42.company.profile.collect.PatentObservations;
import a509.sai42.integration.kipris.KiprisPatentClient;

/**
 * 프로필 특허 항목(patents, 빈 범위)을 만들 때 읽는 KIPRIS 등록 특허 관측과 관계(074).
 */
@Repository
class PatentRecordRepository {

	private final NamedParameterJdbcTemplate jdbc;
	private final CollectionJobRepository jobs;

	PatentRecordRepository(NamedParameterJdbcTemplate jdbc, CollectionJobRepository jobs) {
		this.jdbc = jdbc;
		this.jobs = jobs;
	}

	/**
	 * 가장 최근에 성공한 KIPRIS 등록 특허 조회(getAdvancedSearch를 부른 수집 작업)가 받은 특허 관측. 그 수집에 없는 특허(소멸 등)와
	 * 예전 이름 검색 관측은 쓰지 않는다. 회원이 지운 특허(company_profile_exclusions PATENT)와 예전 후보 확인에서 아님으로 둔
	 * 관계(REJECTED)는 뺀다. 출원일 최신순.
	 */
	List<PatentRecord> findCurrent(UUID companyId) {
		Optional<UUID> latest = jobs.latestSucceededJobId(companyId, KiprisPatentClient.SOURCE,
			KiprisPatentClient.PATENT_OPERATION);
		if (latest.isEmpty()) {
			return List.of();
		}
		return jdbc.query("""
			SELECT t.* FROM (
			    SELECT DISTINCT ON (o.scope_key) o.id, o.scope_json::text AS scope_json, o.scope_key,
			           o.value_json, o.basis_date, o.normalization_version, r.verification_status
			    FROM source_observations o
			    JOIN api_call a ON a.id = o.api_call_id AND a.external_api_sync_job_id = :jobId
			    JOIN patents p ON p.application_number = o.scope_json ->> 'applicationNo'
			    JOIN company_patent_relations r ON r.patent_id = p.id AND r.company_id = o.company_id
			    WHERE o.company_id = :companyId AND o.field_code = :field AND o.value_status = 'PRESENT'
			      AND r.verification_status <> 'REJECTED'
			      AND %s
			    ORDER BY o.scope_key, o.observed_at DESC, o.id DESC
			) t
			ORDER BY t.value_json ->> 'applicationDate' DESC NULLS LAST, t.scope_key
			""".formatted(ProfileExclusionRepository.notExcluded("PATENT", ProfileExclusionRepository.PATENT_KEY)),
			new MapSqlParameterSource().addValue("companyId", companyId)
			.addValue("field", PatentObservations.RECORD_FIELD).addValue("jobId", latest.get()), (rs, rowNum) -> {
			Date basisDate = rs.getDate("basis_date");
			return new PatentRecord(rs.getObject("id", UUID.class), rs.getString("scope_json"),
				rs.getString("scope_key"), rs.getString("value_json"),
				basisDate == null ? null : basisDate.toLocalDate(), rs.getString("normalization_version"),
				rs.getString("verification_status"));
		});
	}

	/**
	 * 범위가 없는 값의 scope_key(049·051과 같은 fn_scope_key).
	 */
	String emptyScopeKey() {
		return jdbc.queryForObject("SELECT fn_scope_key(CAST('{}' AS jsonb))", new MapSqlParameterSource(),
			String.class);
	}

	/**
	 * @param id                 049 관측 ID
	 * @param verificationStatus 074 관계 상태(특허고객번호로 받으면 VERIFIED)
	 */
	record PatentRecord(UUID id, String scopeJson, String scopeKey, String valueJson, LocalDate basisDate,
						String normalizationVersion, String verificationStatus) {
	}
}

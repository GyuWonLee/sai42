package a509.sai42.company.profile.view;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import a509.sai42.company.profile.PublicDataCutoff;
import a509.sai42.company.profile.collect.ProcurementProjects;

/**
 * 수행 실적의 화면용 부가 정보(전체 계약 금액·계약번호). 분석 입력(PerformanceRecord)에는 없어 확정 때 쓴 것과
 * 같은 관측(확정 시각까지 과제별 최신 1건)에서 읽는다. `company` 모듈 내부 조회다.
 */
@Component
class PerformanceDetails {

	private final NamedParameterJdbcTemplate jdbc;

	PerformanceDetails(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * @param recordIds PerformanceRecord.recordId(= 089 과제 ID, 관측 값의 projectId)
	 * @param basisAt   프로필 확정 시각
	 */
	Map<UUID, Detail> find(UUID companyId, Collection<UUID> recordIds, Instant basisAt) {
		if (recordIds.isEmpty()) {
			return Map.of();
		}
		Map<UUID, Detail> details = new HashMap<>();
		// 확정(ProfileFinalizer.performances)과 같은 기준으로 과제별 최신 관측 1건을 고른다.
		// 전체 금액은 원천 숫자 그대로(예: 123.00)라 원 미만을 버려 읽고, 숫자가 아니거나 음수·범위 밖이면 모름(null)이다.
		// CASE를 겹쳐 숫자인지 먼저 본 뒤에만 변환한다(AND는 평가 순서가 보장되지 않음)
		jdbc.query("""
			SELECT project_id, total_amount, contract_no FROM (
			    SELECT DISTINCT ON (field_code, scope_key) value_json ->> 'projectId' AS project_id,
			           CASE WHEN jsonb_typeof(value_json -> 'totalAmount') = 'number' THEN
			               CASE WHEN (value_json ->> 'totalAmount')::numeric >= 0
			                     AND (value_json ->> 'totalAmount')::numeric < 9223372036854775808
			                    THEN trunc((value_json ->> 'totalAmount')::numeric)::bigint END
			           END AS total_amount,
			           value_json ->> 'contractNo' AS contract_no
			    FROM source_observations
			    WHERE company_id = :companyId AND field_code IN (:fields) AND value_status = 'PRESENT'
			      AND observed_at <= :basisAt AND %s
			    ORDER BY field_code, scope_key, observed_at DESC, id DESC
			) latest
			WHERE project_id IN (:ids)
			""".formatted(PublicDataCutoff.observationAfter("source_observations")), new MapSqlParameterSource("companyId", companyId)
			.addValue("fields", List.of(ProcurementProjects.PERFORMANCE_FIELD, ProcurementProjects.RND_FIELD))
			.addValue("basisAt", Timestamp.from(basisAt))
			.addValue("ids", recordIds.stream().map(UUID::toString).toList()), rs -> {
			details.put(UUID.fromString(rs.getString("project_id")),
				new Detail(rs.getObject("total_amount", Long.class), rs.getString("contract_no")));
		});
		return details;
	}

	/**
	 * @param totalAmount 전체 계약(과제) 금액. 모르면 null
	 * @param contractNo  나라장터 확정 계약번호(차수 제외). 낙찰·R&amp;D면 null
	 */
	record Detail(Long totalAmount, String contractNo) {

		static final Detail NONE = new Detail(null, null);
	}
}

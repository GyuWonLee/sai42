package a509.sai42.analysis.result;

import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.analysis.eligibility.FilterResultJudge;
import a509.sai42.analysis.eligibility.StructuredFilterResults;
import a509.sai42.common.entity.IdGenerator;
import tools.jackson.databind.json.JsonMapper;

/**
 * 112 필터 결과 저장(§2, 11-10). 정형 제한 판정 행을 결과 저장 TX에서 RUNNING 101에 남긴다.
 * 같은 분석·규칙 코드는 한 번만 저장한다(재시도에서 같은 값이면 그대로 두고, 다른 값이면 거절).
 */
@Repository
public class AnalysisFilterResultRepository {

	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper json = new JsonMapper();

	public AnalysisFilterResultRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	@Transactional(propagation = Propagation.MANDATORY)
	public void save(UUID analysisId, List<StructuredFilterResults.Row> rows) {
		for (var row : rows) {
			var params = new MapSqlParameterSource("analysis", analysisId).addValue("code", row.ruleCode())
				.addValue("status", row.status().name()).addValue("reason", row.reason());
			List<String> existing = jdbc.queryForList("""
				SELECT application_status || '|' || reason_text FROM analysis_filter_results
				WHERE analysis_id = :analysis AND rule_code = :code
				""", params, String.class);
			if (!existing.isEmpty()) {
				if (!existing.getFirst().equals(row.status().name() + "|" + row.reason())) {
					throw new IllegalStateException("Filter result already saved with another judgment: " + row.ruleCode());
				}
				continue;
			}
			jdbc.update("""
				INSERT INTO analysis_filter_results(id, analysis_id, rule_code, application_status, reason_text,
				    input_refs_json, basis_refs_json, policy_version)
				VALUES(:id, :analysis, :code, :status, :reason, CAST(:inputs AS jsonb), CAST(:basis AS jsonb), :policy)
				""", params.addValue("id", IdGenerator.newId()).addValue("inputs", json.writeValueAsString(row.inputRefs()))
				.addValue("basis", json.writeValueAsString(row.basisRefs())).addValue("policy", StructuredFilterResults.POLICY_VERSION));
		}
	}

	/** 저장된 필터 상태(규칙 코드 순). 과업 적합도 결정과 최종화 재조합이 같은 값을 본다. */
	public List<FilterResultJudge.Status> statuses(UUID analysisId) {
		return jdbc.query("SELECT application_status FROM analysis_filter_results WHERE analysis_id = :analysis ORDER BY rule_code",
			new MapSqlParameterSource("analysis", analysisId), (r, n) -> FilterResultJudge.Status.valueOf(r.getString(1)));
	}
}

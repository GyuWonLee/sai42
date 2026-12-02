package a509.sai42.analysis.result;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * 분류 모델이 근거를 인용하지 않은 충족 조건에, 서버 정형 판정이 읽은 프로필 항목의 근거(056)를 채운다.
 * <p>업종·지역·제재·기업 규모 판정은 프로필 항목 하나의 값으로 정해지므로 그 항목의 근거가 판정 근거다
 * ({@code ServerEligibilityJudgments.structuredEvidence}와 같은 항목). 실적·인증처럼 판정기가 고른 기록이 근거인 조건은
 * 여기서 채우지 않는다(보류 유지). 근거는 이 분석이 고정한 프로필 버전의 056만 돌려준다.
 */
public final class ProfileFieldEvidenceSource implements AnalysisResultPersistence.EvidenceSource {

	private final NamedParameterJdbcTemplate jdbc;

	public ProfileFieldEvidenceSource(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = Objects.requireNonNull(jdbc);
	}

	@Override
	public Map<UUID, ? extends Collection<UUID>> supportingEvidence(UUID analysisId, Set<UUID> satisfiedRuleIds) {
		Map<UUID, Set<UUID>> found = new LinkedHashMap<>();
		if (analysisId == null || satisfiedRuleIds == null || satisfiedRuleIds.isEmpty()) return found;
		jdbc.query("""
			SELECT r.id AS rule_id, re.id AS evidence_id
			FROM company_opportunity_analyses a
			JOIN v_be3_eligibility_rule r ON r.id IN (:rules)
			JOIN (VALUES ('INDUSTRY_LICENSE', 'industryCodes'), ('REGION', 'headquartersRegion'), ('REGION', 'branchRegions'),
			             ('SANCTION', 'sanctionStatus'), ('COMPANY_SIZE', 'companySize')) m(subject, field)
			  ON m.subject = r.predicate_json -> 'comparison' ->> 'subject'
			JOIN company_profile_revision_values rv ON rv.company_profile_revision_id = a.company_profile_revision_id
			JOIN resolved_profile_values v ON v.id = rv.resolved_profile_value_id AND v.field_code = m.field
			JOIN resolved_profile_value_sources s ON s.resolved_profile_value_id = v.id
			JOIN company_evidence e
			  ON COALESCE(e.source_observation_id, e.user_supplement_id) = COALESCE(s.source_observation_id, s.user_supplement_id)
			JOIN company_profile_revision_evidence re
			  ON re.company_evidence_id = e.id AND re.company_profile_revision_id = a.company_profile_revision_id
			WHERE a.id = :analysis
			ORDER BY r.id, re.id
			""", new MapSqlParameterSource().addValue("analysis", analysisId).addValue("rules", satisfiedRuleIds), rs -> {
			found.computeIfAbsent(rs.getObject("rule_id", UUID.class), k -> new LinkedHashSet<>()).add(rs.getObject("evidence_id", UUID.class));
		});
		return found;
	}
}

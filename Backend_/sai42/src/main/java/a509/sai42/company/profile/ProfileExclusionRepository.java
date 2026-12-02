package a509.sai42.company.profile;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import a509.sai42.user.UserDisplayNames;
import a509.sai42.common.entity.IdGenerator;

/**
 * 회원이 지운 자동 수집 항목(company_profile_exclusions). 프로필 확정은 이 기록에 있는 대상을 뺀다
 * (ProfileFinalizer 관측·수행 이력 조회, PatentRecordRepository).
 */
@Repository
public class ProfileExclusionRepository {

	private final NamedParameterJdbcTemplate jdbc;

	ProfileExclusionRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	// 관측(별칭 o)에서 대상 키를 만드는 식. 확정 필터와 근거 가용성 조회가 같은 정의를 쓴다
	public static final String PERFORMANCE_KEY = "o.value_json ->> 'projectId'";
	public static final String PATENT_KEY = "o.scope_json ->> 'applicationNo'";
	public static final String VALUE_KEY = "o.field_code || '|' || o.scope_key";

	/**
	 * 확정 조회에서 지운 대상을 빼는 SQL 조건. 관측 별칭은 o다.
	 *
	 * @param targetType 대상 종류(PERFORMANCE_RECORD·PATENT·PROFILE_VALUE)
	 * @param keyExpr    관측에서 대상 키를 만드는 SQL 식
	 */
	public static String notExcluded(String targetType, String keyExpr) {
		return """
			NOT EXISTS (SELECT 1 FROM company_profile_exclusions x
			    WHERE x.company_id = o.company_id AND x.target_type = '%s' AND x.target_key = %s)"""
			.formatted(targetType, keyExpr);
	}

	/**
	 * NTIS 묶음이 나중에 다시 묶여 내부 ID가 바뀌어도(CONFLICT 등) 계속 빼는 조건. 지운 과제(090으로 연결된 070)의 과제번호가 이 관측의
	 * 연결 번호(amountComposition.linkedProjectNumbers)에 하나라도 있으면 뺀다. 관측 별칭은 o다.
	 */
	public static String notExcludedSeries() {
		return """
			NOT EXISTS (SELECT 1 FROM company_profile_exclusions x
			    JOIN company_project_sources s ON s.company_project_id::text = x.target_key
			    JOIN company_rnd_projects r ON r.id = s.company_rnd_project_id
			    WHERE x.company_id = o.company_id AND x.target_type = 'PERFORMANCE_RECORD'
			      AND (o.value_json -> 'amountComposition' -> 'linkedProjectNumbers')
			          @> jsonb_build_array(r.project_number))""";
	}

	/**
	 * 근거(별칭 e, 관측 별칭 o — 근거에 관측이 없으면 o는 NULL)가 지운 대상의 근거인지. 근거 가용성 조회가 BLOCKED로 돌려준다.
	 * 수행 이력은 관측의 과제 ID나 근거가 연결된 과제(092, NTIS 연도 행 근거는 이쪽으로만 찾음), 특허는 출원번호, 항목 값은
	 * 항목 키·범위로 찾는다. 특허 키는 특허 관측(PatentObservations.RECORD_FIELD)일 때만 본다
	 */
	public static String excludedEvidence(String patentField) {
		return """
			EXISTS (SELECT 1 FROM company_profile_exclusions x
			    WHERE x.company_id = e.company_id AND (
			        (x.target_type = 'PERFORMANCE_RECORD' AND (x.target_key = %s
			            OR x.target_key IN (SELECT pe.company_project_id::text FROM company_project_evidence pe
			                WHERE pe.company_evidence_id = e.id)))
			        OR (x.target_type = 'PATENT' AND o.field_code = '%s' AND x.target_key = %s)
			        OR (x.target_type = 'PROFILE_VALUE' AND x.target_key = %s)))"""
			.formatted(PERFORMANCE_KEY, patentField, PATENT_KEY, VALUE_KEY);
	}

	/**
	 * 항목 값 제외 키(항목 키 + '|' + fn_scope_key(범위)). 관측의 scope_key와 같은 함수로 만든다.
	 */
	public String valueKey(String field, String scopeJson) {
		return field + "|" + jdbc.queryForObject("SELECT fn_scope_key(CAST(:scope AS jsonb))",
			new MapSqlParameterSource("scope", scopeJson), String.class);
	}

	/**
	 * 제외를 남긴다. 이미 있으면 아무것도 바꾸지 않는다.
	 *
	 * @return 새로 남겼으면 true
	 */
	public boolean insert(UUID companyId, String targetType, String targetKey, UUID userId, Instant now) {
		return jdbc.update("""
			INSERT INTO company_profile_exclusions (id, company_id, target_type, target_key, excluded_by_user_id,
			    excluded_at)
			VALUES (:id, :companyId, :type, :key, :userId, :now)
			ON CONFLICT ON CONSTRAINT uq_profile_exclusions_target DO NOTHING
			""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("companyId", companyId)
			.addValue("type", targetType).addValue("key", targetKey).addValue("userId", userId)
			.addValue("now", Timestamp.from(now))) == 1;
	}

	public Optional<Exclusion> find(UUID companyId, String targetType, String targetKey) {
		return jdbc.query("""
			SELECT x.excluded_at,
			       %s AS excluded_by
			FROM company_profile_exclusions x
			JOIN users u ON u.id = x.excluded_by_user_id
			WHERE x.company_id = :companyId AND x.target_type = :type AND x.target_key = :key
			""".formatted(UserDisplayNames.sql("u")), new MapSqlParameterSource().addValue("companyId", companyId).addValue("type", targetType)
			.addValue("key", targetKey), (rs, rowNum) ->
			new Exclusion(rs.getString("excluded_by"), rs.getTimestamp("excluded_at").toInstant()))
			.stream().findFirst();
	}

	/**
	 * @param excludedByName 지운 회원 이름(탈퇴했으면 "탈퇴한 회원")
	 */
	public record Exclusion(String excludedByName, Instant excludedAt) {
	}
}

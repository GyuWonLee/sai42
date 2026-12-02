package a509.sai42.company.profile;

import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import a509.sai42.company.adminchange.AdminChangeReviewRepository;

/**
 * 회원 보완값(ERD 050) 조회. 프로필 확정이 연결 회원용(COMPANY_SHARED) 대표값을 고를 때 쓴다.
 */
@Repository
public class SupplementRepository {

	private final NamedParameterJdbcTemplate jdbc;

	public SupplementRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * 항목(item_id)마다 최신 버전이 ACTIVE인 보완값. 최신 버전이 DELETED면 그 항목은 빠진다. 최근 제출 순이다.
	 * 관리자 변경 재확인 보류 중인 항목도 빠진다(새 관리자가 유지를 정하면 다시 들어온다).
	 * scope_key는 049 관측과 같은 fn_scope_key로 만들어 같은 범위끼리 비교한다.
	 */
	public List<ActiveSupplement> findActive(UUID companyId) {
		return jdbc.query("""
			SELECT u.id, u.item_id, u.submitted_at, u.field_code, u.scope_json::text AS scope_json,
			       fn_scope_key(u.scope_json) AS scope_key,
			       u.value_json::text AS value_json, u.verification_status, u.basis_date, u.unit, u.supplement_type,
			       ack.value_json::text AS acknowledged_value_json
			FROM user_supplements u
			LEFT JOIN source_observations ack ON ack.id = u.conflict_acknowledged_observation_id
			WHERE u.company_id = :companyId AND u.item_status = 'ACTIVE'
			  AND NOT EXISTS (SELECT 1 FROM user_supplements newer
			                  WHERE newer.company_id = u.company_id AND newer.item_id = u.item_id
			                    AND newer.item_version > u.item_version)
			  AND NOT %s
			ORDER BY u.submitted_at DESC, u.id DESC
			""".formatted(AdminChangeReviewRepository.heldItem("u")), new MapSqlParameterSource("companyId", companyId),
			(rs, rowNum) -> {
			Date basisDate = rs.getDate("basis_date");
			return new ActiveSupplement(rs.getObject("id", UUID.class), rs.getObject("item_id", UUID.class),
				rs.getTimestamp("submitted_at").toInstant(), rs.getString("field_code"),
				rs.getString("scope_json"), rs.getString("scope_key"), rs.getString("value_json"),
				rs.getString("verification_status"), basisDate == null ? null : basisDate.toLocalDate(),
				rs.getString("unit"), rs.getString("supplement_type"), rs.getString("acknowledged_value_json"));
		});
	}

	/**
	 * @param valueJson             jsonb 정규 문자열(관측 value_json과 그대로 비교한다)
	 * @param acknowledgedValueJson 공공 값과 다른 입력을 회원이 확인할 때 본 공공 관측 값. 확인 기록이 없으면 null
	 */
	public record ActiveSupplement(UUID id, UUID itemId, Instant submittedAt, String field, String scopeJson,
								   String scopeKey, String valueJson,
								   String verificationStatus, LocalDate basisDate, String unit, String supplementType,
								   String acknowledgedValueJson) {
	}
}

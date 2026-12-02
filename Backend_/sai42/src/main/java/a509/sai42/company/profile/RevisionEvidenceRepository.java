package a509.sai42.company.profile;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 고정 프로필 버전 근거(056)의 고정 내용 조회(분석 입력 고정). 056 → 055 → 출처(049 관측·041 호출 또는 050 보완) →
 * 문서 확인 보완이면 079 → 078 → 077(문서·처리 시도·위치·원문 조각).
 */
@Repository
class RevisionEvidenceRepository {

	private final NamedParameterJdbcTemplate jdbc;

	RevisionEvidenceRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * 이 기업·이 버전의 근거만(범위 밖 ID는 결과에 없다). 위치가 빈 객체면 null.
	 */
	List<Row> find(UUID companyId, UUID revisionId, Collection<UUID> ids) {
		return jdbc.query("""
			SELECT re.id, e.evidence_type, e.title, re.canonical_text, re.evidence_hash,
			       e.structured_value_json ->> 'field' AS stored_field,
			       (e.structured_value_json -> 'scope')::text AS scope_json,
			       (e.structured_value_json -> 'value')::text AS value_json,
			       e.user_supplement_id, u.item_id, u.supplement_type, o.observed_at, a.source_system, a.service_name,
			       er.company_document_id, ev.company_document_extraction_run_id,
			       NULLIF(ev.location_json, '{}'::jsonb)::text AS location_json, ev.raw_text
			FROM company_profile_revision_evidence re
			JOIN company_evidence e ON e.id = re.company_evidence_id
			LEFT JOIN user_supplements u ON u.id = e.user_supplement_id
			LEFT JOIN source_observations o ON o.id = e.source_observation_id
			LEFT JOIN api_call a ON a.id = o.api_call_id
			LEFT JOIN company_document_value_reviews vr ON vr.id = u.company_document_value_review_id
			LEFT JOIN company_document_extracted_values ev ON ev.id = vr.company_document_extracted_value_id
			LEFT JOIN company_document_extraction_runs er ON er.id = ev.company_document_extraction_run_id
			WHERE re.company_profile_revision_id = :revisionId AND e.company_id = :companyId AND re.id IN (:ids)
			""", new MapSqlParameterSource().addValue("revisionId", revisionId).addValue("companyId", companyId)
			.addValue("ids", ids), (rs, rowNum) -> {
			Timestamp observedAt = rs.getTimestamp("observed_at");
			return new Row(rs.getObject("id", UUID.class), rs.getString("evidence_type"), rs.getString("title"),
				rs.getString("canonical_text"), rs.getString("evidence_hash"), rs.getString("stored_field"),
				rs.getString("scope_json"), rs.getString("value_json"), rs.getObject("user_supplement_id", UUID.class),
				rs.getObject("item_id", UUID.class), rs.getString("supplement_type"),
				observedAt == null ? null : observedAt.toInstant(), rs.getString("source_system"),
				rs.getString("service_name"), rs.getObject("company_document_id", UUID.class),
				rs.getObject("company_document_extraction_run_id", UUID.class), rs.getString("location_json"),
				rs.getString("raw_text"));
		});
	}

	/**
	 * @param storedField   055에 남은 field(출처마다 한 행이라 처음 쓴 field). 이 버전의 field는 canonicalText 첫 줄
	 * @param supplementId  회원 자료 근거면 050 행 ID, 공개 원천이면 null
	 * @param supplementType DIRECT_INPUT·DOCUMENT_REVIEW
	 */
	record Row(UUID id, String evidenceType, String title, String canonicalText, String evidenceHash,
			   String storedField, String scopeJson, String valueJson, UUID supplementId, UUID itemId,
			   String supplementType, Instant observedAt, String sourceSystem, String serviceName, UUID documentId,
			   UUID extractionId, String locationJson, String rawText) {
	}
}

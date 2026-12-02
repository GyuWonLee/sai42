package a509.sai42.company.abandonment;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 마지막 회원이 떠난 기업 정리의 마지막 단계: 회원이 넣은 내용을 비운다(재확정 뒤, 같은 트랜잭션). 다른 팀 표가 FK로 가리켜
 * 행은 지우지 않고 내용 칸만 비운다. 공공 수집 관측·근거와 이번 재확정본은 그대로 둔다.
 * <ul>
 *   <li>077 문서 파일명, 078 추출 후보, 079 후보 확인: 그 기업 문서 전부(전에 지운 문서 포함)</li>
 *   <li>050 직접 보완: 모든 버전. 055 근거: 회원 입력·문서 확인 출처만. 051 해석값: 회원 보완을 출처로 가진 기업 공유 값</li>
 *   <li>053 확정본(공개·기업 공유)·056 그 근거: 이번 재확정본을 뺀 전부. 비운 시각(content_purged_at)이 있는 확정본은 읽는 쪽이
 *       없는 것으로 본다</li>
 * </ul>
 * JSON null을 넣을 수 없는 값 칸은 {@value #PURGED_VALUE}, 빈 문자열을 넣을 수 없는 해시 칸은 {@value #PURGED}로 둔다.
 */
@Repository
class CompanyAbandonmentPurgeRepository {

	static final String PURGED = "PURGED";
	static final String PURGED_VALUE = "{\"valueStatus\":\"PURGED\"}";

	private final NamedParameterJdbcTemplate jdbc;

	CompanyAbandonmentPurgeRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * @param keptRevisionIds 이번 정리에서 새로 확정한 버전(비우지 않는다)
	 */
	void purge(UUID companyId, Collection<UUID> keptRevisionIds, Instant now) {
		MapSqlParameterSource params = new MapSqlParameterSource("companyId", companyId)
			// 배열 문자열로 넘긴다(목록 값은 IN 자리표시자로 펼쳐지고, 빈 목록이면 SQL 오류다)
			.addValue("kept", keptRevisionIds.stream().map(UUID::toString).collect(Collectors.joining(",", "{", "}")))
			.addValue("purged", PURGED).addValue("purgedValue", PURGED_VALUE).addValue("now", Timestamp.from(now));
		purgeDocuments(params);
		purgeSupplementsAndEvidence(params);
		purgeRevisions(params);
	}

	private void purgeDocuments(MapSqlParameterSource params) {
		jdbc.update("""
			UPDATE company_documents SET original_name = '삭제된 문서', display_name = NULL WHERE company_id = :companyId
			""", params);
		// 그 기업 문서(전에 지운 문서 포함)의 추출 후보
		String candidates = """
			SELECT v.id FROM company_document_extracted_values v
			JOIN company_document_extraction_runs run ON run.id = v.company_document_extraction_run_id
			JOIN company_documents d ON d.id = run.company_document_id
			WHERE d.company_id = :companyId
			""";
		jdbc.update("""
			UPDATE company_document_value_reviews
			SET review_reason = NULL,
			    final_value_json = CASE WHEN final_value_json IS NOT NULL THEN CAST(:purgedValue AS jsonb) END
			WHERE company_document_extracted_value_id IN (%s)
			""".formatted(candidates), params);
		jdbc.update("""
			UPDATE company_document_extracted_values SET proposed_value_json = NULL, raw_text = NULL, location_json = NULL
			WHERE id IN (%s)
			""".formatted(candidates), params);
	}

	private void purgeSupplementsAndEvidence(MapSqlParameterSource params) {
		jdbc.update("""
			UPDATE resolved_profile_values rv SET value_json = CAST(:purgedValue AS jsonb), value_hash = :purged
			WHERE rv.company_id = :companyId AND rv.data_basis = 'COMPANY_SHARED'
			  AND EXISTS (SELECT 1 FROM resolved_profile_value_sources s
			              WHERE s.resolved_profile_value_id = rv.id AND s.user_supplement_id IS NOT NULL)
			""", params);
		jdbc.update("""
			UPDATE company_evidence
			SET title = '삭제된 근거', summary_text = NULL, structured_value_json = '{}'::jsonb, content_hash = :purged
			WHERE company_id = :companyId AND user_supplement_id IS NOT NULL
			""", params);
		jdbc.update("""
			UPDATE user_supplements
			SET value_json = CAST(:purgedValue AS jsonb), value_raw = NULL, scope_json = '{}'::jsonb
			WHERE company_id = :companyId
			""", params);
	}

	private void purgeRevisions(MapSqlParameterSource params) {
		// 공개 확정본도 옛 공공 값이라 비운다(이번 재확정본은 기준 시각 뒤 자료로만 만들어 남긴다)
		String target = """
			SELECT id FROM company_profile_revisions
			WHERE company_id = :companyId AND id <> ALL (CAST(:kept AS uuid[]))
			""";
		// 056은 append-only라 앱이 직접 고칠 수 없다. 정리 대기·연결 회원 없음을 확인하는 소유자 함수로만 비운다(V202611102300_01)
		jdbc.queryForObject("SELECT fn_be1_purge_profile_evidence(:companyId, CAST(:kept AS uuid[]))", params, Integer.class);
		jdbc.update("""
			UPDATE company_profile_revisions
			SET features_json = jsonb_build_object('schema_version', features_json -> 'schema_version',
			                                       'collection_state', features_json -> 'collection_state'),
			    frozen_inputs_json = '{}'::jsonb, profile_hash = :purged, content_purged_at = :now
			WHERE id IN (%s)
			""".formatted(target), params);
	}

}

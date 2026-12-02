package a509.sai42.notice.preparation;

import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * 준비 항목으로 쓸 106 제출 서류의 범위(DB-03 2부 M2 이후).
 *
 * <ul>
 *   <li>한 공고 버전에 결과 세트(R)가 여럿일 수 있으므로 "그 버전의 행 전부"를 읽지 않는다.</li>
 *   <li>채택(S0)이 있으면: 채택 묶음의 검토(S2)가 {@value #SUBMISSION_AREA} 영역으로 채택한 R의 행만.</li>
 *   <li>채택이 없으면: 결과 세트에 속하지 않은 기존 행만(구조화 도입 전 행).</li>
 * </ul>
 *
 * <p>SQL 조각은 106 별칭 {@code s}와 파라미터 {@code :reqRev}(요구를 읽을 공고 버전 = 신청 단위면 부모 버전)를 쓴다.</p>
 */
public final class SubmissionRequirementSource {

	/** AI 결과 영역 이름(초안 v1.1 후보). 값 목록 확정 시 함께 바꾼다. */
	static final String SUBMISSION_AREA = "BID_SUBMISSION";

	private static final String ADOPTED_SETS = """
		SELECT raa.result_set_id FROM notice_adoption_pointer p
		JOIN notice_adoption_bundle b ON b.id = p.adoption_bundle_id
		JOIN notice_review_area_adoption raa ON raa.review_snapshot_id = b.review_snapshot_id AND raa.area = '%s'
		WHERE p.opportunity_revision_id = :reqRev
		""".formatted(SUBMISSION_AREA);

	/** 쓸 수 있는 106 행 조건(별칭 s). */
	public static final String USABLE = """
		 s.opportunity_revision_id = :reqRev
		AND CASE WHEN EXISTS (SELECT 1 FROM notice_adoption_pointer ap WHERE ap.opportunity_revision_id = :reqRev)
		         THEN s.result_set_id IN (%s)
		         ELSE s.result_set_id IS NULL END
		""".formatted(ADOPTED_SETS);

	private SubmissionRequirementSource() {
	}

	/**
	 * 준비 항목 출처 상태(FE 요청 2026-11-06).
	 *
	 * @return EXTRACTED(쓸 수 있는 106이 1개 이상) / NONE_FOUND(채택된 제출 영역을 처리했으나 0건) /
	 *         NOT_EXTRACTED(구조화 결과가 없거나 채택 전, 또는 제출 영역을 처리하지 못함)
	 */
	static String status(NamedParameterJdbcTemplate jdbc, UUID requirementRevisionId) {
		MapSqlParameterSource p = new MapSqlParameterSource("reqRev", requirementRevisionId);
		Integer usable = jdbc.queryForObject("SELECT count(*) FROM submission_requirements s WHERE " + USABLE, p,
			Integer.class);
		if (usable != null && usable > 0) {
			return "EXTRACTED";
		}
		Integer processedEmpty = jdbc.queryForObject("""
			SELECT count(*) FROM notice_result_set_area a
			WHERE a.area = :area AND a.area_status IN ('SUCCEEDED', 'NOT_FOUND_IN_PROCESSED_INPUT')
			  AND a.result_set_id IN (%s)
			""".formatted(ADOPTED_SETS), p.addValue("area", SUBMISSION_AREA), Integer.class);
		return processedEmpty != null && processedEmpty > 0 ? "NONE_FOUND" : "NOT_EXTRACTED";
	}
}

package a509.sai42.notice.structuring;

import java.util.ArrayList;
import java.util.List;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 구조화 결과 영역 상태별 건수(BE3 11-11 3번: 평가 항목 없는 공고 비율 파악).
 *
 * <p>채택된 공고만 세면 안 된다: 자동 경로는 자격·평가·과업 중 하나라도 채택되지 않으면 묶음을 만들지 않으므로(정상 0건 결정 전),
 * 평가 항목이 없는 공고는 채택에 나오지 않는다. 그래서 <b>공고 현재 확정 버전마다 가장 최근에 봉인된 AI 구조화 결과(R)</b>의 영역 상태를
 * 세고, 그 버전이 채택됐는지를 함께 준다.</p>
 *
 * <ul>
 *   <li>대상: ANNOUNCEMENT의 가장 높은 FINALIZED 버전, 취소 아님, 시도에 묶인(AI) 봉인 R이 있는 것. R이 여럿이면 봉인 시각이 가장 늦은 것.</li>
 *   <li>영역: {@link #AREAS}(BE3 고정 입력의 세 영역).</li>
 *   <li>상태 묶음: 항목 있음({@value #HAS_ITEMS}, SUCCEEDED·항목 1개 이상), 정상 0건({@value #EMPTY}, SUCCEEDED 또는
 *       NOT_FOUND_IN_PROCESSED_INPUT이고 항목 수 0), 항목 수 미상({@value #COUNT_UNKNOWN}, 같은 상태인데 항목 수 NULL), 영역 행 없음({@value #MISSING}), 그 밖은 R 영역 상태 원값(PARTIAL·FAILED·NOT_EXECUTED 등).</li>
 * </ul>
 */
@Component
public class NoticeResultAreaStatusQuery {

	public static final List<String> AREAS = List.of("ELIGIBILITY", "EVALUATION", "TASK");
	public static final String HAS_ITEMS = "HAS_ITEMS";
	public static final String EMPTY = "EMPTY";
	public static final String MISSING = "MISSING";
	/** SUCCEEDED·NOT_FOUND_IN_PROCESSED_INPUT인데 항목 수가 비어 있음(AI 리뷰: 정상 0건과 섞지 않는다). */
	public static final String COUNT_UNKNOWN = "COUNT_UNKNOWN";

	/**
	 * @param area    영역
	 * @param status  상태 묶음
	 * @param adopted 그 버전에 채택(S0)이 있는지
	 * @param count   공고 버전 수
	 */
	public record Row(String area, String status, boolean adopted, int count) {
	}

	private final NamedParameterJdbcTemplate jdbc;

	public NoticeResultAreaStatusQuery(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/** 영역·상태·채택 여부별 건수(영역 순, 건수 많은 순). */
	@Transactional(readOnly = true)
	public List<Row> counts() {
		List<Row> rows = new ArrayList<>();
		jdbc.query("""
			WITH target AS (
			  SELECT r.id,
			         EXISTS (SELECT 1 FROM notice_adoption_pointer p WHERE p.opportunity_revision_id = r.id) AS adopted,
			         (SELECT s.id FROM notice_result_set s
			          WHERE s.opportunity_revision_id = r.id AND s.set_status = 'SEALED' AND s.processing_run_id IS NOT NULL
			          ORDER BY s.sealed_at DESC, s.id DESC LIMIT 1) AS set_id
			  FROM opportunity_revision r
			  JOIN opportunity o ON o.id = r.opportunity_id
			  WHERE r.revision_status = 'FINALIZED' AND o.unit_type = 'ANNOUNCEMENT' AND o.record_status <> 'CANCELLED'
			    AND r.revision_no = (SELECT max(x.revision_no) FROM opportunity_revision x
			                         WHERE x.opportunity_id = r.opportunity_id AND x.revision_status = 'FINALIZED')
			)
			SELECT area.name AS area,
			       CASE
			         WHEN a.area_status IS NULL THEN :missing
			         WHEN a.area_status IN ('SUCCEEDED', 'NOT_FOUND_IN_PROCESSED_INPUT') AND a.item_count IS NULL THEN :countUnknown
			         WHEN a.area_status = 'SUCCEEDED' AND a.item_count > 0 THEN :hasItems
			         WHEN a.area_status IN ('SUCCEEDED', 'NOT_FOUND_IN_PROCESSED_INPUT') AND a.item_count = 0 THEN :empty
			         ELSE a.area_status
			       END AS status,
			       t.adopted, count(*) AS n
			FROM target t
			CROSS JOIN unnest(CAST(:areas AS text[])) AS area(name)
			LEFT JOIN notice_result_set_area a ON a.result_set_id = t.set_id AND a.area = area.name
			WHERE t.set_id IS NOT NULL
			GROUP BY 1, 2, 3
			ORDER BY array_position(CAST(:areas AS text[]), area.name), n DESC, status, t.adopted
			""", new MapSqlParameterSource("areas", AREAS.toArray(String[]::new)).addValue("missing", MISSING)
			.addValue("hasItems", HAS_ITEMS).addValue("empty", EMPTY).addValue("countUnknown", COUNT_UNKNOWN), rs -> {
				rows.add(new Row(rs.getString("area"), rs.getString("status"), rs.getBoolean("adopted"), rs.getInt("n")));
			});
		return rows;
	}
}

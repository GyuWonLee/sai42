package a509.sai42.analysis.worker;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * 분석 항목(111)의 보류·실패 사유별 건수(11-11, 체크리스트 §3). 항목은 {@link AnalysisItemFailureRecorder}가 오류 종류
 * ({@code error_code}, 예: PLAN_NOT_READY)와 사유 코드({@code error_message}, 예: NO_OFFICIAL_CRITERIA·INPUT_NOT_READY)로 닫는다.
 * 평가 항목이 없는 공고(BE2 자동 경로에서 평가 영역을 채택하지 않은 공고 포함)가 얼마나 보류되는지 운영에서 셀 때 쓴다.
 * 공고·회사 식별자나 원문은 담지 않는다.
 */
@Repository
public class AnalysisHoldReasonRepository {

	/** @param reason 사유 코드. 사유 코드 없이 닫힌 항목은 null */
	public record ReasonCount(String code, String reason, long items, long notices) {}

	private final NamedParameterJdbcTemplate jdbc;

	public AnalysisHoldReasonRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/** {@code since} 이후 닫힌 실패 항목을 오류 종류·사유 코드별로 센다(많은 순). 같은 공고가 여러 회사에서 보류되면 공고 수는 한 번. */
	@Transactional(readOnly = true)
	public List<ReasonCount> since(Instant since) {
		Objects.requireNonNull(since);
		return jdbc.query("""
			SELECT error_code, error_message, count(*) items, count(DISTINCT opportunity_id) notices
			FROM analysis_job_items
			WHERE item_status = 'FAILED' AND completed_at >= :since AND error_code IS NOT NULL
			GROUP BY error_code, error_message
			ORDER BY count(*) DESC, error_code, error_message NULLS LAST
			""", new MapSqlParameterSource("since", java.sql.Timestamp.from(since)),
			(r, n) -> new ReasonCount(r.getString("error_code"), r.getString("error_message"), r.getLong("items"), r.getLong("notices")));
	}
}

package a509.sai42.notice.structuring;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 보류 사유별 건수(BE3·AI 11-11 요청). 아직 채택(S0)이 없는 공고 현재 확정 버전을 한 버전에 사유 하나로 센다.
 *
 * <p>사유는 아래 순서로 처음 맞는 것 하나다.</p>
 * <ol>
 *   <li>{@value #RUNNING}: 실행 중(QUEUED·PROCESSING) 구조화 시도가 있다.</li>
 *   <li>S1 보류 사유({@link InputSelectionAutoRule#NO_DOCUMENTS}, {@link InputSelectionAutoRule#REASON_ORDER}) — S1 규칙과 같은 판정식.</li>
 *   <li>{@value #RETRY_APPROVAL_REQUIRED}[{@code :<마지막 시도 error_code>}]: 유료 모델 호출이 나갔고(또는 모름) 쓰지 않은 운영자
 *       승인이 없다. 뒤 구간 보류(S2 차단, AREA_NOT_ADOPTED, CORE_TASKS_NOT_SELECTED 등)는 늘 유료 호출 뒤에 생기므로 마지막 시도의 사유를 붙여
 *       보여 준다(예: {@code RETRY_APPROVAL_REQUIRED:CORE_TASKS_NOT_SELECTED}).</li>
 *   <li>{@value #ATTEMPTS_EXHAUSTED}: 시도 3회를 다 썼다.</li>
 *   <li>{@code ATTEMPT_FAILED:<error_code>}: 마지막 시도가 실패·취소로 끝났고 유료 호출은 없었다(유료 호출 뒤 보류는 위 항목에
 *       사유가 붙어 나온다). 운영자가 재시도를 승인해 승인이 남아 있는 버전도 여기로 온다.</li>
 *   <li>{@value #WAITING}: 구조화할 수 있고 아직 시작하지 않았다.</li>
 * </ol>
 */
@Component
public class NoticeStructuringHoldQuery {

	public static final String RUNNING = "STRUCTURING_RUNNING";
	public static final String RETRY_APPROVAL_REQUIRED = "RETRY_APPROVAL_REQUIRED";
	public static final String ATTEMPTS_EXHAUSTED = "ATTEMPTS_EXHAUSTED";
	public static final String ATTEMPT_FAILED_PREFIX = "ATTEMPT_FAILED:";
	public static final String WAITING = "WAITING_FOR_STRUCTURING";

	private static final String ATTEMPT = """
		a.opportunity_revision_id = r.id AND a.event_type = 'PROCESSING' AND a.run_type = 'NOTICE_STRUCTURING'
		AND a.document_id IS NULL""";

	private final NamedParameterJdbcTemplate jdbc;

	public NoticeStructuringHoldQuery(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/** 사유 → 건수(건수 많은 순, 같으면 사유 이름 순). */
	@Transactional(readOnly = true)
	public Map<String, Integer> counts() {
		String order = IntStream.range(0, InputSelectionAutoRule.REASON_ORDER.size())
			.mapToObj(i -> "WHEN '" + InputSelectionAutoRule.REASON_ORDER.get(i) + "' THEN " + i)
			.collect(Collectors.joining(" "));
		String sql = """
			WITH target AS (
			  SELECT r.id,
			         EXISTS (SELECT 1 FROM processing_run a WHERE %1$s AND a.run_status IN ('QUEUED', 'PROCESSING')) AS running,
			         (SELECT count(*) FROM %2$s WHERE d.opportunity_revision_id = r.id AND d.document_status = 'ACTIVE') AS docs,
			         (SELECT x.reason FROM (SELECT %3$s AS reason FROM %2$s
			                                WHERE d.opportunity_revision_id = r.id AND d.document_status = 'ACTIVE') x
			          WHERE x.reason IS NOT NULL ORDER BY CASE x.reason %4$s END LIMIT 1) AS s1_reason,
			         EXISTS (SELECT 1 FROM notice_structuring_call c
			                 WHERE c.opportunity_revision_id = r.id AND c.call_kind = 'MODEL'
			                   AND fn_be2_structuring_call_paid(c.call_status, c.error_code)) AS paid,
			         EXISTS (SELECT 1 FROM notice_structuring_retry_approval ap
			                 WHERE ap.opportunity_revision_id = r.id AND ap.consumed_by_run IS NULL
                         AND (ap.recovery_expires_at IS NULL OR ap.recovery_expires_at > clock_timestamp())) AS approved,
                     EXISTS (SELECT 1 FROM notice_structuring_retry_approval ap
                       WHERE ap.opportunity_revision_id=r.id AND ap.consumed_by_run IS NULL
                         AND ap.recovery_attempt_ceiling=4 AND ap.recovery_expires_at > clock_timestamp()) AS recovery_approved,
			         (SELECT count(*) FROM processing_run a WHERE %1$s
			            AND fn_be2_structuring_attempt_counted(a.id, a.run_status, a.error_code)) AS attempts,
			         (SELECT a.run_status || '|' || coalesce(a.error_code, '') FROM processing_run a WHERE %1$s
			          ORDER BY a.attempt_no DESC LIMIT 1) AS last_attempt
			  FROM opportunity_revision r
			  JOIN opportunity o ON o.id = r.opportunity_id
			  WHERE r.revision_status = 'FINALIZED' AND o.unit_type = 'ANNOUNCEMENT' AND o.record_status <> 'CANCELLED'
			    AND r.revision_no = (SELECT max(x.revision_no) FROM opportunity_revision x
			                         WHERE x.opportunity_id = r.opportunity_id AND x.revision_status = 'FINALIZED')
			    AND NOT EXISTS (SELECT 1 FROM notice_adoption_pointer p0 WHERE p0.opportunity_revision_id = r.id)
			)
			SELECT CASE
			         WHEN running THEN :running
			         WHEN docs = 0 THEN :noDocuments
			         WHEN s1_reason IS NOT NULL THEN s1_reason
			         WHEN paid AND NOT approved THEN :approval || coalesce(':' || nullif(split_part(last_attempt, '|', 2), ''), '')
			         WHEN attempts >= :maxAttempts AND NOT recovery_approved THEN :exhausted
			         WHEN split_part(last_attempt, '|', 1) IN ('FAILED', 'CANCELLED')
			           THEN :failed || coalesce(nullif(split_part(last_attempt, '|', 2), ''), split_part(last_attempt, '|', 1))
			         ELSE :waiting
			       END AS reason, count(*) AS n
			FROM target
			GROUP BY 1
			ORDER BY n DESC, reason
			""".formatted(ATTEMPT, InputSelectionAutoRule.DOCUMENTS_FROM_SQL, InputSelectionAutoRule.DOCUMENT_REASON_SQL, order);
		Map<String, Integer> result = new LinkedHashMap<>();
		jdbc.query(sql, new MapSqlParameterSource("running", RUNNING)
				.addValue("noDocuments", InputSelectionAutoRule.NO_DOCUMENTS).addValue("approval", RETRY_APPROVAL_REQUIRED)
				.addValue("maxAttempts", NoticeStructuringTargetQuery.MAX_ATTEMPTS).addValue("exhausted", ATTEMPTS_EXHAUSTED)
				.addValue("failed", ATTEMPT_FAILED_PREFIX).addValue("waiting", WAITING),
			rs -> {
				result.put(rs.getString("reason"), rs.getInt("n"));
			});
		int stale = adoptedInputStale(Integer.MAX_VALUE).size();
		if (stale > 0) {
			result.put(ADOPTED_INPUT_STALE, stale);
		}
		return result;
	}

	/** 채택은 됐지만 채택한 S1이 지금 문서와 달라진 버전(위 건수와 따로 센다). */
	public static final String ADOPTED_INPUT_STALE = "ADOPTED_INPUT_STALE";

	/**
	 * 채택 뒤 문서가 바뀐 공고 현재 확정 버전(리뷰 후속): S1 자동 규칙({@link InputSelectionAutoRule#POLICY_VERSION})으로 채택했는데
	 * 지금 문서로 다시 고르면 S1이 달라지는 것 — 살아 있는 문서가 늘거나 줄었거나, 다시 파싱돼 파싱 결과·지문이 바뀌었거나, 문서가 보류
	 * 상태(실패·대기·부분 등)가 됐거나, 문서가 0건이 됐다. 채택된 버전은 실행기 대상 고르기에서 빠지므로 여기서 따로 찾는다.
	 * 다시 구조화할지(유료 호출)는 팀 결정 전이라 자동으로 처리하지 않고 보이기만 한다. 확정 시각 순.
	 */
	@Transactional(readOnly = true)
	public List<UUID> adoptedInputStale(int limit) {
		String sql = """
			SELECT r.id FROM opportunity_revision r
			JOIN opportunity o ON o.id = r.opportunity_id
			JOIN notice_adoption_pointer ptr ON ptr.opportunity_revision_id = r.id
			JOIN notice_adoption_bundle b ON b.id = ptr.adoption_bundle_id
			JOIN notice_review_snapshot s2 ON s2.id = b.review_snapshot_id
			JOIN notice_input_selection s1 ON s1.id = s2.input_selection_id
			WHERE r.revision_status = 'FINALIZED' AND o.unit_type = 'ANNOUNCEMENT' AND o.record_status <> 'CANCELLED'
			  AND r.revision_no = (SELECT max(x.revision_no) FROM opportunity_revision x
			                       WHERE x.opportunity_id = r.opportunity_id AND x.revision_status = 'FINALIZED')
			  AND s1.selection_policy_version = :policy
			  AND (EXISTS (SELECT 1 FROM %1$s WHERE d.opportunity_revision_id = r.id AND d.document_status = 'ACTIVE'
			                 AND (%2$s) IS NOT NULL)
			       OR coalesce((SELECT array_agg('PARSE:' || p.parse_result_id || '|' || p.input_file_sha256
			                                     ORDER BY p.parse_result_id)
			                    FROM %1$s WHERE d.opportunity_revision_id = r.id AND d.document_status = 'ACTIVE'), '{}')
			          IS DISTINCT FROM
			          coalesce((SELECT array_agg(i.input_key || '|' || i.content_fingerprint ORDER BY substr(i.input_key, 7))
			                    FROM notice_input_selection_item i
			                    WHERE i.input_selection_id = s1.id AND i.input_kind = 'DOCUMENT'), '{}'))
			ORDER BY r.finalized_at, r.id
			LIMIT :limit
			""".formatted(InputSelectionAutoRule.DOCUMENTS_FROM_SQL, InputSelectionAutoRule.DOCUMENT_REASON_SQL);
		return jdbc.queryForList(sql, new MapSqlParameterSource("policy", InputSelectionAutoRule.POLICY_VERSION)
			.addValue("limit", limit), UUID.class);
	}
}

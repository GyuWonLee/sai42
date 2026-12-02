package a509.sai42.notice.structuring;

import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 구조화 실행기 앞 구간: 이번에 구조화할 공고 버전(003)을 고른다. 읽기만 한다.
 *
 * <ul>
 *   <li>공고(ANNOUNCEMENT)의 <b>현재 확정 버전</b>만(가장 높은 FINALIZED revision_no). 취소된 공고는 뺀다. 신청 단위는 부모 채택을 따르므로 대상이 아니다.</li>
 *   <li>채택(S0 포인터)이 아직 없다.</li>
 *   <li>실행 중(QUEUED·PROCESSING) 구조화 시도가 없고, 시도가 3회 미만이다(DB 상한과 같음).</li>
 *   <li>유료 모델 호출이 나갔거나 나갔는지 모르는 시도가 없다(SENDING·UNKNOWN·RESPONDED·FAILED, 단 FAILED 중 CONNECTION_FAILED·HTTP_429는
 *       보내지 않은 게 확실해 제외). 있으면 쓰지 않은 운영자 승인
 *       (fn_be2_approve_structuring_retry)이 있을 때만 고른다(DB 트리거도 같은 조건).</li>
 *   <li>S1 자동 규칙({@link InputSelectionAutoRule})으로 보류가 아니다: 살아 있는 문서가 1건 이상이고, 모든 문서가 내려받기·파싱을
 *       끝내 완전한(COMPLETE·PARSED) 현재 파싱 결과가 있다. 실패·미지원·부분 처리 문서가 하나라도 있으면 고르지 않는다.</li>
 *   <li><b>전체 모드(지정 목록·복구 없이 실행, {@code only}가 null)에서만</b>(AI 11-14 요청, 비용 위험):
 *       <ul>
 *         <li>그 버전의 서비스 범위 분류(124)가 {@code IN_SERVICE_SCOPE}. {@code REVIEW_REQUIRED}·{@code OUT_OF_SERVICE_SCOPE}·분류 전은 뺀다.
 *             분류는 확정과 같은 트랜잭션에서 기록된다({@code NoticeRevisionFinalizer})</li>
 * <li>대표 제출 마감(공고 목록·카드와 같은 {@code notice-deadline/v1} 필수 마감 = 원천 입찰 마감)이 지금부터 {@link #DEADLINE_MARGIN_HOURS}시간 뒤보다 늦다(구조화·분석이 끝나기 전에 마감되지 않게, AI 리뷰).
 *             마감 후보가 없거나 하나라도 시각을 못 읽었으면(대표 마감 없음) 뺀다</li>
 *       </ul>
 *       지정 목록·복구 경로는 운영자가 고른 버전이라 이 조건을 적용하지 않는다(그대로).</li>
 * </ul>
 * 전체 모드는 마감이 가까운 버전부터, 지정 목록·복구는 오래 기다린 버전부터(확정 시각 순) 고른다.
 */
@Component
public class NoticeStructuringTargetQuery {

	/**
	 * 자동 시작에 쓰는 시도 상한(마이그레이션 V202611110910_02 트리거와 같은 값). 공고 내용과 무관한 일시 장애로 끝난 시도(유료 MODEL 호출
	 * 없이 AI_POSTPROCESS_UNAVAILABLE·ATTEMPT_ORPHANED·UNEXPECTED_ERROR)는 세지 않는다(DB {@code fn_be2_structuring_attempt_counted},
	 * BE3 11-11). "유료 호출 나감"은 DB {@code fn_be2_structuring_call_paid}(FAILED 중 CONNECTION_FAILED·HTTP_429 제외)와 같다.
	 */
	public static final int MAX_ATTEMPTS = 3;

	/** 전체 모드 마감 여유: 대표 마감이 지금부터 이 시간 뒤보다 늦은 공고만 새로 구조화한다. */
	public static final int DEADLINE_MARGIN_HOURS = 12;

	private final NamedParameterJdbcTemplate jdbc;

	public NoticeStructuringTargetQuery(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * @param revisionId    구조화할 공고 버전
	 * @param opportunityId 그 공고
	 * @param attempts      지금까지의 구조화 시도 수
	 */
	public record Target(UUID revisionId, UUID opportunityId, int attempts) {
	}

	@Transactional(readOnly = true)
	public List<Target> next(int limit) {
		return next(limit, (java.util.Collection<UUID>) null);
	}

	/**
	 * @param only 이 공고 버전만 고른다(지정 공고 복구 {@link StructuringRecovery}, 그 밖의 공고는 새 시도를 시작하지 않음). null이면 전체
	 */
	@Transactional(readOnly = true)
	public List<Target> next(int limit, UUID only) {
		return next(limit, only == null ? null : List.of(only));
	}

	/**
	 * @param only 이 공고 버전들만 고른다(일반 경로 지정 실행 {@code sai42.notice.structuring.executor.target-revision-ids},
	 *             첫 채택 확인용 1~2건 — BE3·AI 11-12 안 A). null이면 전체 모드(서비스 범위 안·마감 전만, 마감 가까운 순),
	 *             빈 목록이면 아무것도 고르지 않는다.
	 *             <b>다시 구조화</b>(11-16): 지정 목록에 있고, 지금 채택 뒤에 운영자 재시도 승인({@code fn_be2_approve_structuring_retry})이
	 *             새로 생긴 공고는 채택돼 있어도 고른다. 승인은 시도를 시작할 때 소모되므로 승인 한 번에 한 번만 돈다. 새 결과가 통과하면
	 *             채택 포인터가 한 단계 오르고(BE3 재분석 이벤트), 보류되면 기존 채택은 그대로다. 전체 모드에서는 채택된 공고를 고르지 않는다
	 */
	@Transactional(readOnly = true)
	public List<Target> next(int limit, java.util.Collection<UUID> only) {
		String[] ids = only == null ? null : only.stream().map(UUID::toString).toArray(String[]::new);
		return jdbc.query("""
			SELECT r.id, r.opportunity_id,
			       (SELECT count(*) FROM processing_run a
			        WHERE a.opportunity_revision_id = r.id AND a.event_type = 'PROCESSING'
			          AND a.run_type = 'NOTICE_STRUCTURING' AND a.document_id IS NULL
			          AND fn_be2_structuring_attempt_counted(a.id, a.run_status, a.error_code)) AS attempts
			FROM opportunity_revision r
			JOIN opportunity o ON o.id = r.opportunity_id
			-- 대표 제출 마감(공고 목록·카드와 같은 규칙): 필수 마감 후보가 있고 모두 시각을 읽었을 때만 가장 이른 시각
			LEFT JOIN LATERAL (
			    SELECT CASE WHEN count(dl.id) > 0 AND bool_and(dl.interpretation_status = 'SUCCEEDED' AND dl.ends_at IS NOT NULL)
			                THEN min(dl.ends_at) END AS closes_at
			    FROM opportunity_deadlines dl
			    WHERE dl.opportunity_revision_id = r.id AND dl.is_required IS TRUE
			      AND dl.requirement_policy_version = 'notice-deadline/v1') deadline ON true
			WHERE r.revision_status = 'FINALIZED' AND o.unit_type = 'ANNOUNCEMENT' AND o.record_status <> 'CANCELLED'
			  AND (CAST(:only AS text[]) IS NULL OR r.id = ANY (CAST(CAST(:only AS text[]) AS uuid[])))
			  -- 전체 모드만: 서비스 범위 안 + 대표 마감 전(지정 목록·복구는 그대로)
			  AND (CAST(:only AS text[]) IS NOT NULL OR (
			       EXISTS (SELECT 1 FROM opportunity_classifications sc
			               WHERE sc.opportunity_revision_id = r.id AND sc.scope_status = 'IN_SERVICE_SCOPE')
			       AND deadline.closes_at > clock_timestamp() + make_interval(hours => :marginHours)))
			  AND r.revision_no = (SELECT max(x.revision_no) FROM opportunity_revision x
			                       WHERE x.opportunity_id = r.opportunity_id AND x.revision_status = 'FINALIZED')
			  -- 채택된 공고는 빼되, 지정 목록에서 채택 뒤 새 운영자 재시도 승인이 있으면 다시 구조화한다(11-16)
			  AND (NOT EXISTS (SELECT 1 FROM notice_adoption_pointer p WHERE p.opportunity_revision_id = r.id)
			       OR (CAST(:only AS text[]) IS NOT NULL AND EXISTS (
			           SELECT 1 FROM notice_adoption_pointer p
			           JOIN notice_structuring_retry_approval ap ON ap.opportunity_revision_id = p.opportunity_revision_id
			           WHERE p.opportunity_revision_id = r.id AND ap.consumed_by_run IS NULL
			             AND ap.recovery_attempt_ceiling IS NULL AND ap.approved_at > p.updated_at)))
			  AND NOT EXISTS (SELECT 1 FROM processing_run a
			                  WHERE a.opportunity_revision_id = r.id AND a.event_type = 'PROCESSING'
			                    AND a.run_type = 'NOTICE_STRUCTURING' AND a.document_id IS NULL
			                    AND a.run_status IN ('QUEUED', 'PROCESSING'))
			  AND ((SELECT count(*) FROM processing_run a
			       WHERE a.opportunity_revision_id = r.id AND a.event_type = 'PROCESSING'
			         AND a.run_type = 'NOTICE_STRUCTURING' AND a.document_id IS NULL
			         AND fn_be2_structuring_attempt_counted(a.id, a.run_status, a.error_code)) < :maxAttempts
                   OR (CAST(:only AS text[]) IS NOT NULL AND EXISTS (
                       SELECT 1 FROM notice_structuring_retry_approval ap
                       WHERE ap.opportunity_revision_id=r.id AND ap.consumed_by_run IS NULL
                         AND ap.recovery_attempt_ceiling=4 AND ap.recovery_expires_at > clock_timestamp())))
			  AND (NOT EXISTS (SELECT 1 FROM notice_structuring_call c
			                   WHERE c.opportunity_revision_id = r.id AND c.call_kind = 'MODEL'
			                     AND fn_be2_structuring_call_paid(c.call_status, c.error_code))
			       OR EXISTS (SELECT 1 FROM notice_structuring_retry_approval ap
			                  WHERE ap.opportunity_revision_id = r.id AND ap.consumed_by_run IS NULL
                         AND (ap.recovery_expires_at IS NULL OR ap.recovery_expires_at > clock_timestamp())))
			  AND EXISTS (SELECT 1 FROM document d WHERE d.opportunity_revision_id = r.id AND d.document_status = 'ACTIVE')
			  AND NOT EXISTS (SELECT 1 FROM %s
			                  WHERE d.opportunity_revision_id = r.id AND d.document_status = 'ACTIVE' AND (%s) IS NOT NULL)
			ORDER BY CASE WHEN CAST(:only AS text[]) IS NULL THEN deadline.closes_at END NULLS LAST, r.finalized_at, r.id
			LIMIT :limit
			""".formatted(InputSelectionAutoRule.DOCUMENTS_FROM_SQL, InputSelectionAutoRule.DOCUMENT_REASON_SQL),
			new MapSqlParameterSource("maxAttempts", MAX_ATTEMPTS).addValue("limit", limit).addValue("only", ids)
				.addValue("marginHours", DEADLINE_MARGIN_HOURS),
			(rs, n) -> new Target(rs.getObject("id", UUID.class), rs.getObject("opportunity_id", UUID.class),
				rs.getInt("attempts")));
	}
}

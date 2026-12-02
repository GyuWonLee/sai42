package a509.sai42.notice.structuring;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.notice.review.NoticeAutoApprovalService;
import tools.jackson.databind.JsonNode;

/**
 * 구조화 실행기 뒤 구간: 봉인된 R과 FINAL 응답으로 S2 → S3 → S4 → 묶음 → 채택까지 잇고, 채택 뒤 품질 처리를 부른다.
 *
 * <ol>
 *   <li><b>한 트랜잭션</b>: S2 자동 집계({@link ReviewAggregationAutoRule}) → 필수 영역 확인({@link #REQUIRED_AREAS}) → S3·S4
 *       ({@link CoreTaskAutoSelection}) → 묶음 → 채택(actor SYSTEM {@value #RULE_VERSION}) → 시도 SUCCEEDED.
 *       중간에 보류되면 그 사유를 시도 error_code로 남기고 FAILED로 끝낸다(보류 사유별 건수에 {@code ATTEMPT_FAILED:<사유>}로 나온다).
 *       S2처럼 이미 만든 스냅숏은 불변이라 남겨도 된다(같은 내용이면 다음에 재사용).</li>
 *   <li><b>채택 뒤 별도 트랜잭션</b>: {@link NoticeAutoApprovalService#afterAdoption}(단계 완료 기록·자동 승인). 잠금 순서 때문에 채택
 *       트랜잭션 밖에서 부른다. 실패해도 채택은 되돌리지 않고 결과에 남긴다. 다시 시도할 버전은
 *       {@link #retryAfterAdoption}이 품질 처리만 다시 실행한다(실패했거나 스위치를 나중에 켠 경우, 구조화는 다시 하지 않음).</li>
 *   <li>채택 트랜잭션 처음에 시도 임대를 확인하고({@link #lockLease}, 앱 역할 권한만 씀), S1이 지금 문서와 같은지 확인한다
 *       (다르면 {@value InputSelectionAutoRule#INPUT_SELECTION_STALE}로 보류).</li>
 * </ol>
 *
 * <p><b>필수 영역</b>: BE3 고정 입력이 준비되려면 자격·평가·과업 영역이 모두 준비돼야 한다. 하나라도 채택되지 않으면(정상 0건 포함,
 * A 결정 전) 묶음을 만들어도 BE3가 유료 호출 전에 보류하므로 채택하지 않고 {@code AREA_NOT_ADOPTED:<영역>}으로 보류한다.
 * 정상 0건 결정이 나면 이 목록과 S2 규칙을 함께 바꾼다.</p>
 */
@Service
public class NoticeStructuringAdoptionStep {

	private static final Logger log = LoggerFactory.getLogger(NoticeStructuringAdoptionStep.class);

	public static final String RULE_VERSION = "notice-structuring-auto/v1";
	public static final String ADOPTION_REASON = "STRUCTURING_AUTO_ADOPTED";
	/** 채택에 필요한 영역(BE3 고정 입력의 세 영역). */
	public static final List<String> REQUIRED_AREAS = List.of("ELIGIBILITY", "EVALUATION", "TASK");
	public static final String TASK_READINESS_SELECTED = "CORE_TASKS_SELECTED";
	public static final String AREA_NOT_ADOPTED = "AREA_NOT_ADOPTED:";
	/** S3가 TASK 항목 0개(NO_TASK_ITEMS)일 때의 보류 코드(BE3 과업 사유와 같은 이름). */
	public static final String CORE_TASKS_NOT_SELECTED = "CORE_TASKS_NOT_SELECTED";

	public enum Status {
		/** 채택했다 */
		ADOPTED,
		/** 보류: 채택하지 않고 시도를 FAILED로 끝냈다 */
		HELD
	}

	/**
	 * @param holdReason      HELD일 때 시도 error_code로 남긴 사유
	 * @param reviewSnapshotId S2(만들었으면)
	 * @param bundleId        ADOPTED일 때 묶음
	 * @param pointerSeq      ADOPTED일 때 포인터 세대
	 * @param afterAdoption   ADOPTED일 때 채택 뒤 품질 처리 결과(실패하면 null, {@code afterAdoptionError}에 사유)
	 */
	public record Result(Status status, String holdReason, UUID reviewSnapshotId, UUID bundleId, Long pointerSeq,
						 NoticeAutoApprovalService.Result afterAdoption, String afterAdoptionError) {

		static Result held(String reason, UUID review) {
			return new Result(Status.HELD, reason, review, null, null, null, null);
		}
	}

	private final InputSelectionAutoRule inputRule;
	private final ReviewAggregationAutoRule s2Rule;
	private final CoreTaskAutoSelection s3Rule;
	private final NoticeAdoptionService adoption;
	private final NoticeResultSetStore attempts;
	private final NoticeAutoApprovalService afterAdoption;
	private final NamedParameterJdbcTemplate jdbc;
	private final TransactionTemplate tx;
	private final Clock clock;
	// 채택 뒤 품질 처리 재실행에서 지난번에 본 마지막 버전(없으면 처음부터)
	private volatile UUID afterAdoptionCursor;

	public NoticeStructuringAdoptionStep(InputSelectionAutoRule inputRule, ReviewAggregationAutoRule s2Rule,
		CoreTaskAutoSelection s3Rule, NoticeAdoptionService adoption, NoticeResultSetStore attempts,
		NoticeAutoApprovalService afterAdoption, NamedParameterJdbcTemplate jdbc,
		PlatformTransactionManager transactionManager, Clock clock) {
		this.inputRule = inputRule;
		this.jdbc = jdbc;
		this.s2Rule = s2Rule;
		this.s3Rule = s3Rule;
		this.adoption = adoption;
		this.attempts = attempts;
		this.afterAdoption = afterAdoption;
		this.tx = new TransactionTemplate(transactionManager);
		this.clock = clock;
	}

	/**
	 * @param revisionId       공고 확정 버전
	 * @param runId            이 시도(PROCESSING)
	 * @param lease            이 시도의 임대 토큰(임대를 잃은 작업자는 채택·시도 종료를 하지 못한다)
	 * @param inputSelectionId 이 시도의 S1
	 * @param resultSetId      이 시도의 봉인된 R
	 * @param finalResponse    검증을 통과한 FINAL 응답(영역 차단 사유를 뽑는다)
	 */
	public Result finish(UUID revisionId, UUID runId, UUID lease, UUID inputSelectionId, UUID resultSetId,
		JsonNode finalResponse) {
		Objects.requireNonNull(finalResponse, "finalResponse");
		NoticeStructuringCallStore.requireNoActiveTransaction();
		Map<String, List<String>> blocks = ReviewAggregationAutoRule.areaBlocks(finalResponse);
		Result adopted = tx.execute(s -> {
			UUID locked = lockLease(runId, lease);
			if (!revisionId.equals(locked)) {
				throw new IllegalArgumentException("시도와 공고 버전이 다릅니다: " + runId);
			}
			// R이 이 시도에서 나온 것인지(AI 재현: 이전 시도의 R을 새 시도 임대로 넘기면 채택되고 새 시도가 SUCCEEDED로 끝났다).
			// 어긋나면 아무것도 쓰지 않는다(시도는 PROCESSING 그대로)
			Integer own = jdbc.queryForObject("""
				SELECT count(*) FROM notice_result_set
				WHERE id = :set AND processing_run_id = :run AND opportunity_revision_id = :rev
				""", new MapSqlParameterSource("set", resultSetId).addValue("run", runId).addValue("rev", revisionId),
				Integer.class);
			if (own == null || own != 1) {
				throw new IllegalArgumentException("이 시도의 구조화 결과가 아닙니다: set=" + resultSetId + " run=" + runId);
			}
			return adopt(revisionId, runId, inputSelectionId, resultSetId, blocks);
		});
		if (adopted == null || adopted.status() != Status.ADOPTED) {
			return adopted;
		}
		try {
			return new Result(Status.ADOPTED, null, adopted.reviewSnapshotId(), adopted.bundleId(), adopted.pointerSeq(),
				afterAdoption.afterAdoption(revisionId), null);
		} catch (RuntimeException e) {
			log.warn("채택 뒤 품질 처리 실패 revision={} bundle={}", revisionId, adopted.bundleId(), e);
			return new Result(Status.ADOPTED, null, adopted.reviewSnapshotId(), adopted.bundleId(), adopted.pointerSeq(), null,
				e.getClass().getSimpleName());
		}
	}

	/**
	 * 시도 임대 확인과 시도 행 잠금. PROCESSING이고 임대 토큰이 같고 만료 전일 때만 그 시도의 공고 버전을 돌려준다.
	 * {@code fn_be2_lock_structuring_run}(PUBLIC 회수, 앱 역할 미부여)을 부르지 않고 앱 역할이 원래 가진 processing_run 권한만 쓴다
	 * (BE3 리뷰 P1: 운영 앱 역할에서 42501).
	 *
	 * @throws LeaseLost 임대를 잃었거나 PROCESSING이 아님(아무것도 쓰지 않는다)
	 */
	UUID lockLease(UUID runId, UUID lease) {
		return jdbc.query("""
			SELECT opportunity_revision_id FROM processing_run
			WHERE id = :run AND event_type = 'PROCESSING' AND run_type = 'NOTICE_STRUCTURING' AND document_id IS NULL
			  AND run_status = 'PROCESSING' AND lease_token = :lease AND lease_expires_at > clock_timestamp()
			FOR UPDATE
			""", new MapSqlParameterSource("run", runId).addValue("lease", lease), (rs, n) -> rs.getObject(1, UUID.class))
			.stream().findFirst().orElseThrow(() -> new LeaseLost(runId));
	}

	/** 임대를 잃었거나 시도가 PROCESSING이 아니다. */
	public static class LeaseLost extends IllegalStateException {
		public LeaseLost(UUID runId) {
			super("구조화 시도 임대가 없거나 만료됐습니다: " + runId);
		}
	}

	/**
	 * 채택 뒤 품질 처리만 다시 실행(구조화·유료 호출은 다시 하지 않음, BE3 리뷰 P2). 채택이 커밋된 뒤 품질 처리가 실패했거나
	 * 자동 승인 스위치를 나중에 켠 버전({@link NoticeAutoApprovalService#pendingAfterAdoption})마다 따로 트랜잭션으로 부른다.
	 * 한 버전이 실패해도 나머지는 계속한다. 실행기 주기 작업이 부른다.
	 *
	 * <p>조건을 못 채워 상태가 바뀌지 않는 버전(예: 자동 승인 대상 아님)은 다음에도 다시 대상이 된다. 그런 버전이 한 묶음 이상 쌓여도
	 * 뒤쪽 버전이 굶지 않게, 지난번에 본 마지막 버전 다음부터 이어 보고 끝에 닿으면 처음으로 돌아간다(커서는 메모리에만 두며,
	 * 재시작하면 처음부터 다시 본다).
	 *
	 * @return 버전 → 결과(실패한 버전은 빠진다)
	 */
	public Map<UUID, NoticeAutoApprovalService.Result> retryAfterAdoption(int limit) {
		NoticeStructuringCallStore.requireNoActiveTransaction();
		Map<UUID, NoticeAutoApprovalService.Result> results = new java.util.LinkedHashMap<>();
		List<UUID> pending = afterAdoption.pendingAfterAdoption(limit, afterAdoptionCursor);
		if (pending.isEmpty() && afterAdoptionCursor != null) {
			// 끝에 닿았다: 처음부터 다시
			afterAdoptionCursor = null;
			pending = afterAdoption.pendingAfterAdoption(limit, null);
		}
		afterAdoptionCursor = pending.size() < limit ? null : pending.getLast();
		for (UUID revision : pending) {
			try {
				results.put(revision, afterAdoption.afterAdoption(revision));
			} catch (RuntimeException e) {
				log.warn("채택 뒤 품질 처리 재시도 실패 revision={}", revision, e);
			}
		}
		return results;
	}

	private Result adopt(UUID revisionId, UUID runId, UUID inputSelectionId, UUID resultSetId,
		Map<String, List<String>> blocks) {
		Instant now = clock.instant();
		// 시도 중 문서가 늘었거나 다시 파싱됐으면 이 S1로 채택하지 않는다("S1 = 살아 있는 문서 전체"를 채택 시점에도 지킨다)
		if (!inputRule.matchesCurrent(revisionId, inputSelectionId)) {
			return hold(runId, InputSelectionAutoRule.INPUT_SELECTION_STALE, null, now);
		}
		ReviewAggregationAutoRule.Result s2 = s2Rule.aggregate(revisionId, inputSelectionId, resultSetId, blocks);
		if (!s2.adopted()) {
			return hold(runId, s2.holdReason(), null, now);
		}
		for (String area : REQUIRED_AREAS) {
			if (!s2.adoptedAreas().contains(area)) {
				return hold(runId, AREA_NOT_ADOPTED + area, s2.reviewSnapshotId(), now);
			}
		}
		CoreTaskAutoSelection.Result s3 = s3Rule.select(revisionId, s2.reviewSnapshotId(), resultSetId);
		if (!s3.selected()) {
			String reason = s3.status() == CoreTaskAutoSelection.Status.NO_TASK_ITEMS ? CORE_TASKS_NOT_SELECTED
				: s3.status().name();
			return hold(runId, reason, s2.reviewSnapshotId(), now);
		}
		UUID bundle = adoption.bundle(revisionId, s2.reviewSnapshotId(), s3.taskSelectionId(), s3.weightPackageId(),
			TASK_READINESS_SELECTED);
		NoticeAdoptionService.Adoption a = adoption.adopt(revisionId, bundle, "SYSTEM", RULE_VERSION, ADOPTION_REASON, now);
		if (!attempts.finishAttempt(runId, "SUCCEEDED", now, null, null)) {
			throw new IllegalStateException("구조화 시도를 끝낼 수 없습니다(PROCESSING이 아님): " + runId);
		}
		return new Result(Status.ADOPTED, null, s2.reviewSnapshotId(), bundle, a.pointerSeq(), null, null);
	}

	private Result hold(UUID runId, String reason, UUID review, Instant now) {
		if (!attempts.finishAttempt(runId, "FAILED", now, reason, null)) {
			throw new IllegalStateException("구조화 시도를 끝낼 수 없습니다(PROCESSING이 아님): " + runId);
		}
		return Result.held(reason, review);
	}
}

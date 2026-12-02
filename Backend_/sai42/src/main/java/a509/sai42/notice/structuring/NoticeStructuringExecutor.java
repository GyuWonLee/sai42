package a509.sai42.notice.structuring;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import a509.sai42.notice.structuring.NoticeResultSetStore.InputRef;
import a509.sai42.notice.structuring.NoticeStructuringModelStage.Attempt;
import a509.sai42.notice.structuring.NoticeStructuringModelStage.Outcome;

/**
 * 구조화 실행기 한 바퀴({@link #runOnce}). 주기 실행은 {@link NoticeStructuringExecutorScheduler}(스위치 기본 꺼짐).
 *
 * <ol>
 *   <li><b>임대 만료 회수</b>: 임대가 끝난 PROCESSING 시도를 {@link NoticeStructuringCallStore#reclaim}으로 닫는다(SENDING → UNKNOWN,
 *       자동 재송신 없음). 임대를 얻기 전에 끊긴 시도(QUEUED·임대 없는 PROCESSING, {@link #ORPHAN_GRACE} 경과)는
 *       {@value #ATTEMPT_ORPHANED}로 닫는다 — 유료 호출이 나간 적이 없어 다음 바퀴가 새 시도를 시작한다.</li>
 *   <li><b>채택 뒤 품질 처리 재실행</b>: {@link NoticeStructuringAdoptionStep#retryAfterAdoption}(구조화 없이).</li>
 *   <li><b>새 시도</b>: 가운데 구간({@link NoticeStructuringModelStage})을 돌릴 수 있을 때만. 대상 고르기 → S1 자동 규칙 → 시도 시작
 *       (manifest = S1) → PROCESSING → 임대 → 가운데 구간 → FINAL이면 뒤 구간({@link NoticeStructuringAdoptionStep#finish}),
 *       실패면 그 사유로 시도 FAILED. 가운데 구간이 없으면 시도를 시작하지 않는다(시도 3회 상한).</li>
 * </ol>
 * 시도 하나의 예외는 기록만 하고 다음 대상으로 넘어간다. 임대를 잃은 시도는 다음 바퀴의 회수가 닫는다.
 */
@Component
public class NoticeStructuringExecutor {

	private static final Logger log = LoggerFactory.getLogger(NoticeStructuringExecutor.class);

	public static final String POLICY_VERSION = "structuring/v2";
	static final Duration LEASE = Duration.ofMinutes(15);
	/** 임대 없이 남은 시도를 닫기 전에 기다리는 시간(시도 시작과 임대 획득 사이의 정상 간격보다 충분히 길게). */
	static final Duration ORPHAN_GRACE = Duration.ofMinutes(5);
	/**
	 * AI 후처리가 다시 불러도 답하지 않은 뒤({@link PostprocessModelStage#AI_UNAVAILABLE}) 새 시도를 시작하지 않는 시간. 같은 장애로
	 * 여러 버전의 시도 횟수(버전당 3회)를 한꺼번에 소진하지 않기 위해서다. 회수·채택 뒤 품질 처리는 계속한다. 메모리에만 두며
	 * 재시작하면 풀린다.
	 */
	static final Duration AI_UNAVAILABLE_PAUSE = Duration.ofMinutes(10);
	/** 임대를 얻기 전에 끊긴 시도의 실패 사유. */
	public static final String ATTEMPT_ORPHANED = "ATTEMPT_ORPHANED";
	/** 시도 중 예상 못한 예외로 닫은 시도의 실패 사유(예외 내용은 error_message). */
	public static final String UNEXPECTED_ERROR = "UNEXPECTED_ERROR";

	/**
	 * @param reclaimed      닫은 임대 만료 시도 수
	 * @param orphaned       닫은 임대 없는 시도 수(시도 시작과 임대 사이에 끊긴 것, {@value #ATTEMPT_ORPHANED})
	 * @param afterAdoption  채택 뒤 품질 처리를 다시 실행한 버전 수
	 * @param started        이번에 시작한 시도 수
	 * @param results        시작한 시도별 결과(버전 → ADOPTED·HELD:사유·FAILED:사유·ERROR:예외)
	 * @param modelAvailable 가운데 구간을 돌릴 수 있었는지(부품·권한·AI 스펙이 없거나 AI 후처리 장애로 쉬는 중이면 false)
	 */
	public record Summary(int reclaimed, int orphaned, int afterAdoption, int started, Map<UUID, String> results,
						  boolean modelAvailable) {
	}

	private final NoticeStructuringTargetQuery targets;
	private final InputSelectionAutoRule inputRule;
	private final NoticeResultSetStore attempts;
	private final NoticeStructuringCallStore calls;
	private final NoticeStructuringAdoptionStep adoption;
	private final NoticeStructuringModelStage model;
	private final NamedParameterJdbcTemplate jdbc;
	private final Clock clock;
	private volatile Instant pausedUntil;
	// 지정 공고 복구 중이면 새 시도는 그 버전만(다른 공고의 유료 호출을 막는다, AI 11-12)
	StructuringRecovery recovery = StructuringRecovery.NONE;
	// 일반 경로 지정 실행(안 A, 11-12): 값이 있으면 새 시도는 이 공고 버전들만(v5.1 일반 시도, stage1부터 새로). 비면 전체
	List<UUID> targetRevisionIds = List.of();

	@org.springframework.beans.factory.annotation.Autowired
	void targetRevisionIds(
		@org.springframework.beans.factory.annotation.Value("${sai42.notice.structuring.executor.target-revision-ids:}") List<String> ids) {
		this.targetRevisionIds = ids == null ? List.of()
			: ids.stream().map(String::strip).filter(s -> !s.isEmpty()).map(UUID::fromString).distinct().toList();
		if (!this.targetRevisionIds.isEmpty()) {
			log.info("구조화 새 시도를 지정 공고 버전 {}건으로 제한합니다 {}", this.targetRevisionIds.size(), this.targetRevisionIds);
		}
	}

	private static final java.time.ZoneId SEOUL = java.time.ZoneId.of("Asia/Seoul");
	/**
	 * 전체 모드(지정 목록·복구 없음)에서 하루(한국 시각)에 시작하는 새 시도 상한(AI 11-14 요청, 비용 위험). 0 이하면 상한 없음.
	 * 지정 목록·복구 경로에는 적용하지 않는다. 직접 만든 실행기(시험)는 상한 없음.
	 */
	int dailyLimit = 0;

	@org.springframework.beans.factory.annotation.Autowired
	void dailyLimit(@org.springframework.beans.factory.annotation.Value("${sai42.notice.structuring.executor.daily-limit:20}") int limit) {
		this.dailyLimit = limit;
	}

	@org.springframework.beans.factory.annotation.Autowired
	public NoticeStructuringExecutor(NoticeStructuringTargetQuery targets, InputSelectionAutoRule inputRule,
		NoticeResultSetStore attempts, NoticeStructuringCallStore calls, NoticeStructuringAdoptionStep adoption,
		ObjectProvider<NoticeStructuringModelStage> model, NamedParameterJdbcTemplate jdbc, Clock clock,
		ObjectProvider<StructuringRecovery> recovery) {
		this(targets, inputRule, attempts, calls, adoption, model.getIfAvailable(NoticeStructuringModelStage.Unavailable::new),
			jdbc, clock);
		this.recovery = recovery.getIfAvailable(() -> StructuringRecovery.NONE);
	}

	/** 가운데 구간을 직접 넘기는 생성자(시험·조립용). */
	NoticeStructuringExecutor(NoticeStructuringTargetQuery targets, InputSelectionAutoRule inputRule,
		NoticeResultSetStore attempts, NoticeStructuringCallStore calls, NoticeStructuringAdoptionStep adoption,
		NoticeStructuringModelStage model, NamedParameterJdbcTemplate jdbc, Clock clock) {
		this.targets = targets;
		this.inputRule = inputRule;
		this.attempts = attempts;
		this.calls = calls;
		this.adoption = adoption;
		this.model = model;
		this.jdbc = jdbc;
		this.clock = clock;
	}

	public Summary runOnce(int batchSize) {
		NoticeStructuringCallStore.requireNoActiveTransaction();
		int reclaimed = 0;
		for (UUID run : expiredAttempts(batchSize)) {
			try {
				reclaimed += calls.reclaim(run) ? 1 : 0;
			} catch (RuntimeException e) {
				log.warn("구조화 시도 회수 실패 run={}", run, e);
			}
		}
		// 임대를 얻기 전에 끊긴 시도(QUEUED·임대 없는 PROCESSING): 회수 조회가 보지 못하고 대상 고르기는 제외하므로 여기서 닫는다
		Instant orphanNow = clock.instant();
		int orphaned = 0;
		for (UUID run : orphanedAttempts(batchSize)) {
			try {
				// 닫는 순간에도 임대가 없을 때만(그 사이 임대를 얻은 시도는 건드리지 않는다)
				orphaned += jdbc.update("""
					UPDATE processing_run SET run_status = 'FAILED', completed_at = :at, error_code = :code
					WHERE id = :id AND event_type = 'PROCESSING' AND run_type = 'NOTICE_STRUCTURING' AND document_id IS NULL
					  AND (run_status = 'QUEUED' OR (run_status = 'PROCESSING' AND lease_expires_at IS NULL))
					""", new MapSqlParameterSource("id", run).addValue("at", java.sql.Timestamp.from(orphanNow))
					.addValue("code", ATTEMPT_ORPHANED));
			} catch (RuntimeException e) {
				log.warn("임대 없는 구조화 시도 정리 실패 run={}", run, e);
			}
		}
		int after = adoption.retryAfterAdoption(batchSize).size();
		Map<UUID, String> results = new java.util.LinkedHashMap<>();
		Instant paused = pausedUntil;
		if (paused != null && clock.instant().isBefore(paused)) {
			// AI 후처리 장애로 쉬는 중: 새 시도를 시작하지 않는다
			return new Summary(reclaimed, orphaned, after, 0, results, false);
		}
		if (!model.available()) {
			return new Summary(reclaimed, orphaned, after, 0, results, false);
		}
		// 복구 설정이 있으면 그 버전 하나만, 없고 지정 목록이 있으면 그 버전들만 새 시도 대상
		// (회수·채택 뒤 품질 처리는 유료 호출이 없어 그대로 전체)
		java.util.Collection<UUID> scope = newAttemptScope();
		int limit = scope == null ? Math.min(batchSize, fullModeRemainingToday()) : batchSize;
		if (limit <= 0) {
			log.info("구조화 전체 모드 하루 새 시도 상한({}건)에 닿아 오늘은 새 시도를 시작하지 않습니다", dailyLimit);
			return new Summary(reclaimed, orphaned, after, 0, results, true);
		}
		for (NoticeStructuringTargetQuery.Target target : targets.next(limit, scope)) {
			String result;
			try {
				result = attempt(target.revisionId());
			} catch (RuntimeException e) {
				log.warn("구조화 시도 실패 revision={}", target.revisionId(), e);
				result = "ERROR:" + e.getClass().getSimpleName();
			}
			results.put(target.revisionId(), result);
			if (result.startsWith("FAILED:" + PostprocessModelStage.AI_UNAVAILABLE)) {
				pausedUntil = clock.instant().plus(AI_UNAVAILABLE_PAUSE);
				log.warn("AI 후처리가 답하지 않아 구조화 새 시도를 {}까지 멈춥니다 revision={} result={}", pausedUntil,
					target.revisionId(), result);
				break;
			}
		}
		return new Summary(reclaimed, orphaned, after, results.size(), results, true);
	}

	/**
	 * 전체 모드에서 오늘(한국 시각, 실행기 시계 기준) 더 시작할 수 있는 새 시도 수. 오늘 시작한 공고 구조화 시도를 경로(전체·지정 목록·복구)와
	 * 상관없이 세되, 유료 모델 호출 없이 일시 장애로 끝난 시도(AI_POSTPROCESS_UNAVAILABLE·ATTEMPT_ORPHANED·UNEXPECTED_ERROR)는 세지 않는다
	 * (시도 3회 상한과 같은 {@code fn_be2_structuring_attempt_counted}, AI 리뷰). {@link #dailyLimit}이 0 이하면 상한 없음.
	 */
	int fullModeRemainingToday() {
		if (dailyLimit <= 0) {
			return Integer.MAX_VALUE;
		}
		java.time.ZonedDateTime dayStart = clock.instant().atZone(SEOUL).toLocalDate().atStartOfDay(SEOUL);
		Long started = jdbc.queryForObject("""
			SELECT count(*) FROM processing_run a
			WHERE a.event_type = 'PROCESSING' AND a.run_type = 'NOTICE_STRUCTURING' AND a.document_id IS NULL
			  AND a.created_at >= :from AND a.created_at < :to
			  AND fn_be2_structuring_attempt_counted(a.id, a.run_status, a.error_code)
			""", new MapSqlParameterSource("from", java.sql.Timestamp.from(dayStart.toInstant()))
			.addValue("to", java.sql.Timestamp.from(dayStart.plusDays(1).toInstant())), Long.class);
		return (int) Math.max(0, dailyLimit - (started == null ? 0 : started));
	}

	/** 새 시도 대상 범위: 복구(1건) 우선, 그다음 일반 경로 지정 목록, 둘 다 없으면 null(전체). */
	java.util.Collection<UUID> newAttemptScope() {
		if (recovery.revisionId() != null) {
			return List.of(recovery.revisionId());
		}
		return targetRevisionIds.isEmpty() ? null : targetRevisionIds;
	}

	private String attempt(UUID revisionId) {
		InputSelectionAutoRule.Result s1 = inputRule.select(revisionId);
		if (!s1.selected()) {
			return "SKIPPED:" + s1.holdReason();
		}
		List<InputRef> manifest = jdbc.query("""
			SELECT input_key, content_fingerprint FROM notice_input_selection_item WHERE input_selection_id = :sel
			ORDER BY input_key
			""", new MapSqlParameterSource("sel", s1.inputSelectionId()),
			(rs, n) -> new InputRef(rs.getString("input_key"), rs.getString("content_fingerprint")));
		Instant now = clock.instant();
		NoticeResultSetStore.Attempt started = attempts.startAttempt(revisionId, POLICY_VERSION, manifest, now);
		if (!attempts.markProcessing(started.runId(), null, now)) {
			return "SKIPPED:NOT_QUEUED";
		}
		UUID lease = calls.lease(started.runId(), LEASE, now);
		if (lease == null) {
			return "SKIPPED:LEASE_TAKEN";
		}
		try {
			return runAttempt(revisionId, started.runId(), lease, s1.inputSelectionId());
		} catch (RuntimeException e) {
			closeAfterUnexpected(started.runId(), e);
			throw e;
		}
	}

	/**
	 * 시도 중 예상 못한 예외: 보내는 중(SENDING)이거나 준비만 한(PREPARED) 159 호출이 없으면 그 자리에서 {@value #UNEXPECTED_ERROR}로
	 * 닫고 예외 내용을 남긴다(임대 15분을 기다리지 않고, 원인이 보이게). 그런 호출이 있으면 그 호출의 상태(UNKNOWN·NOT_SENT)를 함께
	 * 정리하는 임대 만료 회수에 맡긴다.
	 */
	private void closeAfterUnexpected(UUID runId, RuntimeException cause) {
		try {
			Boolean open = jdbc.queryForObject("""
				SELECT EXISTS (SELECT 1 FROM notice_structuring_call
				               WHERE processing_run_id = :run AND call_status IN ('PREPARED', 'SENDING'))
				""", new MapSqlParameterSource("run", runId), Boolean.class);
			if (Boolean.TRUE.equals(open)) {
				log.warn("구조화 시도 중 예외, 진행 중인 호출이 있어 임대 만료 회수에 맡깁니다 run={}", runId);
				return;
			}
			String message = cause.getClass().getSimpleName() + (cause.getMessage() == null ? "" : ": " + cause.getMessage());
			attempts.finishAttempt(runId, "FAILED", clock.instant(), UNEXPECTED_ERROR,
				message.length() > 500 ? message.substring(0, 500) : message);
		} catch (RuntimeException e) {
			log.warn("구조화 시도 예외 뒤 정리 실패 run={}", runId, e);
		}
	}

	private String runAttempt(UUID revisionId, UUID runId, UUID lease, UUID inputSelectionId) {
		Outcome outcome = model.run(new Attempt(revisionId, runId, lease, inputSelectionId));
		if (!outcome.isFinished()) {
			String code = outcome.errorCode() == null ? "MODEL_STAGE_FAILED" : outcome.errorCode();
			attempts.finishAttempt(runId, "FAILED", clock.instant(), code, null);
			return "FAILED:" + code;
		}
		NoticeStructuringAdoptionStep.Result result = adoption.finish(revisionId, runId, lease, inputSelectionId,
			outcome.resultSetId(), outcome.finalResponse());
		return result.status() == NoticeStructuringAdoptionStep.Status.ADOPTED ? "ADOPTED" : "HELD:" + result.holdReason();
	}

	/**
	 * 임대를 한 번도 얻지 못한 채 남은 구조화 시도(BE3 리뷰 P1): 시도 시작 → PROCESSING → 임대 사이에 프로세스가 끝난 경우.
	 * QUEUED이거나 PROCESSING인데 임대 만료 시각이 없는 것 중 만든 지 {@link #ORPHAN_GRACE}가 지난 것만 고른다(막 시작한 정상 시도와
	 * 겹치지 않게). 임대가 없으면 159 호출을 준비할 수 없으므로 유료 호출은 나간 적이 없다 → 운영자 승인 없이 다음 바퀴가 새 시도를
	 * 시작한다(버전당 시도 3회에는 센다).
	 */
	private List<UUID> orphanedAttempts(int limit) {
		return new ArrayList<>(jdbc.queryForList("""
			SELECT id FROM processing_run
			WHERE event_type = 'PROCESSING' AND run_type = 'NOTICE_STRUCTURING' AND document_id IS NULL
			  AND (run_status = 'QUEUED' OR (run_status = 'PROCESSING' AND lease_expires_at IS NULL))
			  AND created_at <= clock_timestamp() - CAST(:grace AS interval)
			ORDER BY created_at
			LIMIT :limit
			""", new MapSqlParameterSource("limit", limit).addValue("grace", ORPHAN_GRACE.toSeconds() + " seconds"), UUID.class));
	}

	/** 임대가 끝난 PROCESSING 구조화 시도. */
	private List<UUID> expiredAttempts(int limit) {
		return new ArrayList<>(jdbc.queryForList("""
			SELECT id FROM processing_run
			WHERE event_type = 'PROCESSING' AND run_type = 'NOTICE_STRUCTURING' AND document_id IS NULL
			  AND run_status = 'PROCESSING' AND lease_expires_at IS NOT NULL AND lease_expires_at <= clock_timestamp()
			ORDER BY lease_expires_at
			LIMIT :limit
			""", new MapSqlParameterSource("limit", limit), UUID.class));
	}
}

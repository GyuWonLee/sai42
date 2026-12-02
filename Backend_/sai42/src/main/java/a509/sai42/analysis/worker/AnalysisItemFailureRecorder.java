package a509.sai42.analysis.worker;

import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.taskfit.integration.TaskMatchPostprocessInterrupted;
import a509.sai42.analysis.worker.AnalysisExecutionPipeline.Stage;
import a509.sai42.analysis.worker.AnalysisItemClaimRepository.Claim;
import a509.sai42.analysis.worker.AnalysisItemOutcomeRepository.Failure;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;

/**
 * 워커 실패·보류를 별도 TX로 기록하는 공용 부품. 운영 {@code Bindings.failed}가 이것을 부른다.
 * <ul>
 *   <li>보류({@code PLAN_NOT_READY})와 실패를 같은 종료로 남기되 코드로 구분한다. 메시지는 사유 접두어만 남긴다(원문·근거 미포함).</li>
 *   <li>기업 자격 상실은 {@code COMPANY_ACCESS_REVOKED}로 남긴다.</li>
 *   <li>최종화 단계 실패는 저장 결과 복구 대상이라 항목을 닫지 않는다.</li>
 * </ul>
 */
public final class AnalysisItemFailureRecorder {
	private static final Logger log = LoggerFactory.getLogger(AnalysisItemFailureRecorder.class);

	/**
	 * 9.6 후처리 대기 재시도(11-11 9.6 후처리 복구 설계 §2-2). 최초 호출 뒤 추가 재시도 {@code intervals.size()}회,
	 * n번째 재시도 간격은 {@code intervals[n]}(기본 1·2·4·8·16·30분, 30분은 간격 하나의 상한). 첫 재시도는 원장 lease
	 * ({@code ledgerLeaseSeconds}, 첫 송신 점유)가 끝난 뒤여야 검증 재개 점유가 막히지 않으므로 둘 중 긴 쪽을 쓴다.
	 * 회차는 후처리 대기로 다시 올린 횟수({@code postprocess_retry_count})로 센다. 항목 점유 세대({@code attempt_count})와 따로라서
	 * 점유 만료 재큐잉이 재시도 회차를 줄이지 않는다.
	 */
	public record PostprocessRetry(java.util.List<java.time.Duration> intervals, int ledgerLeaseSeconds) {
		public static final java.util.List<java.time.Duration> DEFAULT_INTERVALS = java.util.stream.Stream.of(1, 2, 4, 8, 16, 30)
			.map(java.time.Duration::ofMinutes).toList();
		/** 보류가 이만큼 이어지면 경고 로그를 남긴다. */
		public static final java.time.Duration WARN_AFTER = java.time.Duration.ofMinutes(30);

		public PostprocessRetry {
			intervals = java.util.List.copyOf(intervals);
			if (intervals.stream().anyMatch(d -> d.isZero() || d.isNegative())) throw new IllegalArgumentException("Positive retry intervals required");
			if (ledgerLeaseSeconds < 0) throw new IllegalArgumentException("Ledger lease must not be negative");
		}

		public static PostprocessRetry defaults(int ledgerLeaseSeconds) {
			return new PostprocessRetry(DEFAULT_INTERVALS, ledgerLeaseSeconds);
		}

		/** n(0부터)번째 재시도 지연(초). 회차를 다 썼으면 -1. */
		long delaySeconds(int retryIndex) {
			if (retryIndex < 0 || retryIndex >= intervals.size()) return -1;
			long interval = intervals.get(retryIndex).toSeconds();
			return retryIndex == 0 ? Math.max(interval, ledgerLeaseSeconds) : interval;
		}

		/** 이 재시도까지 기다린 누적 시간(초, 이번 지연 포함). */
		long waitedSeconds(int retryIndex) {
			long total = 0;
			for (int i = 0; i <= retryIndex && i < intervals.size(); i++) total += delaySeconds(i);
			return total;
		}
	}

	private final AnalysisItemOutcomeRepository outcomes;
	private final TransactionTemplate tx;
	private final PostprocessRetry retry;

	public AnalysisItemFailureRecorder(AnalysisItemOutcomeRepository outcomes, PlatformTransactionManager manager) {
		this(outcomes, manager, null);
	}

	/** @param retry 9.6 후처리 대기 재시도. null이면(스위치 꺼짐) 후처리 대기도 지금처럼 실패로 닫는다 */
	public AnalysisItemFailureRecorder(AnalysisItemOutcomeRepository outcomes, PlatformTransactionManager manager, PostprocessRetry retry) {
		this.outcomes = Objects.requireNonNull(outcomes);
		this.tx = new TransactionTemplate(manager);
		this.retry = retry;
	}

	/** @return 항목을 닫았으면 true. 최종화 단계이거나 이미 다른 세대가 끝냈거나 다시 대기열에 올렸으면 false */
	public boolean record(Claim claim, Stage stage, RuntimeException failure) {
		if (TransactionSynchronizationManager.isActualTransactionActive()) {
			throw new IllegalStateException("Failure recording must not join the failed work transaction");
		}
		if (stage == Stage.FINALIZE) {
			log.warn("analysis_finalize_failed itemId={} cause={} (kept for finalization recovery)", claim.itemId(),
				failure.getClass().getSimpleName());
			return false;
		}
		var interrupted = TaskMatchPostprocessInterrupted.find(failure);
		if (interrupted != null) return recordInterrupted(claim, stage, interrupted);
		Failure classified = classify(failure);
		boolean closed = Boolean.TRUE.equals(tx.execute(status -> outcomes.fail(claim, classified)));
		log.info("analysis_item_closed itemId={} stage={} code={} closed={}", claim.itemId(), stage, classified.code(), closed);
		return closed;
	}

	/**
	 * 9.6 후처리 중단(원장은 RECEIVED 그대로). 대기(PENDING)는 스위치가 켜져 있고 회차가 남았으면 다시 대기열에 올리고, 다 썼으면 실패 경보와 함께 닫는다.
	 * 인증(AUTH)은 자동 재시도 없이 설정 경보를 남기고, 스위치가 켜져 있으면 닫지 않고 운영자 재개 대기로 둔다.
	 * 운영자가 인증을 고친 뒤 풀면 같은 원장 시도·보관 응답으로 재개한다. 스위치가 꺼져 있으면 지금처럼 닫는다. 로그에는 원문·근거를 남기지 않는다.
	 */
	private boolean recordInterrupted(Claim claim, Stage stage, TaskMatchPostprocessInterrupted interrupted) {
		if (interrupted.reason() == TaskMatchPostprocessInterrupted.Reason.AUTH) {
			log.error("task_match_ai_auth_failed itemId={} status={} (settings/authentication alarm; ledger kept RECEIVED)", claim.itemId(),
				interrupted.status());
			var auth = new Failure(TaskMatchPostprocessInterrupted.AUTH_CODE, "HTTP_" + interrupted.status());
			if (retry == null) return close(claim, stage, auth);
			var held = tx.execute(status -> outcomes.holdForOperator(claim, auth));
			if (held == AnalysisItemOutcomeRepository.Postponed.NOT_PENDING) return close(claim, stage, auth);
			log.info("task_match_postprocess_operator_hold itemId={} stage={} status={} result={} "
				+ "(release with sp_be3_release_operator_held_analysis_item after fixing authentication)", claim.itemId(), stage,
				interrupted.status(), held);
			return false;
		}
		if (retry == null) return close(claim, stage, new Failure(TaskMatchPostprocessInterrupted.PENDING_CODE, "RESUME_DISABLED"));
		// 회차는 후처리 대기로 다시 올린 횟수로 센다(항목 점유 세대와 분리). 이 세대의 항목이 아니면 건드리지 않는다
		var retries = outcomes.postprocessRetries(claim);
		if (retries.isEmpty()) {
			log.info("task_match_postprocess_pending itemId={} stage={} skipped=STALE", claim.itemId(), stage);
			return false;
		}
		int retryIndex = retries.getAsInt();
		long delay = retry.delaySeconds(retryIndex);
		if (delay < 0) {
			log.error("task_match_postprocess_exhausted itemId={} retries={} status={} (failure alarm; ledger kept RECEIVED)", claim.itemId(),
				retry.intervals().size(), interrupted.status());
			return close(claim, stage, new Failure("TASK_MATCH_POSTPROCESS_EXHAUSTED", null));
		}
		var reason = new Failure(TaskMatchPostprocessInterrupted.PENDING_CODE, interrupted.status() == 0 ? "UNREACHABLE" : "HTTP_" + interrupted.status());
		var postponed = tx.execute(status -> outcomes.postpone(claim, retryIndex, delay, reason));
		if (postponed == AnalysisItemOutcomeRepository.Postponed.NOT_PENDING) {
			// 검증 전에 멈춘 보관 응답이 없으면 이어 갈 것이 없다: 다시 올리지 않고 닫는다
			return close(claim, stage, new Failure(TaskMatchPostprocessInterrupted.PENDING_CODE, "NO_STORED_RESPONSE"));
		}
		long waited = retry.waitedSeconds(retryIndex);
		if (postponed == AnalysisItemOutcomeRepository.Postponed.POSTPONED && waited >= PostprocessRetry.WARN_AFTER.toSeconds()) {
			log.warn("task_match_postprocess_pending_long itemId={} retryNo={} waitedSeconds={} (warning: held over 30 minutes)", claim.itemId(),
				retryIndex + 1, waited);
		}
		log.info("task_match_postprocess_pending itemId={} stage={} retryNo={} delaySeconds={} status={} result={}", claim.itemId(), stage,
			retryIndex + 1, delay, interrupted.status(), postponed);
		return false;
	}

	private boolean close(Claim claim, Stage stage, Failure failure) {
		boolean closed = Boolean.TRUE.equals(tx.execute(status -> outcomes.fail(claim, failure)));
		log.info("analysis_item_closed itemId={} stage={} code={} closed={}", claim.itemId(), stage, failure.code(), closed);
		return closed;
	}

	static Failure classify(RuntimeException failure) {
		if (failure instanceof AssessmentFailure assessment) {
			return new Failure(assessment.kind().name(), reasonPrefix(assessment.getMessage()));
		}
		if (failure instanceof BusinessException business && business.getErrorCode() == CommonErrorCode.COMPANY_ACCESS_DENIED) {
			return new Failure("COMPANY_ACCESS_REVOKED", null);
		}
		return new Failure("INTERNAL_ERROR", failure.getClass().getSimpleName());
	}

	// "WEIGHTS_NOT_READY: ..." → "WEIGHTS_NOT_READY". 사유 코드가 없으면 남기지 않는다
	static String reasonPrefix(String message) {
		if (message == null) return null;
		int colon = message.indexOf(':');
		String head = (colon < 0 ? message : message.substring(0, colon)).strip();
		return head.matches("[A-Z][A-Z0-9_]{0,63}") ? head : null;
	}
}

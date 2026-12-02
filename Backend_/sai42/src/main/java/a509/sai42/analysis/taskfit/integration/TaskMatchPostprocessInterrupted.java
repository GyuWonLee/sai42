package a509.sai42.analysis.taskfit.integration;

import java.util.Objects;

/**
 * 9.6 후처리 검증({@code POST /internal/v1/task-matches})이 응답을 판정하지 못하고 멈췄다(11-11 9.6 후처리 복구 설계 §2-1).
 * GMS 원응답은 이미 원장에 보관돼 있고 응답 자체에는 문제가 없으므로 원장을 {@code REJECTED}로 바꾸지 않는다
 * (그래서 {@code AssessmentFailure}가 아니다 — 원장 어댑터가 AssessmentFailure만 REJECTED로 기록한다).
 * <ul>
 *   <li>{@link Reason#PENDING}: 연결 오류·시간 초과·429·500·502·503·504·다른 복구가 점유 중. 정해진 간격으로 다시 시도한다.</li>
 *   <li>{@link Reason#AUTH}: 401·403. 설정·인증 경보, 재시도하지 않는다(고친 뒤 수동 재개).</li>
 * </ul>
 * 메시지는 사유 코드와 상태만 남긴다(원문·근거 없음).
 */
public final class TaskMatchPostprocessInterrupted extends RuntimeException {

	public enum Reason { PENDING, AUTH }

	public static final String PENDING_CODE = "TASK_MATCH_POSTPROCESS_PENDING";
	public static final String AUTH_CODE = "TASK_MATCH_AI_AUTH";

	private final Reason reason;
	private final int status;

	public TaskMatchPostprocessInterrupted(Reason reason, int status, String detail, Throwable cause) {
		super((reason == Reason.PENDING ? PENDING_CODE : AUTH_CODE) + ": " + Objects.requireNonNull(detail), cause);
		this.reason = Objects.requireNonNull(reason);
		this.status = status;
	}

	public Reason reason() {
		return reason;
	}

	/** AI 응답 상태. 응답이 없으면(연결 오류·시간 초과) 0. */
	public int status() {
		return status;
	}

	public String code() {
		return reason == Reason.PENDING ? PENDING_CODE : AUTH_CODE;
	}

	/** 일시 장애로 보고 다시 시도하는 후처리 응답 상태. */
	static boolean transientStatus(int status) {
		return status == 429 || status == 500 || status == 502 || status == 503 || status == 504;
	}

	static boolean authStatus(int status) {
		return status == 401 || status == 403;
	}

	/** 원인 사슬에서 찾는다(단계·파이프라인이 감쌀 수 있음). */
	public static TaskMatchPostprocessInterrupted find(Throwable failure) {
		for (Throwable t = failure; t != null; t = t.getCause()) {
			if (t instanceof TaskMatchPostprocessInterrupted interrupted) return interrupted;
			if (t.getCause() == t) break;
		}
		return null;
	}
}

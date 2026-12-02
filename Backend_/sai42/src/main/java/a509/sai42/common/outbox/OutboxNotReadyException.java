package a509.sai42.common.outbox;

import java.util.Objects;

/**
 * 받는 쪽(재분석 접수)이 "아직 준비 안 됨"으로 거절했다는 뜻. 원천이 확정되면 받을 수 있으므로 실패로 세지 않는다.
 * 공통 발송기는 이 예외(또는 cause 사슬 안의 이 예외)를 받으면 시도 횟수를 올리지 않고 QUEUED로 두며, 이벤트 나이만큼(최대
 * {@link OutboxProperties#backoffMax()}) 기다렸다 다시 보낸다. 그 밖의 거절(기업 자격 없음, 본문 읽기 실패 등)은 이 예외가 아니다.
 * 재분석 접수 어댑터가 자기 미준비 판단을 이 예외로 바꿔 던진다.
 */
public class OutboxNotReadyException extends RuntimeException {

	public enum Reason {
		// 공고 분야 분류 전·코드표 비호환
		CLASSIFICATION_NOT_READY,
		// 공고 버전 미확정(읽기 모델·준비 전이가 이벤트보다 늦음)
		NOTICE_NOT_FINALIZED,
		// 기업 프로필 미확정(대상 스냅숏이 원인 버전보다 낡음)
		PROFILE_NOT_FINALIZED
	}

	private final Reason reason;

	/**
	 * @param detail 운영 로그·last_error용 짧은 원인. 원문 본문·개인 정보·토큰을 넣지 않는다
	 */
	public OutboxNotReadyException(Reason reason, String detail) {
		this(reason, detail, null);
	}

	/**
	 * @param cause 받는 쪽의 원래 예외(예: `reanalysis` 모듈의 미준비 예외). 없으면 null
	 */
	public OutboxNotReadyException(Reason reason, String detail, Throwable cause) {
		super(Objects.requireNonNull(reason, "reason") + ": " + Objects.requireNonNull(detail, "detail"), cause);
		this.reason = reason;
	}

	public Reason reason() {
		return reason;
	}

	/**
	 * 예외 또는 그 cause 사슬에서 미준비 예외를 찾는다. 없으면 null.
	 */
	static OutboxNotReadyException find(Throwable error) {
		for (Throwable cause = error; cause != null; cause = cause.getCause()) {
			if (cause instanceof OutboxNotReadyException notReady) {
				return notReady;
			}
		}
		return null;
	}
}

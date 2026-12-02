package a509.sai42.reanalysis.api;

import java.util.Map;
import java.util.Objects;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;

/**
 * 재분석 요청을 지금은 받을 수 없지만 원천이 확정되면 받을 수 있는 경우(BE1 2차 의견 11-09 합의: 미준비는 재시도 대상).
 * 오류 코드는 기존과 같은 {@link CommonErrorCode#STATE_CONFLICT}라 호출부 동작은 바뀌지 않는다.
 * outbox 어댑터는 이 예외만 골라 BE1 미준비 예외로 옮긴다(BE1이 common.outbox에 타입을 정하면 연결).
 * 정합성 불일치(버전 역전·전이 ID 불일치 등)는 이 예외가 아니라 일반 STATE_CONFLICT로 남는다.
 */
public class ReanalysisNotReadyException extends BusinessException {

	public enum Reason { NOTICE_NOT_FINALIZED, PROFILE_NOT_FINALIZED }

	private final Reason reason;

	public ReanalysisNotReadyException(Reason reason, String detail) {
		super(CommonErrorCode.STATE_CONFLICT, CommonErrorCode.STATE_CONFLICT.message(), java.util.List.of(),
			Map.of("notReadyReason", Objects.requireNonNull(reason).name()));
		this.reason = reason;
		this.detail = Objects.requireNonNull(detail);
	}

	private final String detail;

	public Reason reason() {
		return reason;
	}

	/** 운영 로그용 짧은 원인(원문 payload·개인 정보 없음). */
	public String detail() {
		return detail;
	}
}

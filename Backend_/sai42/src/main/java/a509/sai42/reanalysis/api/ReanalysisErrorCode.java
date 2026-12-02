package a509.sai42.reanalysis.api;

import org.springframework.http.HttpStatus;

import a509.sai42.common.exception.ErrorCode;

/**
 * 재분석 접수 전용 오류 코드.
 */
public enum ReanalysisErrorCode implements ErrorCode {

	/**
	 * 펼친 대상 기업이 접수 시점에 분석 대상이 아니다(회원 탈퇴·기업 정리 등). BE1 공통 {@code COMPANY_ACCESS_DENIED}(권한 없음)와
	 * 구분한다. 미준비가 아닌 일반 거절이라 outbox는 시도 상한 뒤 FAILED로 끝난다. HTTP 상태는 기존과 같은 403이다.
	 */
	COMPANY_NOT_ELIGIBLE(HttpStatus.FORBIDDEN, "분석 대상 기업이 아닙니다.");

	private final HttpStatus status;
	private final String message;

	ReanalysisErrorCode(HttpStatus status, String message) {
		this.status = status;
		this.message = message;
	}

	@Override
	public HttpStatus status() {
		return status;
	}

	@Override
	public String code() {
		return name();
	}

	@Override
	public String message() {
		return message;
	}
}

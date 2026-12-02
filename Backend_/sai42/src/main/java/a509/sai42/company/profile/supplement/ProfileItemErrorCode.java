package a509.sai42.company.profile.supplement;

import org.springframework.http.HttpStatus;

import a509.sai42.common.exception.ErrorCode;

/**
 * 기업 정보 직접 보완 오류 코드(API 명세 6.11).
 */
public enum ProfileItemErrorCode implements ErrorCode {

	// 입력값이 공공 값과 다르다. error.details에 공공 값을 담고, 회원이 확인하면 confirmConflict로 다시 보낸다
	SOURCE_CONFLICT(HttpStatus.CONFLICT, "공공 자료와 값이 다릅니다. 이 값으로 입력할지 확인해 주세요.");

	private final HttpStatus status;
	private final String message;

	ProfileItemErrorCode(HttpStatus status, String message) {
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

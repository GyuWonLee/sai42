package a509.sai42.user.policy;

import org.springframework.http.HttpStatus;

import a509.sai42.common.exception.ErrorCode;

/**
 * 약관 동의 오류 코드(API 명세 6.2 가입, 6.23 약관).
 */
public enum PolicyErrorCode implements ErrorCode {

	// 지금 적용 중인 필수 문서에 동의하지 않음(fieldErrors: 빠진 policyType)
	POLICY_CONSENT_REQUIRED(HttpStatus.UNPROCESSABLE_CONTENT, "필수 약관에 동의해 주세요."),
	// 은퇴했거나 없는 약관 버전에 동의함. 화면은 약관 목록을 다시 받는다
	POLICY_VERSION_OUTDATED(HttpStatus.UNPROCESSABLE_CONTENT, "약관이 바뀌었습니다. 최신 약관을 확인한 뒤 다시 동의해 주세요.");

	private final HttpStatus status;
	private final String message;

	PolicyErrorCode(HttpStatus status, String message) {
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

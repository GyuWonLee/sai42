package a509.sai42.auth;

import org.springframework.http.HttpStatus;

import a509.sai42.common.exception.ErrorCode;

/**
 * 가입 이메일 인증·회원가입·로그인 오류 코드(API 명세 3.5, 6.1·6.2·6.21).
 * 호출 제한 초과는 공통 TOO_MANY_REQUESTS(RateLimitExceededException)를 쓴다.
 */
public enum AuthErrorCode implements ErrorCode {

	EMAIL_ALREADY_EXISTS(HttpStatus.CONFLICT, "이미 가입된 이메일입니다."),
	PASSWORD_POLICY_VIOLATION(HttpStatus.UNPROCESSABLE_CONTENT, "비밀번호 정책을 충족하지 않습니다."),
	EMAIL_VERIFICATION_CODE_INVALID(HttpStatus.UNPROCESSABLE_CONTENT, "인증 코드가 일치하지 않습니다."),
	EMAIL_VERIFICATION_EXPIRED(HttpStatus.UNPROCESSABLE_CONTENT, "인증 시간이 만료되었습니다. 인증을 다시 요청해 주세요."),
	EMAIL_VERIFICATION_LOCKED(HttpStatus.CONFLICT, "인증 실패 횟수를 초과했습니다. 인증을 다시 요청해 주세요."),
	EMAIL_VERIFICATION_REQUIRED(HttpStatus.UNPROCESSABLE_CONTENT, "이메일 인증이 필요합니다."),
	BUSINESS_NOT_ACTIVE(HttpStatus.UNPROCESSABLE_CONTENT, "계속사업자 상태가 아닌 사업자등록번호입니다."),
	BUSINESS_STATUS_LOOKUP_FAILED(HttpStatus.BAD_GATEWAY, "사업자 상태를 확인하지 못했습니다. 잠시 후 다시 시도해 주세요.", true),
	INTEREST_INDUSTRIES_REQUIRED(HttpStatus.UNPROCESSABLE_CONTENT, "관심 분야를 하나 이상 선택해 주세요."),
	// 올바른 상호는 알려주지 않는다(사업자번호만으로 가입 기업명을 알아내지 못하게)
	COMPANY_NAME_MISMATCH(HttpStatus.UNPROCESSABLE_CONTENT, "기업명이 사업자등록번호와 맞지 않습니다. 사업자등록증에 적힌 상호를 입력해 주세요."),
	// 계정 없음·비밀번호 불일치·잠금 등 원인과 관계없이 하나의 코드로 응답한다(계정 존재 여부 비노출).
	LOGIN_FAILED(HttpStatus.UNAUTHORIZED, "이메일 또는 비밀번호를 확인해 주세요."),
	// 무효·만료·재사용 감지 refresh. 원인을 구분하지 않으며 재로그인이 필요하다(API 명세 6.21).
	REFRESH_TOKEN_INVALID(HttpStatus.UNAUTHORIZED, "로그인이 만료되었습니다. 다시 로그인해 주세요."),
	// 로그인한 상태에서 본인 확인용 비밀번호 재입력이 틀림(회원 탈퇴 6.19). 로그인 실패(401)와 구분한다
	PASSWORD_MISMATCH(HttpStatus.UNPROCESSABLE_CONTENT, "비밀번호가 일치하지 않습니다.");

	private final HttpStatus status;
	private final String message;
	private final boolean retryable;

	AuthErrorCode(HttpStatus status, String message) {
		this(status, message, false);
	}

	AuthErrorCode(HttpStatus status, String message, boolean retryable) {
		this.status = status;
		this.message = message;
		this.retryable = retryable;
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

	@Override
	public boolean retryable() {
		return retryable;
	}
}

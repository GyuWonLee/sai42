package a509.sai42.common.exception;

import org.springframework.http.HttpStatus;

/**
 * 오류 코드 공통 계약. 모듈별 enum이 구현한다(예: CommonErrorCode, AuthErrorCode).
 * code는 API 명세 3.5의 오류 코드 문자열과 같아야 한다.
 */
public interface ErrorCode {

	HttpStatus status();

	String code();

	String message();

	default boolean retryable() {
		return false;
	}
}

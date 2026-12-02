package a509.sai42.common.exception;

import java.util.List;
import java.util.Map;

import org.springframework.http.ResponseEntity;

import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.response.ErrorBody;
import a509.sai42.common.response.ErrorBody.FieldErrorDetail;

/**
 * ErrorCode를 API 명세 3.3 오류 응답으로 바꾼다. 전역 예외 처리기와 보안 필터 처리기가 함께 쓴다.
 */
public final class ErrorResponses {

	private ErrorResponses() {
	}

	public static ApiResponse<Void> body(ErrorCode errorCode) {
		return body(errorCode, errorCode.message(), List.of());
	}

	public static ApiResponse<Void> body(ErrorCode errorCode, String message, List<FieldErrorDetail> fieldErrors) {
		return body(errorCode, message, fieldErrors, null);
	}

	public static ApiResponse<Void> body(ErrorCode errorCode, String message, List<FieldErrorDetail> fieldErrors,
		Map<String, Object> details) {
		return ApiResponse.fail(new ErrorBody(errorCode.code(), message, List.copyOf(fieldErrors), errorCode.retryable(),
			details));
	}

	public static ResponseEntity<ApiResponse<Void>> entity(ErrorCode errorCode) {
		return ResponseEntity.status(errorCode.status()).body(body(errorCode));
	}

	public static ResponseEntity<ApiResponse<Void>> entity(ErrorCode errorCode, String message,
		List<FieldErrorDetail> fieldErrors) {
		return entity(errorCode, message, fieldErrors, null);
	}

	public static ResponseEntity<ApiResponse<Void>> entity(ErrorCode errorCode, String message,
		List<FieldErrorDetail> fieldErrors, Map<String, Object> details) {
		return ResponseEntity.status(errorCode.status()).body(body(errorCode, message, fieldErrors, details));
	}
}

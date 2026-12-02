package a509.sai42.common.exception;

import java.util.List;
import java.util.Map;

import a509.sai42.common.response.ErrorBody.FieldErrorDetail;

/**
 * 업무 예외는 이 예외 하나로 던진다. 응답 메시지를 바꿀 때만 message를 넘긴다.
 */
public class BusinessException extends RuntimeException {

	private final ErrorCode errorCode;
	private final List<FieldErrorDetail> fieldErrors;
	private final Map<String, Object> details;

	public BusinessException(ErrorCode errorCode) {
		this(errorCode, errorCode.message(), List.of());
	}

	public BusinessException(ErrorCode errorCode, String message) {
		this(errorCode, message, List.of());
	}

	public BusinessException(ErrorCode errorCode, String message, List<FieldErrorDetail> fieldErrors) {
		this(errorCode, message, fieldErrors, null);
	}

	/**
	 * @param details 오류마다 정해진 추가 정보(응답 error.details). 없으면 null
	 */
	public BusinessException(ErrorCode errorCode, String message, List<FieldErrorDetail> fieldErrors,
		Map<String, Object> details) {
		super(message);
		this.errorCode = errorCode;
		this.fieldErrors = List.copyOf(fieldErrors);
		this.details = details;
	}

	public ErrorCode getErrorCode() {
		return errorCode;
	}

	public List<FieldErrorDetail> getFieldErrors() {
		return fieldErrors;
	}

	public Map<String, Object> getDetails() {
		return details;
	}
}

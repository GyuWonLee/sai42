package a509.sai42.common.response;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * @param details 오류마다 정해진 추가 정보(예: 409 SOURCE_CONFLICT의 공공 값). 없으면 응답에서 빠진다(API 명세 3.3)
 */
public record ErrorBody(
	String code,
	String message,
	List<FieldErrorDetail> fieldErrors,
	boolean retryable,
	@JsonInclude(JsonInclude.Include.NON_NULL) Map<String, Object> details
) {

	public ErrorBody(String code, String message, List<FieldErrorDetail> fieldErrors, boolean retryable) {
		this(code, message, fieldErrors, retryable, null);
	}

	public record FieldErrorDetail(String field, String reason) {
	}
}

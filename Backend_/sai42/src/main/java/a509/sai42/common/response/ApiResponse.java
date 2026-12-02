package a509.sai42.common.response;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

import a509.sai42.common.logging.RequestIdContext;

/**
 * API 명세 3.2·3.3 공통 응답. 성공이면 data·warnings, 실패면 error를 담는다.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ApiResponse<T>(
	boolean success,
	T data,
	List<ApiWarning> warnings,
	ErrorBody error,
	Meta meta
) {

	public static <T> ApiResponse<T> ok(T data) {
		return ok(data, List.of());
	}

	public static <T> ApiResponse<T> ok(T data, List<ApiWarning> warnings) {
		return new ApiResponse<>(true, data, List.copyOf(warnings), null, Meta.current());
	}

	public static ApiResponse<Void> fail(ErrorBody error) {
		return new ApiResponse<>(false, null, null, error, Meta.current());
	}

	public record Meta(String requestId) {

		static Meta current() {
			return new Meta(RequestIdContext.current());
		}
	}
}

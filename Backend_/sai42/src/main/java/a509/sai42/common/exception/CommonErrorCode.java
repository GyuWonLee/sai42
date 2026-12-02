package a509.sai42.common.exception;

import org.springframework.http.HttpStatus;

/**
 * 여러 모듈이 함께 쓰는 오류 코드(API 명세 3.4·3.5). 모듈 전용 코드는 각 모듈 enum에 둔다.
 */
public enum CommonErrorCode implements ErrorCode {

	INVALID_REQUEST(HttpStatus.BAD_REQUEST, "요청 형식이 올바르지 않습니다."),
	AUTHENTICATION_REQUIRED(HttpStatus.UNAUTHORIZED, "로그인이 필요합니다."),
	TOKEN_EXPIRED(HttpStatus.UNAUTHORIZED, "로그인이 만료되었습니다."),
	COMPANY_ACCESS_DENIED(HttpStatus.FORBIDDEN, "해당 기업 자료에 접근할 권한이 없습니다."),
	ROLE_NOT_ALLOWED(HttpStatus.FORBIDDEN, "현재 역할로는 실행할 수 없습니다."),
	AFFILIATION_VERIFICATION_REQUIRED(HttpStatus.FORBIDDEN, "소속 확인이 완료된 후 이용할 수 있습니다."),
	SIGNED_URL_EXPIRED(HttpStatus.FORBIDDEN, "파일 접근 URL이 만료되었습니다."),
	RESOURCE_NOT_FOUND(HttpStatus.NOT_FOUND, "대상을 찾을 수 없습니다."),
	METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "지원하지 않는 요청 방식입니다."),
	DUPLICATE_REQUEST(HttpStatus.CONFLICT, "동일한 요청이 이미 처리 중이거나 존재합니다.", true),
	STATE_CONFLICT(HttpStatus.CONFLICT, "현재 상태에서는 실행할 수 없습니다."),
	IDEMPOTENCY_KEY_REUSED(HttpStatus.CONFLICT, "같은 멱등 키가 다른 요청에 사용되었습니다."),
	VERSION_CONFLICT(HttpStatus.PRECONDITION_FAILED, "다른 곳에서 먼저 수정되었습니다. 새로 조회한 뒤 다시 시도해 주세요."),
	FILE_SIZE_EXCEEDED(HttpStatus.CONTENT_TOO_LARGE, "파일 크기는 20MB 이하여야 합니다."),
	FILE_TYPE_NOT_SUPPORTED(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "PDF, HWPX, HWP, DOCX, PNG, JPG 파일만 업로드할 수 있습니다."),
	VALIDATION_ERROR(HttpStatus.UNPROCESSABLE_CONTENT, "입력값을 확인해 주세요."),
	// 모든 호출 제한에 공통(API 명세 3.5). RateLimitExceededException으로 던져 Retry-After를 함께 보낸다.
	TOO_MANY_REQUESTS(HttpStatus.TOO_MANY_REQUESTS, "요청이 너무 많습니다. 잠시 후 다시 시도해 주세요.", true),
	INTERNAL_SERVER_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "일시적인 오류가 발생했습니다.", true),
	EXTERNAL_API_UNAVAILABLE(HttpStatus.BAD_GATEWAY, "외부 서비스 응답이 원활하지 않습니다.", true),
	// Redis 등 내부 저장소 일시 장애(API 명세 3.4: 인증 갱신·호출 제한). 쿠키 삭제만으로 로그아웃 완료라 하지 않는다.
	TEMPORARILY_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "일시적으로 요청을 처리할 수 없습니다. 잠시 후 다시 시도해 주세요.", true),
	ANALYSIS_INVALIDATION_FAILED(HttpStatus.SERVICE_UNAVAILABLE, "요청을 반영하지 못했습니다. 잠시 후 다시 시도해 주세요.", true);

	private final HttpStatus status;
	private final String message;
	private final boolean retryable;

	CommonErrorCode(HttpStatus status, String message) {
		this(status, message, false);
	}

	CommonErrorCode(HttpStatus status, String message, boolean retryable) {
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

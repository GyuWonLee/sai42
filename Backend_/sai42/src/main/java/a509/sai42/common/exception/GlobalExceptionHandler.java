package a509.sai42.common.exception;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.validation.BindException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.response.ErrorBody.FieldErrorDetail;
import jakarta.validation.ConstraintViolationException;

/**
 * 컨트롤러 단계 예외를 API 명세 3.3 오류 응답으로 바꾼다.
 * 보안 필터 단계(401·403)는 여기에 오지 않으므로 common.security의 EntryPoint·AccessDeniedHandler가 처리한다.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

	private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

	@ExceptionHandler(BusinessException.class)
	public ResponseEntity<ApiResponse<Void>> handleBusiness(BusinessException e) {
		ErrorCode errorCode = e.getErrorCode();
		if (errorCode.status().is5xxServerError()) {
			log.warn("업무 처리 실패 code={}", errorCode.code(), e);
		}
		return ErrorResponses.entity(errorCode, e.getMessage(), e.getFieldErrors(), e.getDetails());
	}

	@ExceptionHandler(RateLimitExceededException.class)
	public ResponseEntity<ApiResponse<Void>> handleRateLimit(RateLimitExceededException e) {
		ErrorCode errorCode = e.getErrorCode();
		return ResponseEntity.status(errorCode.status())
			.header(HttpHeaders.RETRY_AFTER, Long.toString(e.retryAfterSeconds()))
			.body(ErrorResponses.body(errorCode));
	}

	// @Valid 본문·@ModelAttribute 검증 실패. MethodArgumentNotValidException은 BindException의 하위 타입이다.
	@ExceptionHandler(BindException.class)
	public ResponseEntity<ApiResponse<Void>> handleBind(BindException e) {
		List<FieldErrorDetail> fieldErrors = e.getBindingResult().getFieldErrors().stream()
			.map(error -> new FieldErrorDetail(error.getField(), error.getDefaultMessage()))
			.toList();
		return validationError(fieldErrors);
	}

	// @RequestParam·@PathVariable 등 메서드 파라미터 검증 실패
	@ExceptionHandler(HandlerMethodValidationException.class)
	public ResponseEntity<ApiResponse<Void>> handleMethodValidation(HandlerMethodValidationException e) {
		List<FieldErrorDetail> fieldErrors = e.getParameterValidationResults().stream()
			.flatMap(result -> result.getResolvableErrors().stream()
				.map(error -> new FieldErrorDetail(result.getMethodParameter().getParameterName(),
					error.getDefaultMessage())))
			.toList();
		return validationError(fieldErrors);
	}

	@ExceptionHandler(ConstraintViolationException.class)
	public ResponseEntity<ApiResponse<Void>> handleConstraintViolation(ConstraintViolationException e) {
		List<FieldErrorDetail> fieldErrors = e.getConstraintViolations().stream()
			.map(violation -> new FieldErrorDetail(violation.getPropertyPath().toString(), violation.getMessage()))
			.toList();
		return validationError(fieldErrors);
	}

	@ExceptionHandler({
		HttpMessageNotReadableException.class,
		MethodArgumentTypeMismatchException.class,
		MissingServletRequestParameterException.class,
		MissingRequestHeaderException.class,
		MissingServletRequestPartException.class
	})
	public ResponseEntity<ApiResponse<Void>> handleBadRequest(Exception e) {
		return ErrorResponses.entity(CommonErrorCode.INVALID_REQUEST);
	}

	@ExceptionHandler(NoResourceFoundException.class)
	public ResponseEntity<ApiResponse<Void>> handleNoResource(NoResourceFoundException e) {
		return ErrorResponses.entity(CommonErrorCode.RESOURCE_NOT_FOUND);
	}

	@ExceptionHandler(HttpRequestMethodNotSupportedException.class)
	public ResponseEntity<ApiResponse<Void>> handleMethodNotSupported(HttpRequestMethodNotSupportedException e) {
		return ErrorResponses.entity(CommonErrorCode.METHOD_NOT_ALLOWED);
	}

	@ExceptionHandler(HttpMediaTypeNotSupportedException.class)
	public ResponseEntity<ApiResponse<Void>> handleMediaTypeNotSupported(HttpMediaTypeNotSupportedException e) {
		return ErrorResponses.entity(CommonErrorCode.FILE_TYPE_NOT_SUPPORTED);
	}

	@ExceptionHandler(MaxUploadSizeExceededException.class)
	public ResponseEntity<ApiResponse<Void>> handleMaxUploadSize(MaxUploadSizeExceededException e) {
		return ErrorResponses.entity(CommonErrorCode.FILE_SIZE_EXCEEDED);
	}

	// JPA @Version 충돌(API 명세 3.4: 412)
	@ExceptionHandler(ObjectOptimisticLockingFailureException.class)
	public ResponseEntity<ApiResponse<Void>> handleOptimisticLock(ObjectOptimisticLockingFailureException e) {
		return ErrorResponses.entity(CommonErrorCode.VERSION_CONFLICT);
	}

	// 컨트롤러 이후(메서드 보안 등)에서 난 인증·인가 예외
	@ExceptionHandler(AuthenticationException.class)
	public ResponseEntity<ApiResponse<Void>> handleAuthentication(AuthenticationException e) {
		return ErrorResponses.entity(CommonErrorCode.AUTHENTICATION_REQUIRED);
	}

	@ExceptionHandler(AccessDeniedException.class)
	public ResponseEntity<ApiResponse<Void>> handleAccessDenied(AccessDeniedException e) {
		return ErrorResponses.entity(CommonErrorCode.ROLE_NOT_ALLOWED);
	}

	// 내부 메시지는 응답에 노출하지 않고 로그로만 남긴다.
	@ExceptionHandler(Exception.class)
	public ResponseEntity<ApiResponse<Void>> handleUnexpected(Exception e) {
		log.error("처리하지 못한 예외", e);
		return ErrorResponses.entity(CommonErrorCode.INTERNAL_SERVER_ERROR);
	}

	private ResponseEntity<ApiResponse<Void>> validationError(List<FieldErrorDetail> fieldErrors) {
		CommonErrorCode errorCode = CommonErrorCode.VALIDATION_ERROR;
		return ErrorResponses.entity(errorCode, errorCode.message(), fieldErrors);
	}
}

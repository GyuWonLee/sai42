package a509.sai42.integration.ai.parse;

/**
 * AI 문서 파싱 API 오류. {@code code}는 AI {@code ErrorResponse.error.code}(예: IDEMPOTENCY_KEY_REUSED,
 * STALE_PROCESSING_ATTEMPT, AI_JOB_NOT_COMPLETED, AI_RESULT_NOT_AVAILABLE, RESULT_EXPIRED, PARSE_SCHEMA_UNSUPPORTED) 또는
 * BE2 분류({@value #TRANSPORT_ERROR}·{@value #UNRECOGNIZED_ERROR}).
 * {@code retryable}은 AI가 준 힌트이며 자동 재시도 명령이 아니다.
 */
public class DocumentParseApiException extends RuntimeException {

	public static final String TRANSPORT_ERROR = "TRANSPORT_ERROR";
	public static final String UNRECOGNIZED_ERROR = "UNRECOGNIZED_ERROR";

	private final Integer httpStatus;
	private final String code;
	private final Boolean retryable;
	private final String stage;

	public DocumentParseApiException(Integer httpStatus, String code, Boolean retryable, String stage, String message) {
		super(message);
		this.httpStatus = httpStatus;
		this.code = code;
		this.retryable = retryable;
		this.stage = stage;
	}

	public Integer httpStatus() {
		return httpStatus;
	}

	public String code() {
		return code;
	}

	public Boolean retryable() {
		return retryable;
	}

	public String stage() {
		return stage;
	}
}

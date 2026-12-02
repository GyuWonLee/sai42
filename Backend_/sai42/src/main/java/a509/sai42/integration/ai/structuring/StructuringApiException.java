package a509.sai42.integration.ai.structuring;

/**
 * AI 구조화 후처리 호출 실패. {@code code}는 AI 오류 코드이거나 이 클라이언트가 붙인 값
 * ({@link #TRANSPORT_ERROR}·{@link #UNRECOGNIZED_ERROR}·{@link #INVALID_RESPONSE})이다. 메시지에 요청·응답 본문은 넣지 않는다.
 */
public class StructuringApiException extends RuntimeException {

	public static final String TRANSPORT_ERROR = "TRANSPORT_ERROR";
	public static final String UNRECOGNIZED_ERROR = "UNRECOGNIZED_ERROR";
	public static final String INVALID_RESPONSE = "INVALID_RESPONSE";

	private final Integer httpStatus;
	private final String code;
	private final Boolean retryable;

	public StructuringApiException(Integer httpStatus, String code, Boolean retryable, String message) {
		super(message);
		this.httpStatus = httpStatus;
		this.code = code;
		this.retryable = retryable;
	}

	/** HTTP 응답을 받지 못했으면 null */
	public Integer httpStatus() {
		return httpStatus;
	}

	public String code() {
		return code;
	}

	/** AI가 알려 준 재시도 가능 여부(정보). 없으면 null */
	public Boolean retryable() {
		return retryable;
	}
}

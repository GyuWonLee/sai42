package a509.sai42.integration.ai.extraction;

/**
 * AI 기업 추출 API 호출 실패. code는 AI 오류 봉투의 code(예: DOCUMENT_TYPE_UNSUPPORTED, INPUT_TOO_LONG) 또는
 * 연결 실패·해석 실패를 뜻하는 아래 값이다.
 */
public class CompanyExtractionApiException extends RuntimeException {

	public static final String TRANSPORT_ERROR = "TRANSPORT_ERROR";
	public static final String UNRECOGNIZED_ERROR = "UNRECOGNIZED_ERROR";

	private final Integer httpStatus;
	private final String code;
	private final boolean retryable;

	public CompanyExtractionApiException(Integer httpStatus, String code, boolean retryable, String message) {
		super(message);
		this.httpStatus = httpStatus;
		this.code = code;
		this.retryable = retryable;
	}

	public Integer httpStatus() {
		return httpStatus;
	}

	public String code() {
		return code;
	}

	/** 같은 입력으로 다시 부를 만한 실패인지(연결 실패·5xx·AI가 retryable로 표시). */
	public boolean retryable() {
		return retryable;
	}
}

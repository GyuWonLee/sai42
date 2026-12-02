package a509.sai42.integration.ai.index;

/**
 * AI 색인 API 호출 실패. code는 AI 오류 봉투의 code 또는 연결 실패·해석 실패를 뜻하는 아래 값이다. 색인은 비용이 없어 호출자가
 * 실패 종류와 관계없이 다시 시도한다(색인 제거는 404를 이미 없음으로 본다).
 */
public class DocumentIndexApiException extends RuntimeException {

	public static final String TRANSPORT_ERROR = "TRANSPORT_ERROR";
	public static final String UNRECOGNIZED_ERROR = "UNRECOGNIZED_ERROR";

	private final Integer httpStatus;
	private final String code;

	public DocumentIndexApiException(String code, String message) {
		this(null, code, message);
	}

	public DocumentIndexApiException(Integer httpStatus, String code, String message) {
		super(message);
		this.httpStatus = httpStatus;
		this.code = code;
	}

	/** AI가 오류로 응답했을 때의 HTTP 상태. 연결 실패·응답 해석 실패면 null */
	public Integer httpStatus() {
		return httpStatus;
	}

	public String code() {
		return code;
	}

	/** AI가 404(대상 없음)로 응답했는지. 색인 제거에서는 이미 없다는 뜻이라 성공으로 본다 */
	public boolean notFound() {
		return httpStatus != null && httpStatus == 404;
	}
}

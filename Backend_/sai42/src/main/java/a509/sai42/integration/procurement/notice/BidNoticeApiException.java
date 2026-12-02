package a509.sai42.integration.procurement.notice;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

/**
 * 나라장터 공고 API 호출 실패.
 *
 * <p>자동 재시도는 하지 않고 {@link #retryable()}로 재시도 가능 여부만 알린다. 재시도 횟수·대기는 수집 작업이 소유한다.
 * 메시지·예외 원인에는 서비스키가 들어가지 않도록 가린 사본만 담는다. {@code rawResponse}는 메시지에 넣지 않는다.</p>
 *
 * <p>외부 API 응답으로 변환할 때는 API 명세 3.5의 {@code EXTERNAL_API_UNAVAILABLE}(502)에 대응시킨다.
 * 그 변환은 공통 예외 처리기가 생기면 그쪽에서 한다.</p>
 */
public class BidNoticeApiException extends RuntimeException {

	private final BidNoticeApiFailureType failureType;
	private final boolean retryable;
	private final boolean timeout;
	private final Integer httpStatus;
	private final String resultCode;
	private final String resultMessage;
	private final String operationName;
	private final Map<String, String> requestParams;
	private final Instant requestedAt;
	private final Instant completedAt;
	private final Duration elapsed;
	private final String rawResponse;
	private final String rawResponseHash;

	BidNoticeApiException(Builder builder, String message, Throwable maskedCause) {
		super(message, maskedCause);
		this.failureType = builder.failureType;
		this.retryable = builder.retryable;
		this.timeout = builder.timeout;
		this.httpStatus = builder.httpStatus;
		this.resultCode = builder.resultCode;
		this.resultMessage = builder.resultMessage;
		this.operationName = builder.operationName;
		this.requestParams = Map.copyOf(builder.requestParams);
		this.requestedAt = builder.requestedAt;
		this.completedAt = builder.completedAt;
		this.elapsed = builder.elapsed;
		this.rawResponse = builder.rawResponse;
		this.rawResponseHash = builder.rawResponseHash;
	}

	public BidNoticeApiFailureType failureType() {
		return failureType;
	}

	public boolean retryable() {
		return retryable;
	}

	public boolean timeout() {
		return timeout;
	}

	/** 응답을 받지 못한 경우 {@code null}. */
	public Integer httpStatus() {
		return httpStatus;
	}

	/** 제공기관 결과코드. header를 읽지 못한 경우 {@code null}. */
	public String resultCode() {
		return resultCode;
	}

	public String resultMessage() {
		return resultMessage;
	}

	public String operationName() {
		return operationName;
	}

	/** 서비스키를 뺀 요청 파라미터. */
	public Map<String, String> requestParams() {
		return requestParams;
	}

	public Instant requestedAt() {
		return requestedAt;
	}

	public Instant completedAt() {
		return completedAt;
	}

	public Duration elapsed() {
		return elapsed;
	}

	/** 서비스키를 가린 원문 응답. 응답 본문을 받지 못했으면 {@code null}. */
	public String rawResponse() {
		return rawResponse;
	}

	public String rawResponseHash() {
		return rawResponseHash;
	}

	static Builder builder(BidNoticeApiFailureType failureType) {
		return new Builder(failureType);
	}

	static final class Builder {

		private final BidNoticeApiFailureType failureType;
		private boolean retryable;
		private boolean timeout;
		private Integer httpStatus;
		private String resultCode;
		private String resultMessage;
		private String operationName;
		private Map<String, String> requestParams = Map.of();
		private Instant requestedAt;
		private Instant completedAt;
		private Duration elapsed;
		private String rawResponse;
		private String rawResponseHash;

		private Builder(BidNoticeApiFailureType failureType) {
			this.failureType = failureType;
		}

		Builder retryable(boolean retryable) {
			this.retryable = retryable;
			return this;
		}

		Builder timeout(boolean timeout) {
			this.timeout = timeout;
			return this;
		}

		Builder httpStatus(Integer httpStatus) {
			this.httpStatus = httpStatus;
			return this;
		}

		Builder result(String resultCode, String resultMessage) {
			this.resultCode = resultCode;
			this.resultMessage = resultMessage;
			return this;
		}

		Builder call(String operationName, Map<String, String> requestParams,
				Instant requestedAt, Instant completedAt, Duration elapsed) {
			this.operationName = operationName;
			this.requestParams = requestParams;
			this.requestedAt = requestedAt;
			this.completedAt = completedAt;
			this.elapsed = elapsed;
			return this;
		}

		Builder rawResponse(String rawResponse, String rawResponseHash) {
			this.rawResponse = rawResponse;
			this.rawResponseHash = rawResponseHash;
			return this;
		}

		BidNoticeApiFailureType failureType() {
			return failureType;
		}

		boolean isRetryable() {
			return retryable;
		}

		boolean isTimeout() {
			return timeout;
		}

		Integer httpStatusValue() {
			return httpStatus;
		}

		String resultCodeValue() {
			return resultCode;
		}

		Duration elapsedValue() {
			return elapsed;
		}
	}
}

package a509.sai42.common.exception;

import java.time.Duration;

/**
 * 호출 제한 초과(429 TOO_MANY_REQUESTS). 다시 시도할 수 있을 때까지 남은 시간을 Retry-After 헤더로 보낸다(API 명세 3.5).
 */
public class RateLimitExceededException extends BusinessException {

	private final Duration retryAfter;

	public RateLimitExceededException(Duration retryAfter) {
		super(CommonErrorCode.TOO_MANY_REQUESTS);
		this.retryAfter = retryAfter;
	}

	/**
	 * Retry-After 헤더 값(초). 남은 시간을 초 단위로 올림하고 최소 1초로 둔다.
	 */
	public long retryAfterSeconds() {
		if (retryAfter == null || retryAfter.isNegative()) {
			return 1;
		}
		long seconds = retryAfter.toSeconds() + (retryAfter.toNanosPart() > 0 ? 1 : 0);
		return Math.max(seconds, 1);
	}
}

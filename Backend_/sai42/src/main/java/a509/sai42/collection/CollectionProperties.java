package a509.sai42.collection;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 외부 API 수집 작업(ERD 047) 설정.
 *
 * @param batchSize   작업자가 한 번에 가져갈 작업 수
 * @param lease       작업 점유 유지 시간. 출처 한 번 수집(여러 쪽 호출 포함)보다 길게 둔다
 * @param maxAttempts 작업당 최대 시도 수(047 max_attempts)
 * @param backoffBase 첫 재시도 대기 시간. 이후 실패마다 2배
 * @param backoffMax  재시도 대기 시간 상한
 */
@ConfigurationProperties(prefix = "sai42.collection")
public record CollectionProperties(int batchSize, Duration lease, int maxAttempts, Duration backoffBase,
								   Duration backoffMax) {

	public CollectionProperties {
		batchSize = batchSize <= 0 ? 5 : batchSize;
		lease = lease == null ? Duration.ofMinutes(5) : lease;
		maxAttempts = maxAttempts <= 0 ? 5 : maxAttempts;
		backoffBase = backoffBase == null ? Duration.ofSeconds(30) : backoffBase;
		backoffMax = backoffMax == null ? Duration.ofMinutes(30) : backoffMax;
	}

	/**
	 * n번째 실패 후 다음 시도까지 대기 시간. base × 2^(n-1), 상한 backoffMax.
	 */
	public Duration backoffAfter(int failedAttempts) {
		int exponent = Math.max(0, Math.min(failedAttempts - 1, 30));
		Duration delay = backoffBase.multipliedBy(1L << exponent);
		return delay.compareTo(backoffMax) > 0 ? backoffMax : delay;
	}
}

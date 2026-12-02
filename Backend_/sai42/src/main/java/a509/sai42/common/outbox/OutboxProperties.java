package a509.sai42.common.outbox;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * outbox 발송 설정.
 *
 * @param batchSize    한 번에 선점할 행 수
 * @param lease        선점 유지 시간. 재분석 접수 호출 타임아웃보다 길게 둔다(예: 호출 10초, lease 60초)
 * @param backoffBase  첫 재시도 대기 시간. 이후 실패마다 2배
 * @param backoffMax   재시도 대기 시간 상한
 */
@ConfigurationProperties(prefix = "sai42.outbox")
public record OutboxProperties(int batchSize, Duration lease, Duration backoffBase, Duration backoffMax) {

	public OutboxProperties {
		batchSize = batchSize <= 0 ? 20 : batchSize;
		lease = lease == null ? Duration.ofSeconds(60) : lease;
		backoffBase = backoffBase == null ? Duration.ofSeconds(10) : backoffBase;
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

	/**
	 * 받는 쪽 미준비 뒤 다음 시도까지 대기 시간. 이벤트 나이만큼(오래 기다릴수록 간격이 늘어남), 하한 backoffBase, 상한 backoffMax.
	 * 시도 횟수를 세지 않는 대기라 횟수 대신 나이로 정한다.
	 */
	public Duration notReadyWait(Duration age) {
		if (age.compareTo(backoffBase) < 0) {
			return backoffBase;
		}
		return age.compareTo(backoffMax) > 0 ? backoffMax : age;
	}
}

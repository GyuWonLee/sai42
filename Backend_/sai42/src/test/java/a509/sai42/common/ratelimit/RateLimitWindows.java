package a509.sai42.common.ratelimit;

import java.time.Clock;
import java.time.Duration;

/**
 * 고정 윈도 호출 제한을 실제로 넘기는 테스트용. 반복 호출 도중 윈도 경계를 넘으면 새 윈도에서 다시 세어 429가 나지 않으므로
 * (예: 1분 윈도 끝 몇 초 전에 시작), 지금 윈도에 남은 시간이 부족하면 다음 윈도가 시작될 때까지 기다린다. 윈도 경계는 운영과
 * 같은 {@link RateLimiter.Window}로 계산한다. 시계를 고정하지 않는 이유: Redis 카운터 만료가 시계 기준 윈도 끝으로 잡혀,
 * 고정 시각이 실제보다 과거면 카운터가 바로 사라진다.
 */
public final class RateLimitWindows {

	private RateLimitWindows() {
	}

	/**
	 * @param window 테스트하는 규칙의 윈도 길이(application.yml의 window)
	 * @param needed 반복 호출을 마치는 데 넉넉히 필요한 시간
	 */
	public static void awaitRoom(Duration window, Duration needed) throws InterruptedException {
		long now = Clock.systemUTC().millis();
		long remaining = RateLimiter.Window.of(window, now).endMillis() - now;
		if (remaining < needed.toMillis()) {
			Thread.sleep(remaining + 200);
		}
	}
}

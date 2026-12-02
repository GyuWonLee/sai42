package a509.sai42.common.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;

import a509.sai42.common.exception.RateLimitExceededException;
import a509.sai42.common.ratelimit.RateLimiter.Rule;
import a509.sai42.common.ratelimit.RateLimiter.Window;
import a509.sai42.support.IntegrationTest;
import a509.sai42.support.MutableClock;

/**
 * 고정 윈도 호출 제한(ERD 11.6.1): 원자 카운트·최초 만료, 차원별 독립 카운트, Retry-After, 한국 시각 일 단위 윈도.
 */
@IntegrationTest
@Import(MutableClock.Config.class)
class RateLimiterTest {

	@Autowired
	RateLimiter rateLimiter;

	@Autowired
	StringRedisTemplate redis;

	@Autowired
	MutableClock clock;

	private String subject;

	@BeforeEach
	void setUp() {
		clock.reset();
		subject = UUID.randomUUID().toString().replace("-", "");
	}

	@Test
	void 한도까지는_통과하고_넘으면_429와_남은_시간을_준다() {
		Rule rule = new Rule("ip", subject, "test-action", 3, Duration.ofMinutes(1));
		for (int i = 0; i < 3; i++) {
			rateLimiter.check(List.of(rule));
		}

		assertThatThrownBy(() -> rateLimiter.check(List.of(rule)))
			.isInstanceOfSatisfying(RateLimitExceededException.class,
				e -> assertThat(e.retryAfterSeconds()).isBetween(1L, 60L));
	}

	@Test
	void 다음_윈도에서는_다시_센다() {
		Rule rule = new Rule("ip", subject, "test-action", 1, Duration.ofMinutes(1));
		rateLimiter.check(List.of(rule));
		assertThatThrownBy(() -> rateLimiter.check(List.of(rule))).isInstanceOf(RateLimitExceededException.class);

		clock.advance(Duration.ofMinutes(1));
		rateLimiter.check(List.of(rule));
	}

	@Test
	void 카운터_키에는_만료가_걸리고_식별자_외_원문은_없다() {
		rateLimiter.check(List.of(new Rule("ip", subject, "test-action", 5, Duration.ofMinutes(10))));

		Set<String> keys = redis.keys("sai42:test:v1:rl:{ip:" + subject + "}:test-action:600:*");
		assertThat(keys).hasSize(1);
		assertThat(redis.getExpire(keys.iterator().next())).isBetween(1L, 605L);
	}

	@Test
	void 차원마다_따로_세고_하나라도_넘으면_거절하되_다른_카운터는_되돌리지_않는다() {
		Rule tight = new Rule("email", subject, "test-action", 1, Duration.ofMinutes(1));
		Rule loose = new Rule("ip", subject, "test-action", 10, Duration.ofMinutes(1));
		rateLimiter.check(List.of(tight, loose));

		assertThatThrownBy(() -> rateLimiter.check(List.of(tight, loose)))
			.isInstanceOf(RateLimitExceededException.class);
		String looseKey = redis.keys("sai42:test:v1:rl:{ip:" + subject + "}:test-action:60:*").iterator().next();
		assertThat(redis.opsForValue().get(looseKey)).isEqualTo("2");
	}

	@Test
	void 일_단위_윈도는_한국_시각_자정에_바뀐다() {
		long beforeMidnightKst = Instant.parse("2026-10-29T14:59:59Z").toEpochMilli();
		long afterMidnightKst = Instant.parse("2026-10-29T15:00:00Z").toEpochMilli();

		Window before = Window.of(Duration.ofDays(1), beforeMidnightKst);
		Window after = Window.of(Duration.ofDays(1), afterMidnightKst);

		assertThat(after.id()).isEqualTo(before.id() + 1);
		assertThat(before.endMillis()).isEqualTo(afterMidnightKst);
		// 1시간 윈도는 UTC 정각 기준
		Window hour = Window.of(Duration.ofHours(1), Instant.parse("2026-10-29T14:30:00Z").toEpochMilli());
		assertThat(hour.endMillis()).isEqualTo(Instant.parse("2026-10-29T15:00:00Z").toEpochMilli());
	}
}

package a509.sai42.common.ratelimit;

import java.time.Clock;
import java.time.Duration;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.exception.RateLimitExceededException;
import a509.sai42.common.redis.RedisKeyspace;

/**
 * 고정 윈도 호출 제한(ERD 11.6). 키 `rl:{dimension:subjectFp}:{action}:{windowSeconds}:{windowId}`,
 * INCR와 최초 만료 설정을 Lua 한 번으로 실행한다(중간 장애로 무기한 키가 남지 않게).
 * <ul>
 *   <li>여러 차원은 각각 원자 카운트하고, 하나라도 넘으면 거절한다. 먼저 올린 카운터는 되돌리지 않는다(보수적 정책)</li>
 *   <li>일 단위 윈도는 한국 시각(UTC+9) 자정에 바뀐다</li>
 *   <li>넘으면 429 + Retry-After(윈도 끝까지 남은 초), Redis 장애는 503</li>
 * </ul>
 * subjectFp는 호출자가 목적별 HMAC으로 만든 값만 넘긴다(이메일·IP 등 원문 금지).
 */
@Component
public class RateLimiter {

	private static final Logger log = LoggerFactory.getLogger(RateLimiter.class);
	private static final long KST_OFFSET_MILLIS = Duration.ofHours(9).toMillis();
	private static final long DAY_MILLIS = Duration.ofDays(1).toMillis();
	private static final long EXPIRY_GRACE_MILLIS = 5_000;

	// KEYS[1] 카운터 / ARGV[1] 만료 시각(ms). 처음 만든 카운터에만 만료를 건다.
	private static final RedisScript<Long> INCREMENT = new DefaultRedisScript<>("""
		local count = redis.call('INCR', KEYS[1])
		if count == 1 then
		  redis.call('PEXPIREAT', KEYS[1], ARGV[1])
		end
		return count
		""", Long.class);

	private final StringRedisTemplate redis;
	private final RedisKeyspace keyspace;
	private final Clock clock;

	public RateLimiter(StringRedisTemplate redis, RedisKeyspace keyspace, Clock clock) {
		this.redis = redis;
		this.keyspace = keyspace;
		this.clock = clock;
	}

	/**
	 * 모든 차원을 센 뒤 하나라도 넘었으면 가장 긴 대기 시간으로 429를 던진다.
	 */
	public void check(List<Rule> rules) {
		long now = clock.millis();
		Duration retryAfter = null;
		for (Rule rule : rules) {
			Window window = Window.of(rule.window(), now);
			String key = keyspace.key("rl:{" + rule.dimension() + ":" + rule.subjectFp() + "}:" + rule.action() + ":"
				+ rule.window().toSeconds() + ":" + window.id());
			long count = increment(key, window.endMillis() + EXPIRY_GRACE_MILLIS);
			if (count > rule.max()) {
				Duration wait = Duration.ofMillis(window.endMillis() - now);
				retryAfter = retryAfter == null || wait.compareTo(retryAfter) > 0 ? wait : retryAfter;
			}
		}
		if (retryAfter != null) {
			throw new RateLimitExceededException(retryAfter);
		}
	}

	private long increment(String key, long expiresAtMillis) {
		try {
			Long count = redis.execute(INCREMENT, List.of(key), Long.toString(expiresAtMillis));
			return count == null ? 0 : count;
		} catch (DataAccessException e) {
			log.warn("호출 제한 저장소(Redis) 호출에 실패했습니다. cause={}", e.getClass().getSimpleName());
			throw new BusinessException(CommonErrorCode.TEMPORARILY_UNAVAILABLE);
		}
	}

	/**
	 * @param dimension `email`, `ip`, `user`, `business`, `challenge` 등(ERD 11.6.1)
	 * @param subjectFp 목적별 HMAC 식별자(원문 금지)
	 * @param action    `email-send`, `login-attempt` 등
	 */
	public record Rule(String dimension, String subjectFp, String action, int max, Duration window) {

		public Rule {
			if (max < 1 || window == null || window.toMillis() < 1000) {
				throw new IllegalArgumentException("호출 제한은 1회 이상, 1초 이상 윈도여야 합니다.");
			}
		}
	}

	/**
	 * 고정 윈도. 하루의 배수인 윈도는 한국 시각 자정 기준으로 나눈다.
	 */
	record Window(long id, long endMillis) {

		static Window of(Duration length, long nowMillis) {
			long size = length.toMillis();
			long offset = size % DAY_MILLIS == 0 ? KST_OFFSET_MILLIS : 0;
			long id = Math.floorDiv(nowMillis + offset, size);
			return new Window(id, (id + 1) * size - offset);
		}
	}
}

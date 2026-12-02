package a509.sai42.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

/**
 * 통합 테스트가 Testcontainers Redis에 연결되고 Lua 스크립트를 실행할 수 있는지 확인한다.
 */
@IntegrationTest
class RedisContainerTest {

	@Autowired
	StringRedisTemplate redis;

	@Test
	void 테스트_Redis에_읽고_쓰고_Lua를_실행할_수_있다() {
		String key = "sai42:test:v1:" + UUID.randomUUID();
		redis.opsForValue().set(key, "1");

		Long incremented = redis.execute(new DefaultRedisScript<>("return redis.call('INCR', KEYS[1])", Long.class),
			List.of(key));

		assertThat(incremented).isEqualTo(2L);
		redis.delete(key);
	}
}

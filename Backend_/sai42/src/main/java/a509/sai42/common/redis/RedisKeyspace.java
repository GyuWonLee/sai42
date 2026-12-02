package a509.sai42.common.redis;

import java.util.Locale;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Redis 키 공통 접두어 `sai42:{env}:v1:`(ERD 11.3.1). env는 실행 프로필(local·test·dev·prod)이라
 * 같은 Redis를 여러 환경이 함께 써도 키가 섞이지 않는다.
 */
@Component
public class RedisKeyspace {

	static final String SCHEMA_VERSION = "v1";

	private final String prefix;

	public RedisKeyspace(Environment environment) {
		String[] profiles = environment.getActiveProfiles();
		String env = profiles.length == 0 ? "default" : profiles[0].toLowerCase(Locale.ROOT);
		if (!env.matches("^[a-z0-9-]{1,32}$")) {
			throw new IllegalStateException("Redis 키 env로 쓸 수 없는 프로필 이름입니다: " + env);
		}
		this.prefix = "sai42:" + env + ":" + SCHEMA_VERSION + ":";
	}

	/**
	 * @param domainPath `auth:...`, `rl:...`처럼 도메인부터 시작하는 나머지 경로
	 */
	public String key(String domainPath) {
		return prefix + domainPath;
	}
}

package a509.sai42.support;

import org.springframework.boot.data.redis.autoconfigure.DataRedisConnectionDetails;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * 시험용 PostgreSQL·Redis. 시험 실행(JVM) 한 번에 컨테이너를 한 번만 띄워 모든 Spring 컨텍스트가 함께 쓴다.
 * <ul>
 *   <li>예전처럼 컨테이너를 빈으로 두면 컨텍스트마다 새 컨테이너를 띄우고 Flyway 마이그레이션을 처음부터 다시 적용해
 *       컨텍스트 한 번에 8~13초가 들었다. 지금은 두 번째 컨텍스트부터 이미 적용된 스키마를 그대로 쓴다</li>
 *   <li>연결 정보는 빈으로 직접 주고, 컨테이너 빈은 컨텍스트가 닫혀도 멈추지 않게 둔다(아래 postgresContainer)</li>
 *   <li>컨테이너 정리는 Testcontainers(Ryuk)가 시험 실행이 끝날 때 한다</li>
 * </ul>
 * 여러 컨텍스트가 같은 DB를 쓰므로 시험은 표 전체가 아니라 자기가 만든 데이터만 봐야 한다.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

	// 버전이 확정되기 전까지 PostgreSQL 16을 쓴다.
	// 모든 Spring 컨텍스트가 이 DB 하나를 함께 쓰고 컨텍스트마다 연결 풀을 따로 잡는다. 보관된 컨텍스트(기본 32개)가 연결을
	// 10개씩 쥐면 기본 한도(100)를 넘어 "too many clients already"로 컨텍스트가 뜨지 못한다(2026-11-12).
	// 쓰지 않는 풀이 연결을 놓게 하는 설정은 application-test.yml(hikari minimum-idle 0·idle-timeout 10s)이고, 여기 한도는 안전장치다.
	private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
		DockerImageName.parse("postgres:16-alpine")).withCommand("postgres", "-c", "max_connections=200");

	// 이메일 인증·로그인 세션은 Redis Lua로 원자 처리하므로 실제 Redis로 검증한다(Redis 7).
	private static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
		.withExposedPorts(6379);

	static {
		POSTGRES.start();
		REDIS.start();
	}

	/**
	 * 컨테이너가 필요한 시험(예: `analysis` 원장 접속 주소를 만드는 시험)을 위해 컨테이너도 빈으로 준다. 컨텍스트가 닫힐 때 멈추지 않게
	 * 종료 메서드를 아무 일도 하지 않는 getContainerId로 둔다(Spring Boot는 종료 메서드가 지정된 컨테이너 빈은 직접 닫지 않고
	 * 그 메서드만 부른다. 지정하지 않거나 빈 문자열이면 close로 멈춘다).
	 */
	@Bean(destroyMethod = "getContainerId")
	PostgreSQLContainer postgresContainer() {
		return POSTGRES;
	}

	@Bean(destroyMethod = "getContainerId")
	GenericContainer<?> redisContainer() {
		return REDIS;
	}

	@Bean
	JdbcConnectionDetails jdbcConnectionDetails() {
		return new JdbcConnectionDetails() {

			@Override
			public String getUsername() {
				return POSTGRES.getUsername();
			}

			@Override
			public String getPassword() {
				return POSTGRES.getPassword();
			}

			@Override
			public String getJdbcUrl() {
				return POSTGRES.getJdbcUrl();
			}
		};
	}

	@Bean
	DataRedisConnectionDetails dataRedisConnectionDetails() {
		return new DataRedisConnectionDetails() {

			@Override
			public Standalone getStandalone() {
				return Standalone.of(REDIS.getHost(), REDIS.getMappedPort(6379));
			}
		};
	}
}

package a509.sai42.auth.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.env.MockEnvironment;

import a509.sai42.auth.AuthProperties;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.redis.RedisKeyspace;

/**
 * Redis에 연결할 수 없으면 세션을 만들지 않고 503 TEMPORARILY_UNAVAILABLE로 응답한다(ERD 11.5.4: 저장 실패 시 토큰 미발급).
 */
class LoginSessionStoreUnavailableTest {

	private LettuceConnectionFactory connectionFactory;
	private LoginSessionStore store;
	private AuthProperties properties;

	@BeforeEach
	void setUp() {
		// 아무것도 듣지 않는 포트
		connectionFactory = new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", 1),
			LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(1)).build());
		connectionFactory.afterPropertiesSet();
		properties = new AuthProperties(
			new AuthProperties.EmailVerification("0123456789-0123456789-0123456789", Duration.ofMinutes(5),
				Duration.ofSeconds(60), Duration.ofMinutes(30), Duration.ofMinutes(10), 5, false, "sample-9a53795c@example.invalid"),
			new AuthProperties.Session("g1", Duration.ofDays(14), 5, false, "/api/v1/auth", "Lax", Duration.ofSeconds(20)));
		store = new LoginSessionStore(new StringRedisTemplate(connectionFactory),
			new RedisKeyspace(new MockEnvironment().withProperty("spring.profiles.active", "test")), properties,
			Clock.systemUTC());
	}

	@AfterEach
	void tearDown() {
		connectionFactory.destroy();
	}

	@Test
	void Redis_장애면_세션을_만들거나_회전하지_않고_503이다() {
		assertThatThrownBy(() -> store.create(UUID.randomUUID()))
			.isInstanceOfSatisfying(BusinessException.class,
				e -> assertThat(e.getErrorCode()).isEqualTo(CommonErrorCode.TEMPORARILY_UNAVAILABLE));
		assertThatThrownBy(() -> store.rotate(RefreshToken.issue(UUID.randomUUID())))
			.isInstanceOfSatisfying(BusinessException.class,
				e -> assertThat(e.getErrorCode()).isEqualTo(CommonErrorCode.TEMPORARILY_UNAVAILABLE));
	}

	@Test
	void Redis_장애여도_로그인_전_이전_세션_정리는_로그인을_막지_않는다() {
		// 정리만 부르므로 토큰 발급·사용자 조회 의존은 쓰지 않는다
		SessionTokenService tokens = new SessionTokenService(store, null, null, properties);

		assertThatCode(() -> tokens.revokePrevious(UUID.randomUUID(), RefreshToken.issue(UUID.randomUUID()).value()))
			.doesNotThrowAnyException();
	}
}

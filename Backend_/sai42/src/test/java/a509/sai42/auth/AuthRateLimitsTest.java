package a509.sai42.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import a509.sai42.common.ratelimit.RateLimiter;

/**
 * 호출 제한 식별자: EMAIL_VERIFICATION_SECRET에서 차원별로 파생한 HMAC(A안). 원문을 키에 넣지 않는다.
 */
class AuthRateLimitsTest {

	private static final String SECRET = "0123456789-0123456789-0123456789";

	private final AuthRateLimits limits = limits(SECRET);

	@Test
	void 같은_값은_같은_식별자이고_원문을_담지_않는다() {
		String fp = limits.fingerprint("email", "sample-7aa4b3db@example.invalid");

		assertThat(fp).hasSize(32).matches("^[0-9a-f]+$").doesNotContain("sai42");
		assertThat(limits.fingerprint("email", "sample-7aa4b3db@example.invalid")).isEqualTo(fp);
	}

	@Test
	void 차원이_다르면_같은_값이어도_식별자가_다르다() {
		assertThat(limits.fingerprint("email", "1234567890")).isNotEqualTo(limits.fingerprint("business", "1234567890"));
	}

	@Test
	void 비밀값이_바뀌면_식별자도_바뀐다() {
		assertThat(limits("another-secret-0123456789-0123456789").fingerprint("ip", "203.0.113.7"))
			.isNotEqualTo(limits.fingerprint("ip", "203.0.113.7"));
	}

	private static AuthRateLimits limits(String secret) {
		AuthRateLimitProperties.Limit limit = new AuthRateLimitProperties.Limit(1, Duration.ofMinutes(1));
		AuthRateLimitProperties properties = new AuthRateLimitProperties(limit, limit, limit, limit, limit, limit,
			limit, limit, limit, limit);
		AuthProperties auth = new AuthProperties(
			new AuthProperties.EmailVerification(secret, Duration.ofMinutes(5), Duration.ofSeconds(60),
				Duration.ofMinutes(30), Duration.ofMinutes(10), 5, false, "sample-9a53795c@example.invalid"),
			new AuthProperties.Session("g1", Duration.ofDays(14), 5, false, "/api/v1/auth", "Lax", Duration.ofSeconds(20)));
		return new AuthRateLimits(mock(RateLimiter.class), properties, auth);
	}
}

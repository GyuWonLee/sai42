package a509.sai42.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import a509.sai42.auth.AuthProperties.EmailVerification;
import a509.sai42.auth.AuthProperties.Session;
import a509.sai42.auth.AuthRateLimitProperties.Limit;
import a509.sai42.support.IntegrationTest;

/**
 * application.yml 기본값이 명세(API 6.1·6.21, ERD 11.4·11.5·11.6)와 같은지 확인한다.
 */
@IntegrationTest
class AuthPropertiesDefaultsTest {

	@Autowired
	AuthProperties properties;

	@Autowired
	AuthRateLimitProperties rateLimits;

	@Test
	void 기본값은_명세와_같다() {
		EmailVerification email = properties.emailVerification();
		assertThat(email.codeTtl()).isEqualTo(Duration.ofMinutes(5));
		assertThat(email.resendCooldown()).isEqualTo(Duration.ofSeconds(60));
		assertThat(email.challengeTtl()).isEqualTo(Duration.ofMinutes(30));
		assertThat(email.proofTtl()).isEqualTo(Duration.ofMinutes(10));
		assertThat(email.maxFailures()).isEqualTo(5);

		Session session = properties.session();
		assertThat(session.absoluteTtl()).isEqualTo(Duration.ofDays(14));
		assertThat(session.maxSessions()).isEqualTo(5);
		assertThat(session.cookiePath()).isEqualTo("/api/v1/auth");
		assertThat(session.cookieSameSite()).isEqualTo("Lax");
		assertThat(session.generation()).isEqualTo("g1");
	}

	@Test
	void 호출_제한_기본값은_ERD_11_6_2와_같다() {
		assertThat(rateLimits.emailSendPerEmail()).isEqualTo(new Limit(10, Duration.ofDays(1)));
		assertThat(rateLimits.emailSendPerIp()).isEqualTo(new Limit(30, Duration.ofHours(1)));
		assertThat(rateLimits.emailVerifyPerEmail()).isEqualTo(new Limit(20, Duration.ofMinutes(10)));
		assertThat(rateLimits.emailVerifyPerIp()).isEqualTo(new Limit(100, Duration.ofMinutes(10)));
		assertThat(rateLimits.loginPerAccount()).isEqualTo(new Limit(10, Duration.ofMinutes(15)));
		assertThat(rateLimits.loginPerIp()).isEqualTo(new Limit(100, Duration.ofMinutes(15)));
		assertThat(rateLimits.companyLookupPerChallenge()).isEqualTo(new Limit(10, Duration.ofMinutes(1)));
		assertThat(rateLimits.companyLookupPerIp()).isEqualTo(new Limit(60, Duration.ofMinutes(1)));
		assertThat(rateLimits.companyLookupPerBusiness()).isEqualTo(new Limit(20, Duration.ofMinutes(1)));
	}
}

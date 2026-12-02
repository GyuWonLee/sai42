package a509.sai42.auth.verification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mock.env.MockEnvironment;

import a509.sai42.auth.AuthProperties;
import a509.sai42.auth.verification.VerificationCodeSender.VerificationMailException;

class VerificationMailConfigTest {

	private static final String SECRET = "0123456789-0123456789-0123456789";

	private final VerificationMailConfig config = new VerificationMailConfig();

	@Test
	void dev_prod_프로필에서_devCode_노출을_켜면_기동을_막는다() {
		for (String profile : new String[] {"dev", "prod"}) {
			MockEnvironment environment = new MockEnvironment();
			environment.setActiveProfiles(profile);

			assertThatThrownBy(() -> config.verificationCodeSender(properties(true), environment, noMailSender()))
				.as(profile).hasMessageContaining("expose-dev-code");
		}
	}

	@Test
	void local에서는_코드를_응답에_담고_보내지_않는다() {
		MockEnvironment environment = new MockEnvironment();
		environment.setActiveProfiles("local");

		VerificationCodeSender sender = config.verificationCodeSender(properties(true), environment, noMailSender());

		assertThat(sender.exposesCode()).isTrue();
	}

	@Test
	void 메일_설정이_없으면_발송할_때_실패한다() {
		VerificationCodeSender sender = config.verificationCodeSender(properties(false), new MockEnvironment(),
			noMailSender());

		assertThat(sender.exposesCode()).isFalse();
		assertThatThrownBy(() -> sender.send(ChallengePurpose.SIGNUP, "sample-582bc0b9@example.invalid", "123456", Instant.now()))
			.isInstanceOf(VerificationMailException.class);
	}

	private static ObjectProvider<JavaMailSender> noMailSender() {
		return new StaticListableBeanFactory().getBeanProvider(JavaMailSender.class);
	}

	private static AuthProperties properties(boolean exposeDevCode) {
		return new AuthProperties(
			new AuthProperties.EmailVerification(SECRET, Duration.ofMinutes(5), Duration.ofSeconds(60),
				Duration.ofMinutes(30), Duration.ofMinutes(10), 5, exposeDevCode, "sample-9a53795c@example.invalid"),
			new AuthProperties.Session("g1", Duration.ofDays(14), 5, true, "/api/v1/auth", "Lax", Duration.ofSeconds(20)));
	}
}

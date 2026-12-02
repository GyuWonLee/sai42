package a509.sai42.auth.verification;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;

import a509.sai42.auth.AuthProperties;

/**
 * 인증 코드 전달 방식을 고른다.
 * <ul>
 *   <li>expose-dev-code=true(local·test): 보내지 않고 발급 응답에 코드를 담는다. dev·prod 프로필이면 기동을 막는다</li>
 *   <li>메일 설정(MAIL_HOST)이 있으면 SMTP로 보낸다(타임아웃 5초, application.yml)</li>
 *   <li>둘 다 아니면 발송을 시도할 때 실패한다(발급 502)</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
class VerificationMailConfig {

	private static final Logger log = LoggerFactory.getLogger(VerificationMailConfig.class);
	private static final Set<String> DEPLOYED_PROFILES = Set.of("dev", "prod");
	private static final DateTimeFormatter EXPIRY_FORMAT = DateTimeFormatter.ofPattern("HH:mm")
		.withZone(ZoneId.of("Asia/Seoul"));

	@Bean
	VerificationCodeSender verificationCodeSender(AuthProperties properties, Environment environment,
		ObjectProvider<JavaMailSender> mailSender) {
		AuthProperties.EmailVerification config = properties.emailVerification();
		if (config.exposeDevCode()) {
			if (Arrays.stream(environment.getActiveProfiles()).anyMatch(DEPLOYED_PROFILES::contains)) {
				throw new IllegalStateException(
					"sai42.auth.email-verification.expose-dev-code는 dev·prod 프로필에서 켤 수 없습니다.");
			}
			return new DevCodeSender();
		}
		JavaMailSender sender = mailSender.getIfAvailable();
		if (sender == null) {
			log.warn("메일 설정(MAIL_HOST)이 없어 가입 인증 코드를 보낼 수 없습니다. 발급 요청은 502로 응답합니다.");
			return new UnavailableSender();
		}
		return new SmtpSender(sender, config.mailFrom());
	}

	static final class DevCodeSender implements VerificationCodeSender {

		@Override
		public void send(ChallengePurpose purpose, String email, String code, Instant codeExpiresAt) {
			// 실제로 보내지 않는다. 코드는 발급 응답의 devCode로만 전달하고 로그에 남기지 않는다.
		}

		@Override
		public void sendAlreadyRegistered(String email) {
			// 실제로 보내지 않는다
		}

		@Override
		public boolean exposesCode() {
			return true;
		}
	}

	static final class UnavailableSender implements VerificationCodeSender {

		@Override
		public void send(ChallengePurpose purpose, String email, String code, Instant codeExpiresAt) {
			throw new VerificationMailException("메일 발송 설정이 없습니다.", null);
		}

		@Override
		public void sendAlreadyRegistered(String email) {
			throw new VerificationMailException("메일 발송 설정이 없습니다.", null);
		}
	}

	static final class SmtpSender implements VerificationCodeSender {

		private final JavaMailSender mailSender;
		private final String from;

		SmtpSender(JavaMailSender mailSender, String from) {
			this.mailSender = mailSender;
			this.from = from;
		}

		@Override
		public void send(ChallengePurpose purpose, String email, String code, Instant codeExpiresAt) {
			String expiry = EXPIRY_FORMAT.format(codeExpiresAt);
			SimpleMailMessage message = new SimpleMailMessage();
			message.setFrom(from);
			message.setTo(email);
			switch (purpose) {
				case SIGNUP -> {
					message.setSubject("[사이42] 가입 인증 코드");
					message.setText("""
						사이42 가입 인증 코드입니다.

						인증 코드: %s
						유효 시간: %s까지(5분)

						본인이 요청하지 않았다면 이 메일을 무시해 주세요.
						""".formatted(code, expiry));
				}
				case PASSWORD_RESET -> {
					message.setSubject("[사이42] 비밀번호 재설정 코드");
					message.setText("""
						사이42 비밀번호 재설정 코드입니다.

						인증 코드: %s
						유효 시간: %s까지(5분)

						본인이 요청하지 않았다면 이 메일을 무시해 주세요. 비밀번호는 바뀌지 않습니다.
						""".formatted(code, expiry));
				}
			}
			deliver(message);
		}

		@Override
		public void sendAlreadyRegistered(String email) {
			SimpleMailMessage message = new SimpleMailMessage();
			message.setFrom(from);
			message.setTo(email);
			message.setSubject("[사이42] 이미 가입된 이메일입니다");
			message.setText("""
				이 이메일로 사이42 가입 인증을 요청하셨지만, 이미 가입된 이메일입니다.

				이 이메일로 로그인해 주세요. 비밀번호를 잊었다면 로그인 화면의 비밀번호 재설정을 이용해 주세요.

				본인이 요청하지 않았다면 이 메일을 무시해 주세요. 계정에는 아무 변화가 없습니다.
				""");
			deliver(message);
		}

		private void deliver(SimpleMailMessage message) {
			try {
				mailSender.send(message);
			} catch (MailException e) {
				throw new VerificationMailException("인증 메일 발송에 실패했습니다.", e);
			}
		}
	}
}

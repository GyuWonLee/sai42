package a509.sai42.auth.verification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.MailSendException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import a509.sai42.auth.verification.EmailVerificationService.IssuedCode;
import a509.sai42.auth.verification.VerificationCodeSender.VerificationMailException;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 메일 발송 실패 시 저장한 코드를 무효화하고 502로 응답한다(ERD 11.4.2-3: 저장 후 발송, 실패하면 현재 코드만 무효화).
 */
@IntegrationTest
class EmailVerificationMailFailureTest {

	@MockitoBean
	VerificationCodeSender sender;

	@Autowired
	EmailVerificationService service;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	PasswordResetService passwordResets;

	@Autowired
	UserRepository users;

	@Test
	void 발송에_실패하면_코드를_무효화하고_502로_응답한다() {
		doThrow(new VerificationMailException("발송 실패", new MailSendException("smtp down")))
			.when(sender).send(any(ChallengePurpose.class), anyString(), anyString(), any(Instant.class));
		String email = "user-" + UUID.randomUUID() + "@sai42.kr";

		assertThatThrownBy(() -> service.issue(email))
			.isInstanceOfSatisfying(BusinessException.class,
				e -> assertThat(e.getErrorCode()).isEqualTo(CommonErrorCode.EXTERNAL_API_UNAVAILABLE));

		String emailFp = jdbc.queryForObject("""
				SELECT email_fp FROM email_verification_challenges ORDER BY created_at DESC LIMIT 1
				""", String.class);
		// ERD 151: ISSUED는 다이제스트를 유지하고 만료 시각을 당겨 코드를 쓸 수 없게 한다
		// 만료 시각은 앱 시계로 당기므로 DB 시계(CURRENT_TIMESTAMP)가 아니라 앱 시각과 비교한다
		assertThat(jdbc.queryForObject("""
				SELECT code_expires_at <= ? FROM email_verification_challenges WHERE email_fp = ?
				""", Boolean.class, Timestamp.from(Instant.now()), emailFp)).isTrue();
	}

	@Test
	void 이미_가입된_이메일은_안내_메일을_보내고_메일이_실패하면_새_가입과_같이_502다() {
		String email = "member-" + UUID.randomUUID() + "@sai42.kr";
		users.save(User.signUp(email, "홍길동", "{bcrypt}not-used", Instant.now()));

		service.issue(email);
		verify(sender).sendAlreadyRegistered(email);
		verify(sender, never()).send(any(ChallengePurpose.class), anyString(), anyString(), any(Instant.class));

		String other = "member-" + UUID.randomUUID() + "@sai42.kr";
		users.save(User.signUp(other, "홍길동", "{bcrypt}not-used", Instant.now()));
		doThrow(new VerificationMailException("발송 실패", new MailSendException("smtp down")))
			.when(sender).sendAlreadyRegistered(anyString());
		assertThatThrownBy(() -> service.issue(other))
			.isInstanceOfSatisfying(BusinessException.class,
				e -> assertThat(e.getErrorCode()).isEqualTo(CommonErrorCode.EXTERNAL_API_UNAVAILABLE));
	}

	@Test
	void 비밀번호_재설정_메일_발송이_실패해도_없는_계정과_같은_응답이고_코드는_무효화된다() {
		doThrow(new VerificationMailException("발송 실패", new MailSendException("smtp down")))
			.when(sender).send(any(ChallengePurpose.class), anyString(), anyString(), any(Instant.class));
		String email = "reset-" + UUID.randomUUID() + "@sai42.kr";
		users.save(User.signUp(email, "홍길동", "{bcrypt}not-used", Instant.now()));

		IssuedCode failed = passwordResets.request(email);
		IssuedCode nobody = passwordResets.request("nobody-" + UUID.randomUUID() + "@sai42.kr");

		// 시험 설정은 메일을 요청 스레드에서 보내지만(async-mail=false) 실패를 응답에 드러내지 않는다
		assertThat(failed.challengeId()).isNotNull();
		// 가짜 메일 부품은 코드를 응답에 싣지 않아 두 응답 모두 devCode가 없다(같은 모양)
		assertThat(failed.devCode()).isNull();
		assertThat(nobody.devCode()).isNull();
		assertThat(failed.codeExpiresAt()).isBeforeOrEqualTo(nobody.codeExpiresAt());
		assertThat(jdbc.queryForObject("SELECT code_expires_at <= ? FROM email_verification_challenges WHERE id = ?",
			Boolean.class, Timestamp.from(Instant.now()), failed.challengeId())).as("보내지 못한 코드는 쓸 수 없다").isTrue();
	}
}

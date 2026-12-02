package a509.sai42.auth.verification;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.auth.AuthErrorCode;
import a509.sai42.auth.EmailAddresses;
import a509.sai42.auth.session.LoginSessionStore;
import a509.sai42.auth.signup.PasswordPolicy;
import a509.sai42.auth.verification.EmailVerificationService.IssuedCode;
import a509.sai42.auth.verification.EmailVerificationService.ResetCodeCheck;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 로그인 전 비밀번호 재설정(API 명세 6.19B). 코드 발급·재발송·확인은 가입 이메일 인증과 같은 151 challenge를 용도만 바꿔 쓴다.
 * <ul>
 *   <li>가입 여부가 드러나지 않게 활성 계정에만 메일을 보내고, 없는·탈퇴·정지 계정도 같은 응답을 준다</li>
 *   <li>새 비밀번호 정책은 코드 확인 전에 검사한다(정책 위반은 코드 시도로 세지 않음)</li>
 *   <li>코드 확인·소비와 비밀번호 저장은 한 트랜잭션이다. 틀린 코드는 실패 횟수를 커밋한 뒤 오류를 던진다</li>
 *   <li>바꾼 뒤 모든 로그인 세션을 끊는다(실패는 경고 로그만, 비밀번호는 이미 바뀜)</li>
 * </ul>
 */
@Service
public class PasswordResetService {

	private static final Logger log = LoggerFactory.getLogger(PasswordResetService.class);

	private final EmailVerificationService verifications;
	private final UserRepository users;
	private final PasswordEncoder passwordEncoder;
	private final LoginSessionStore sessions;
	private final TransactionTemplate transactionTemplate;

	PasswordResetService(EmailVerificationService verifications, UserRepository users, PasswordEncoder passwordEncoder,
		LoginSessionStore sessions, TransactionTemplate transactionTemplate) {
		this.verifications = verifications;
		this.users = users;
		this.passwordEncoder = passwordEncoder;
		this.sessions = sessions;
		this.transactionTemplate = transactionTemplate;
	}

	public IssuedCode request(String email) {
		return verifications.issuePasswordReset(email, hasActiveAccount(email));
	}

	public IssuedCode resend(UUID challengeId, String email) {
		return verifications.resendPasswordReset(challengeId, email, hasActiveAccount(email));
	}

	/**
	 * @throws BusinessException 정책 위반(PASSWORD_POLICY_VIOLATION), 틀린 코드(CODE_INVALID), 잠김(LOCKED),
	 *                           만료·없음·계정 없음(EXPIRED)
	 */
	public void complete(UUID challengeId, String email, String code, String newPassword) {
		PasswordPolicy.validate(newPassword);
		// BCrypt는 느려서 잠금을 잡기 전에 만든다
		String newHash = passwordEncoder.encode(newPassword);
		// 실패도 커밋해야 하는 결과(틀린 코드의 실패 횟수, 계정이 사라진 코드의 소비)는 예외 대신 결과로 받는다
		Outcome outcome = transactionTemplate.execute(status -> {
			ResetCodeCheck check = verifications.consumePasswordResetCode(challengeId, email, code);
			if (check != ResetCodeCheck.MATCHED) {
				return Outcome.failed(check.errorCode());
			}
			// 코드를 받은 뒤 탈퇴·정지됐거나 보낼 계정이 없던 challenge면 코드는 소비한 채로 끝낸다
			return users.findNotWithdrawnByEmail(EmailAddresses.normalize(email)).map(User::getId)
				.flatMap(users::findByIdForUpdate).filter(User::isActive)
				.map(user -> {
					user.changePassword(newHash);
					return Outcome.changed(user.getId());
				})
				.orElseGet(() -> Outcome.failed(AuthErrorCode.EMAIL_VERIFICATION_EXPIRED));
		});
		if (outcome.error() != null) {
			throw new BusinessException(outcome.error());
		}
		log.info("비밀번호 재설정 완료 userId={}", outcome.userId());
		try {
			sessions.revokeAll(outcome.userId());
		} catch (RuntimeException e) {
			log.warn("비밀번호 재설정 뒤 세션 폐기 실패 cause={}", e.getClass().getSimpleName());
		}
	}

	private boolean hasActiveAccount(String email) {
		return users.findNotWithdrawnByEmail(EmailAddresses.normalize(email)).filter(User::isActive).isPresent();
	}

	/** 바꿨으면 userId, 아니면 던질 error 하나만 있다. */
	private record Outcome(UUID userId, AuthErrorCode error) {

		static Outcome failed(AuthErrorCode error) {
			return new Outcome(null, error);
		}

		static Outcome changed(UUID userId) {
			return new Outcome(userId, null);
		}
	}
}

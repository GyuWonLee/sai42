package a509.sai42.auth.verification;

import java.time.Instant;

/**
 * 인증 코드 전달(가입 인증·비밀번호 재설정). 메일 서비스가 정해지지 않아 구현을 설정으로 고른다(VerificationMailConfig).
 */
public interface VerificationCodeSender {

	/**
	 * @throws VerificationMailException 발송 실패(호출자는 해당 코드를 무효화하고 502로 응답)
	 */
	void send(ChallengePurpose purpose, String email, String code, Instant codeExpiresAt);

	/**
	 * 가입 인증을 요청했는데 이미 가입된 이메일: 코드 대신 "이미 가입됨, 비밀번호를 잊었다면 비밀번호 재설정" 안내(API 6.1).
	 * 실패는 send와 같다.
	 */
	void sendAlreadyRegistered(String email);

	/**
	 * 발급 응답에 코드를 담는지(local·test 전용). true인 구현은 실제로 보내지 않는다.
	 */
	default boolean exposesCode() {
		return false;
	}

	class VerificationMailException extends RuntimeException {

		public VerificationMailException(String message, Throwable cause) {
			super(message, cause);
		}
	}
}

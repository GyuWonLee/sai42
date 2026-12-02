package a509.sai42.auth;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

import a509.sai42.common.config.SecretValues;

/**
 * 가입 이메일 인증·로그인 세션 설정(API 명세 6.1·6.21, ERD 11.4·11.5). 비밀값이 없거나 짧으면 기동을 막는다.
 */
@ConfigurationProperties(prefix = "sai42.auth")
public record AuthProperties(EmailVerification emailVerification, Session session) {

	public AuthProperties {
		if (emailVerification == null || session == null) {
			throw new IllegalStateException("sai42.auth.email-verification과 sai42.auth.session 설정이 필요합니다.");
		}
	}

	/**
	 * @param secret         인증 코드·이메일·proof HMAC 키(EMAIL_VERIFICATION_SECRET)
	 * @param codeTtl        코드 유효기간(5분)
	 * @param resendCooldown 재발송 간격(60초)
	 * @param challengeTtl   인증 요청 절대 수명(최초 생성 후 30분)
	 * @param proofTtl       인증 완료 증명 유효기간(10분)
	 * @param maxFailures    이 횟수째 실패에서 잠금. DB CHECK(ERD 151 failure_count = 5 ⇔ LOCKED)와 같아야 해서 5만 허용
	 * @param exposeDevCode  메일 대신 발급 응답에 코드를 담음(local·test 전용, dev·prod에서 켜면 기동 실패)
	 * @param mailFrom       인증 메일 발신 주소
	 */
	public record EmailVerification(String secret, Duration codeTtl, Duration resendCooldown, Duration challengeTtl,
									Duration proofTtl, int maxFailures, boolean exposeDevCode,
									String mailFrom) {

		public EmailVerification {
			requireSecret(secret, "EMAIL_VERIFICATION_SECRET");
			requirePositive(codeTtl, "sai42.auth.email-verification.code-ttl");
			requirePositive(resendCooldown, "sai42.auth.email-verification.resend-cooldown");
			requirePositive(challengeTtl, "sai42.auth.email-verification.challenge-ttl");
			requirePositive(proofTtl, "sai42.auth.email-verification.proof-ttl");
			if (maxFailures != 5) {
				throw new IllegalStateException("sai42.auth.email-verification.max-failures는 5여야 합니다(ERD 151 잠금 기준).");
			}
			if (mailFrom == null || !mailFrom.contains("@")) {
				throw new IllegalStateException("sai42.auth.email-verification.mail-from은 이메일 주소여야 합니다.");
			}
		}
	}

	/**
	 * refresh 토큰은 256bit 난수의 SHA-256만 Redis에 저장한다(ERD 11.5.1). 회전한 다음 토큰은 EMAIL_VERIFICATION_SECRET에서
	 * 파생한 회전 키로 직전 토큰에서 계산하므로 별도 비밀값을 두지 않는다(유예 안 같은 토큰 재발급).
	 *
	 * @param generation        세션 세대. 올리면 이전 세대 세션이 모두 무효가 된다(AUTH_SESSION_GENERATION)
	 * @param absoluteTtl       세션 절대 수명(14일, 회전해도 연장하지 않음)
	 * @param maxSessions       계정당 동시 세션 수(5). 초과 시 가장 오래된 세션을 폐기한다
	 * @param cookieSecure      refresh 쿠키 Secure 속성(local만 false)
	 * @param cookiePath        refresh 쿠키 Path
	 * @param cookieSameSite    refresh 쿠키 SameSite
	 * @param refreshReuseGrace 회전 직후 직전 refresh를 재사용으로 보지 않고 같은 다음 토큰을 다시 주는 시간(20초, 1분 이하)
	 */
	public record Session(String generation, Duration absoluteTtl, int maxSessions, boolean cookieSecure,
						  String cookiePath, String cookieSameSite, Duration refreshReuseGrace) {

		public Session {
			requirePositive(refreshReuseGrace, "sai42.auth.session.refresh-reuse-grace");
			if (refreshReuseGrace.compareTo(Duration.ofMinutes(1)) > 0) {
				throw new IllegalStateException("sai42.auth.session.refresh-reuse-grace는 1분 이하여야 합니다.");
			}
			if (generation == null || generation.isBlank() || !generation.matches("^[A-Za-z0-9_-]{1,32}$")) {
				throw new IllegalStateException("sai42.auth.session.generation은 영문·숫자·_·- 1~32자여야 합니다.");
			}
			requirePositive(absoluteTtl, "sai42.auth.session.absolute-ttl");
			if (maxSessions < 1) {
				throw new IllegalStateException("sai42.auth.session.max-sessions는 1 이상이어야 합니다.");
			}
			if (cookiePath == null || !cookiePath.startsWith("/")) {
				throw new IllegalStateException("sai42.auth.session.cookie-path는 /로 시작해야 합니다.");
			}
			if (!"Lax".equals(cookieSameSite) && !"Strict".equals(cookieSameSite) && !"None".equals(cookieSameSite)) {
				throw new IllegalStateException("sai42.auth.session.cookie-same-site는 Lax·Strict·None 중 하나입니다.");
			}
			if ("None".equals(cookieSameSite) && !cookieSecure) {
				throw new IllegalStateException("SameSite=None 쿠키는 Secure여야 합니다.");
			}
		}
	}

	private static void requireSecret(String secret, String name) {
		SecretValues.require(secret, name);
	}

	private static void requirePositive(Duration duration, String name) {
		if (duration == null || duration.isNegative() || duration.isZero()) {
			throw new IllegalStateException(name + "은 0보다 커야 합니다.");
		}
	}
}

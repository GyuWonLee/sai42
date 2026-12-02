package a509.sai42.auth;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.stereotype.Component;

import a509.sai42.auth.AuthRateLimitProperties.Limit;
import a509.sai42.common.ratelimit.RateLimiter;
import a509.sai42.common.ratelimit.RateLimiter.Rule;

/**
 * 인증 관련 호출 제한 적용(ERD 11.6.2, API 6.1·6.2·6.21).
 *
 * <p>Redis 키에 넣는 식별자는 목적(차원)별 HMAC이다. 키는 EMAIL_VERIFICATION_SECRET에서 차원마다 하위 키를 파생해 쓴다.
 * 별도 비밀값(RATE_LIMIT_SECRET)으로 바꿀 때는 이 클래스의 키 선택만 고치면 된다.
 * 키가 바뀌면 진행 중인 제한 카운터가 한 번 초기화될 뿐 데이터 작업은 없다.
 */
@Component
public class AuthRateLimits {

	private static final String KEY_LABEL = "sai42-rate-limit:v1:";
	private static final int FINGERPRINT_BYTES = 16;

	private final RateLimiter rateLimiter;
	private final AuthRateLimitProperties limits;
	private final byte[] masterKey;

	public AuthRateLimits(RateLimiter rateLimiter, AuthRateLimitProperties limits, AuthProperties properties) {
		this.rateLimiter = rateLimiter;
		this.limits = limits;
		this.masterKey = properties.emailVerification().secret().getBytes(StandardCharsets.UTF_8);
	}

	/**
	 * 이메일 인증 발급·재발송(이메일당 KST 일 10회, IP당 1시간 30회).
	 */
	public void checkEmailSend(String email, String clientIp) {
		rateLimiter.check(List.of(
			rule("email", normalized(email), "email-send", limits.emailSendPerEmail()),
			rule("ip", clientIp, "email-send", limits.emailSendPerIp())));
	}

	/**
	 * 인증 코드 확인(이메일당 10분 20회, IP당 10분 100회). challenge 실패 5회 잠금과 별개다.
	 */
	public void checkEmailVerify(String email, String clientIp) {
		rateLimiter.check(List.of(
			rule("email", normalized(email), "email-verify", limits.emailVerifyPerEmail()),
			rule("ip", clientIp, "email-verify", limits.emailVerifyPerIp())));
	}

	/**
	 * 비밀번호 재설정 코드 발급·재발송(API 6.19B). 가입 인증 발송과 같은 한도를 따로 센다.
	 */
	public void checkPasswordResetSend(String email, String clientIp) {
		rateLimiter.check(List.of(
			rule("email", normalized(email), "password-reset-send", limits.emailSendPerEmail()),
			rule("ip", clientIp, "password-reset-send", limits.emailSendPerIp())));
	}

	/**
	 * 비밀번호 재설정 완료(코드 확인). 가입 인증 확인과 같은 한도를 따로 센다. challenge 실패 5회 잠금과 별개다.
	 */
	public void checkPasswordResetVerify(String email, String clientIp) {
		rateLimiter.check(List.of(
			rule("email", normalized(email), "password-reset-verify", limits.emailVerifyPerEmail()),
			rule("ip", clientIp, "password-reset-verify", limits.emailVerifyPerIp())));
	}

	/**
	 * 로그인 시도(계정당 15분 10회, IP당 15분 100회). 성공·실패, 계정 존재 여부와 관계없이 센다.
	 */
	public void checkLogin(String email, String clientIp) {
		rateLimiter.check(List.of(
			rule("email", normalized(email), "login-attempt", limits.loginPerAccount()),
			rule("ip", clientIp, "login-attempt", limits.loginPerIp())));
	}

	/**
	 * 가입 중 기업 확인(외부 조회 전). 가입 전이라 사용자 대신 이메일 인증 challenge 기준이다.
	 */
	public void checkCompanyLookup(UUID challengeId, String clientIp, String businessRegistrationNo) {
		rateLimiter.check(List.of(
			rule("challenge", challengeId.toString(), "company-lookup", limits.companyLookupPerChallenge()),
			rule("ip", clientIp, "company-lookup", limits.companyLookupPerIp()),
			rule("business", businessRegistrationNo, "company-lookup", limits.companyLookupPerBusiness())));
	}

	/**
	 * 로그인한 사용자의 현재 비밀번호 확인(비밀번호 변경·탈퇴 공용, 사용자당 15분 5회). 탈취한 access 토큰으로 비밀번호를
	 * 맞춰 보는 것을 막는다. 성공·실패와 관계없이 센다(성공하면 변경·탈퇴가 끝나므로 사실상 대본 횟수).
	 */
	public void checkPasswordConfirm(UUID userId) {
		rateLimiter.check(List.of(
			rule("user", userId.toString(), "password-confirm", limits.passwordConfirmPerUser())));
	}

	private Rule rule(String dimension, String subject, String action, Limit limit) {
		return new Rule(dimension, fingerprint(dimension, subject), action, limit.max(), limit.window());
	}

	/**
	 * 차원별 하위 키 = HMAC(마스터 키, 라벨+차원), 식별자 = HMAC(하위 키, 값) 앞 128bit hex.
	 */
	String fingerprint(String dimension, String subject) {
		byte[] dimensionKey = hmac(masterKey, KEY_LABEL + dimension);
		byte[] digest = hmac(dimensionKey, subject == null ? "" : subject);
		return HexFormat.of().formatHex(digest, 0, FINGERPRINT_BYTES);
	}

	private static String normalized(String email) {
		return email == null ? "" : EmailAddresses.normalize(email).toLowerCase(Locale.ROOT);
	}

	private static byte[] hmac(byte[] key, String value) {
		try {
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(new SecretKeySpec(key, "HmacSHA256"));
			return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
		} catch (NoSuchAlgorithmException | InvalidKeyException e) {
			throw new IllegalStateException(e);
		}
	}
}

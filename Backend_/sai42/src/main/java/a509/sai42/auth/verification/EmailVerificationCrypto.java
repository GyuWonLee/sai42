package a509.sai42.auth.verification;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.stereotype.Component;

import a509.sai42.auth.AuthProperties;

/**
 * 인증 코드·proof 생성과 HMAC. 원문은 저장하지 않고 이 다이제스트만 저장·비교한다.
 * 6자리 코드는 경우의 수가 작아 키 없는 해시는 역산되므로 서버 비밀 키 HMAC을 쓴다(ERD 11.4).
 */
@Component
class EmailVerificationCrypto {

	private static final String HMAC_ALGORITHM = "HmacSHA256";
	private static final int PROOF_BYTES = 32;
	private static final Base64.Encoder BASE64URL = Base64.getUrlEncoder().withoutPadding();

	private final SecretKeySpec key;
	private final SecureRandom random = new SecureRandom();

	EmailVerificationCrypto(AuthProperties properties) {
		this.key = new SecretKeySpec(properties.emailVerification().secret().getBytes(StandardCharsets.UTF_8),
			HMAC_ALGORITHM);
	}

	/**
	 * 정규화 이메일의 지문. 이메일 원문 대신 저장·조회 키로 쓴다.
	 */
	String emailFingerprint(String normalizedEmail) {
		return hmac("email|" + normalizedEmail);
	}

	String codeDigest(UUID challengeId, String emailFp, long codeVersion, String code) {
		return hmac("code|" + ChallengePurpose.SIGNUP.code() + "|" + challengeId + "|" + emailFp + "|"
			+ codeVersion + "|" + code);
	}

	String proofDigest(UUID challengeId, String proof) {
		return hmac("proof|" + challengeId + "|" + proof);
	}

	/**
	 * 000000~999999 균등 분포 6자리 코드(CSPRNG).
	 */
	String newCode() {
		return "%06d".formatted(random.nextInt(1_000_000));
	}

	/**
	 * 256bit 난수 proof(URL-safe Base64).
	 */
	String newProof() {
		byte[] bytes = new byte[PROOF_BYTES];
		random.nextBytes(bytes);
		return BASE64URL.encodeToString(bytes);
	}

	/**
	 * 시간 차이로 값을 추측하지 못하도록 상수 시간에 비교한다.
	 */
	static boolean matches(String expectedDigest, String actualDigest) {
		if (expectedDigest == null || actualDigest == null) {
			return false;
		}
		return MessageDigest.isEqual(expectedDigest.getBytes(StandardCharsets.US_ASCII),
			actualDigest.getBytes(StandardCharsets.US_ASCII));
	}

	private String hmac(String value) {
		try {
			Mac mac = Mac.getInstance(HMAC_ALGORITHM);
			mac.init(key);
			return BASE64URL.encodeToString(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
		} catch (GeneralSecurityException e) {
			throw new IllegalStateException("HMAC 계산에 실패했습니다.", e);
		}
	}
}

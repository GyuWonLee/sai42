package a509.sai42.auth.session;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * refresh 토큰 `v1.{userId}.{sid}.{256bit 난수}`(ERD 11.5.1). userId·sid는 세션을 찾는 위치일 뿐 권한이 아니며,
 * 서버는 난수 부분의 SHA-256(hex)만 저장한다. 원문은 쿠키로만 전달하고 로그·Redis에 남기지 않는다.
 */
public final class RefreshToken {

	private static final String VERSION = "v1";
	private static final String HMAC = "HmacSHA256";
	private static final SecureRandom RANDOM = new SecureRandom();
	private static final Base64.Encoder BASE64URL = Base64.getUrlEncoder().withoutPadding();
	// sid 128bit·난수 256bit를 base64url(패딩 없음)로 쓴다
	private static final Pattern FORMAT = Pattern.compile(
		"^v1\\.([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\\.([A-Za-z0-9_-]{22})\\.([A-Za-z0-9_-]{43})$");

	private final UUID userId;
	private final String sessionId;
	private final String secret;

	private RefreshToken(UUID userId, String sessionId, String secret) {
		this.userId = userId;
		this.sessionId = sessionId;
		this.secret = secret;
	}

	/**
	 * 새 세션용 토큰(sid와 난수 모두 새로 만든다).
	 */
	static RefreshToken issue(UUID userId) {
		return new RefreshToken(userId, randomBase64Url(16), randomBase64Url(32));
	}

	/**
	 * 같은 세션의 회전용 토큰(sid 유지). 새 난수 = HMAC-SHA256(회전 키, `v1|userId|sid|이 토큰 난수`)라 같은 토큰에서는 늘 같은
	 * 다음 토큰이 나온다. 유예 안에 직전 토큰이 다시 오면 저장 없이 같은 다음 토큰을 다시 주려는 것이다.
	 * 회전 키를 모르면 다음 토큰을 계산할 수 없다.
	 *
	 * @param rotationKey 서버 회전 키(32바이트)
	 */
	RefreshToken rotate(byte[] rotationKey) {
		try {
			Mac mac = Mac.getInstance(HMAC);
			mac.init(new SecretKeySpec(rotationKey, HMAC));
			byte[] next = mac.doFinal(String.join("|", VERSION, userId.toString(), sessionId, secret)
				.getBytes(StandardCharsets.US_ASCII));
			return new RefreshToken(userId, sessionId, BASE64URL.encodeToString(next));
		} catch (NoSuchAlgorithmException | InvalidKeyException e) {
			throw new IllegalStateException(e);
		}
	}

	/**
	 * 형식이 틀리면 빈 값. 형식이 맞아도 세션이 있는지는 Redis에서 확인한다.
	 */
	public static Optional<RefreshToken> parse(String value) {
		if (value == null) {
			return Optional.empty();
		}
		Matcher matcher = FORMAT.matcher(value);
		if (!matcher.matches()) {
			return Optional.empty();
		}
		return Optional.of(new RefreshToken(UUID.fromString(matcher.group(1)), matcher.group(2), matcher.group(3)));
	}

	public String value() {
		return VERSION + "." + userId + "." + sessionId + "." + secret;
	}

	public UUID userId() {
		return userId;
	}

	public String sessionId() {
		return sessionId;
	}

	/**
	 * 로그용 sid 앞 8자. 밀려난 세션과 뒤의 refresh 거절을 짝짓는 데만 쓴다(sid만으로는 세션을 쓸 수 없다).
	 */
	static String shortSessionId(String sessionId) {
		return sessionId.length() <= 8 ? sessionId : sessionId.substring(0, 8);
	}

	/**
	 * Redis 세션의 currentRefreshDigest와 비교할 값(난수 부분의 SHA-256 hex).
	 */
	String digest() {
		try {
			byte[] hash = MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.US_ASCII));
			return HexFormat.of().formatHex(hash);
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	private static String randomBase64Url(int bytes) {
		byte[] random = new byte[bytes];
		RANDOM.nextBytes(random);
		return BASE64URL.encodeToString(random);
	}

	// 원문이 로그에 찍히지 않도록 난수 부분은 감춘다
	@Override
	public String toString() {
		return "RefreshToken[userId=" + userId + ", sid=" + sessionId + "]";
	}
}

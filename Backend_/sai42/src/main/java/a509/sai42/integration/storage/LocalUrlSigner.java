package a509.sai42.integration.storage;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import a509.sai42.common.config.SecretValues;

/**
 * local 저장소 서명 URL의 HMAC-SHA256 서명·검증.
 */
public class LocalUrlSigner {

	private static final String ALGORITHM = "HmacSHA256";

	private final byte[] secret;
	private final Clock clock;

	public LocalUrlSigner(String secret, Clock clock) {
		SecretValues.require(secret, "FILE_SIGNING_SECRET");
		this.secret = secret.getBytes(StandardCharsets.UTF_8);
		this.clock = clock;
	}

	public String sign(StorageArea area, String key, long expiresEpochSecond) {
		return sign(area, key, expiresEpochSecond, null);
	}

	String sign(StorageArea area, String key, long expiresEpochSecond, String contentDisposition) {
		try {
			Mac mac = Mac.getInstance(ALGORITHM);
			mac.init(new SecretKeySpec(secret, ALGORITHM));
			String payload = area.name() + "\n" + key + "\n" + expiresEpochSecond;
			if (contentDisposition != null) {
				payload += "\n" + contentDisposition;
			}
			byte[] signature = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
			return Base64.getUrlEncoder().withoutPadding().encodeToString(signature);
		} catch (NoSuchAlgorithmException | InvalidKeyException e) {
			throw new IllegalStateException(e);
		}
	}

	public Verification verify(StorageArea area, String key, long expiresEpochSecond, String signature) {
		return verify(area, key, expiresEpochSecond, signature, null);
	}

	Verification verify(StorageArea area, String key, long expiresEpochSecond, String signature, String contentDisposition) {
		byte[] expected = sign(area, key, expiresEpochSecond, contentDisposition).getBytes(StandardCharsets.UTF_8);
		byte[] actual = signature == null ? new byte[0] : signature.getBytes(StandardCharsets.UTF_8);
		if (!MessageDigest.isEqual(expected, actual)) {
			return Verification.INVALID;
		}
		if (Instant.now(clock).getEpochSecond() > expiresEpochSecond) {
			return Verification.EXPIRED;
		}
		return Verification.VALID;
	}

	public enum Verification {
		VALID, INVALID, EXPIRED
	}
}

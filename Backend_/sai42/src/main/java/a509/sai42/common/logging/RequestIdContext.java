package a509.sai42.common.logging;

import java.security.SecureRandom;
import java.util.regex.Pattern;

import org.slf4j.MDC;

import a509.sai42.common.entity.IdGenerator;

/**
 * 요청 ID(req_ + ULID)를 만들고 현재 요청의 값을 읽는다.
 */
public final class RequestIdContext {

	public static final String HEADER = "X-Request-Id";

	private static final String PREFIX = "req_";
	private static final char[] CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();
	private static final Pattern FORMAT = Pattern.compile("^req_[0-9A-HJKMNP-TV-Z]{26}$");
	private static final SecureRandom RANDOM = new SecureRandom();

	private RequestIdContext() {
	}

	public static String current() {
		return MDC.get(MdcKeys.REQUEST_ID);
	}

	/**
	 * 기록용 요청 ID. 요청 안이면 요청 ID, 서버 시작 작업처럼 요청 밖이면 "system-" + 새 ID(감사·동의 이력의 request_id).
	 */
	public static String currentOrSystem() {
		String current = current();
		return current != null ? current : "system-" + IdGenerator.newId();
	}

	public static boolean isValid(String requestId) {
		return requestId != null && FORMAT.matcher(requestId).matches();
	}

	public static String newRequestId() {
		return PREFIX + ulid(System.currentTimeMillis());
	}

	// ULID: 48비트 시각 + 80비트 난수를 Crockford Base32 26자로 표기한다.
	static String ulid(long epochMillis) {
		char[] chars = new char[26];
		long time = epochMillis;
		for (int i = 9; i >= 0; i--) {
			chars[i] = CROCKFORD[(int)(time & 31)];
			time >>>= 5;
		}
		byte[] random = new byte[10];
		RANDOM.nextBytes(random);
		long high = 0;
		long low = 0;
		for (int i = 0; i < 5; i++) {
			high = (high << 8) | (random[i] & 0xFF);
			low = (low << 8) | (random[i + 5] & 0xFF);
		}
		for (int i = 17; i >= 10; i--) {
			chars[i] = CROCKFORD[(int)(high & 31)];
			high >>>= 5;
		}
		for (int i = 25; i >= 18; i--) {
			chars[i] = CROCKFORD[(int)(low & 31)];
			low >>>= 5;
		}
		return new String(chars);
	}
}

package a509.sai42.auth;

import java.util.Locale;

/**
 * 이메일 정규화(API 명세 6.1: 소문자). 저장·비교는 항상 정규화한 값으로 한다(043 email_normalized).
 */
public final class EmailAddresses {

	private EmailAddresses() {
	}

	public static String normalize(String email) {
		return email.strip().toLowerCase(Locale.ROOT);
	}
}

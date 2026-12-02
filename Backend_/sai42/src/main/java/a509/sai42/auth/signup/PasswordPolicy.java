package a509.sai42.auth.signup;

import a509.sai42.auth.AuthErrorCode;
import a509.sai42.common.exception.BusinessException;

/**
 * 비밀번호 정책. 8~16자, 영문 대소문자·숫자·ASCII 특수문자 32자만 쓰며 영문·숫자·특수문자를 각 1자 이상.
 * 화면의 ₩는 역슬래시(\)와 같은 문자로 본다. FE도 같은 규칙으로 검사한다.
 */
public final class PasswordPolicy {

	static final int MIN_LENGTH = 8;
	static final int MAX_LENGTH = 16;
	private static final String SPECIALS = "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~";

	private PasswordPolicy() {
	}

	public static void validate(String password) {
		if (!satisfies(password)) {
			throw new BusinessException(AuthErrorCode.PASSWORD_POLICY_VIOLATION);
		}
	}

	static boolean satisfies(String password) {
		if (password == null || password.length() < MIN_LENGTH || password.length() > MAX_LENGTH) {
			return false;
		}
		boolean letter = false;
		boolean digit = false;
		boolean special = false;
		for (char c : password.toCharArray()) {
			if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
				letter = true;
			} else if (c >= '0' && c <= '9') {
				digit = true;
			} else if (SPECIALS.indexOf(c) >= 0) {
				special = true;
			} else {
				// 공백·한글·₩(U+20A9) 등 허용 목록 밖 문자
				return false;
			}
		}
		return letter && digit && special;
	}
}

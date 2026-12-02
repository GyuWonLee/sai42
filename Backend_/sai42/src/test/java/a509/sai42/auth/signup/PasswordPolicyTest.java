package a509.sai42.auth.signup;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 비밀번호 정책: 8~16자, 영문·숫자·ASCII 특수문자 각 1자 이상, 허용 목록 밖 문자 금지.
 */
class PasswordPolicyTest {

	@ParameterizedTest
	@ValueSource(strings = {"abcd123!", "Abcdefgh1234567~", "a1\\aaaaa", "Z9`{|}~ab", "password1!"})
	void 영문_숫자_특수문자를_모두_포함한_8에서_16자는_허용한다(String password) {
		assertThat(PasswordPolicy.satisfies(password)).isTrue();
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"abc12!",              // 7자 미만
		"abcdefgh12345678!",   // 17자
		"abcdefgh",            // 숫자·특수 없음
		"abcd1234",            // 특수 없음
		"abcd!!!!",            // 숫자 없음
		"1234!!!!",            // 영문 없음
		"abcd 123!",           // 공백
		"비밀번호abc1!",         // 한글
		"abcd123₩"             // ₩(U+20A9)는 역슬래시로 입력해야 한다
	})
	void 길이나_조합이_맞지_않거나_허용_목록_밖_문자는_거절한다(String password) {
		assertThat(PasswordPolicy.satisfies(password)).isFalse();
	}

	@Test
	void 특수문자_32자를_모두_허용한다() {
		String specials = "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~";
		assertThat(specials).hasSize(32);
		for (char c : specials.toCharArray()) {
			assertThat(PasswordPolicy.satisfies("abc1234" + c)).as("특수문자 %s", c).isTrue();
		}
	}
}

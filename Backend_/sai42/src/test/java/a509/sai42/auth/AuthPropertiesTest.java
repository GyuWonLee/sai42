package a509.sai42.auth;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import a509.sai42.auth.AuthProperties.EmailVerification;
import a509.sai42.auth.AuthProperties.Session;
import a509.sai42.auth.AuthRateLimitProperties.Limit;

class AuthPropertiesTest {

	private static final String SECRET = "0123456789-0123456789-0123456789";

	@Test
	void 비밀값이_없거나_32바이트보다_짧으면_기동을_막는다() {
		assertThatThrownBy(() -> emailVerification(null)).hasMessageContaining("EMAIL_VERIFICATION_SECRET");
		assertThatThrownBy(() -> emailVerification("short")).hasMessageContaining("EMAIL_VERIFICATION_SECRET");
	}

	@Test
	void SameSite_None은_Secure_쿠키여야_한다() {
		assertThatThrownBy(() -> session("g1", 5, false, "None")).hasMessageContaining("Secure");
		assertThatThrownBy(() -> session("g1", 5, true, "lax")).hasMessageContaining("Lax");
		session("g1", 5, true, "None");
	}

	@Test
	void 세션_세대는_Redis_키에_넣을_수_있는_문자만_쓰고_세션_수는_1_이상이다() {
		assertThatThrownBy(() -> session("", 5, true, "Lax")).hasMessageContaining("generation");
		assertThatThrownBy(() -> session("g1:x", 5, true, "Lax")).hasMessageContaining("generation");
		assertThatThrownBy(() -> session("g1", 0, true, "Lax")).hasMessageContaining("max-sessions");
	}

	@Test
	void refresh_재사용_유예는_0보다_크고_1분_이하다() {
		assertThatThrownBy(() -> new Session("g1", Duration.ofDays(14), 5, true, "/api/v1/auth", "Lax", Duration.ZERO))
			.hasMessageContaining("refresh-reuse-grace");
		assertThatThrownBy(() -> new Session("g1", Duration.ofDays(14), 5, true, "/api/v1/auth", "Lax",
			Duration.ofSeconds(61))).hasMessageContaining("refresh-reuse-grace");
		assertThatThrownBy(() -> new Session("g1", Duration.ofDays(14), 5, true, "/api/v1/auth", "Lax", null))
			.hasMessageContaining("refresh-reuse-grace");
	}

	@Test
	void 잠금_실패_횟수는_DB와_같은_5회다() {
		assertThatThrownBy(() -> new EmailVerification(SECRET, Duration.ofMinutes(5), Duration.ofSeconds(60),
			Duration.ofMinutes(30), Duration.ofMinutes(10), 0, false, "sample-9a53795c@example.invalid")).hasMessageContaining("max-failures");
	}

	@Test
	void 호출_제한은_1회_이상_1초_단위_윈도여야_한다() {
		assertThatThrownBy(() -> new Limit(0, Duration.ofMinutes(1))).hasMessageContaining("max");
		assertThatThrownBy(() -> new Limit(1, Duration.ofMillis(1500))).hasMessageContaining("window");
		assertThatThrownBy(() -> new Limit(1, null)).hasMessageContaining("window");
	}

	private static EmailVerification emailVerification(String secret) {
		return new EmailVerification(secret, Duration.ofMinutes(5), Duration.ofSeconds(60), Duration.ofMinutes(30),
			Duration.ofMinutes(10), 5, false, "sample-9a53795c@example.invalid");
	}

	private static Session session(String generation, int maxSessions, boolean secure, String sameSite) {
		return new Session(generation, Duration.ofDays(14), maxSessions, secure, "/api/v1/auth", sameSite,
			Duration.ofSeconds(20));
	}
}

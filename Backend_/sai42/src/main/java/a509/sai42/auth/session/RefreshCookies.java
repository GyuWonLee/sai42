package a509.sai42.auth.session;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

import a509.sai42.auth.AuthProperties;
import jakarta.servlet.http.HttpServletResponse;

/**
 * refresh 쿠키(ERD 11.5.5, API 6.21): HttpOnly·Secure(local만 끔)·SameSite=Lax·Path=/api/v1/auth.
 * Max-Age는 세션의 남은 절대 수명이라 회전해도 늘지 않는다.
 */
@Component
public class RefreshCookies {

	public static final String NAME = "sai42_refresh";

	private final AuthProperties.Session config;
	private final Clock clock;

	public RefreshCookies(AuthProperties properties, Clock clock) {
		this.config = properties.session();
		this.clock = clock;
	}

	public void write(HttpServletResponse response, RefreshToken token, Instant sessionExpiresAt) {
		Duration maxAge = Duration.between(Instant.now(clock), sessionExpiresAt);
		response.addHeader(HttpHeaders.SET_COOKIE, base(token.value()).maxAge(maxAge.isNegative() ? Duration.ZERO
			: maxAge).build().toString());
	}

	public void clear(HttpServletResponse response) {
		response.addHeader(HttpHeaders.SET_COOKIE, base("").maxAge(Duration.ZERO).build().toString());
	}

	private ResponseCookie.ResponseCookieBuilder base(String value) {
		return ResponseCookie.from(NAME, value)
			.httpOnly(true)
			.secure(config.cookieSecure())
			.sameSite(config.cookieSameSite())
			.path(config.cookiePath());
	}
}

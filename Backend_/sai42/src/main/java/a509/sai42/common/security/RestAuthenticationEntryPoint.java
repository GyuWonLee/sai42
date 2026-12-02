package a509.sai42.common.security;

import java.io.IOException;

import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.jwt.JwtValidationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.stereotype.Component;

import a509.sai42.common.exception.CommonErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 401 응답. 만료된 access 토큰은 TOKEN_EXPIRED로 구분해 FE가 refresh를 시도할 수 있게 한다.
 */
@Component
class RestAuthenticationEntryPoint implements AuthenticationEntryPoint {

	private final SecurityErrorResponseWriter writer;

	RestAuthenticationEntryPoint(SecurityErrorResponseWriter writer) {
		this.writer = writer;
	}

	@Override
	public void commence(HttpServletRequest request, HttpServletResponse response,
		AuthenticationException authException) throws IOException {
		CommonErrorCode errorCode = isExpired(authException)
			? CommonErrorCode.TOKEN_EXPIRED
			: CommonErrorCode.AUTHENTICATION_REQUIRED;
		writer.write(response, errorCode);
	}

	private static boolean isExpired(Throwable exception) {
		for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
			if (cause instanceof JwtValidationException validationException) {
				return validationException.getErrors().stream()
					.anyMatch(error -> AccessTokenExpiryValidator.TOKEN_EXPIRED_ERROR.equals(error.getErrorCode()));
			}
		}
		return false;
	}
}

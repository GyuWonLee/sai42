package a509.sai42.common.security;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * local·test 전용 임시 인증. X-Dev-User-Id 헤더의 UUID를 로그인 사용자로 본다.
 * 빈은 DevAuthenticationConfig(@Profile local·test)에서만 만들어지므로 dev·prod에서는 우회할 수 없다.
 */
public class DevAuthenticationFilter extends OncePerRequestFilter {

	public static final String HEADER = "X-Dev-User-Id";

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
		throws ServletException, IOException {
		String header = request.getHeader(HEADER);
		if (header != null && SecurityContextHolder.getContext().getAuthentication() == null) {
			UUID userId = parse(header);
			if (userId != null) {
				SecurityContextHolder.getContext().setAuthentication(
					UsernamePasswordAuthenticationToken.authenticated(userId.toString(), null, List.of()));
			}
		}
		chain.doFilter(request, response);
	}

	private static UUID parse(String value) {
		try {
			return UUID.fromString(value.trim());
		} catch (IllegalArgumentException e) {
			return null;
		}
	}
}

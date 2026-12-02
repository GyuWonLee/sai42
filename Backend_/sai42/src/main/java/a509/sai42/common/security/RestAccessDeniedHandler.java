package a509.sai42.common.security;

import java.io.IOException;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.stereotype.Component;

import a509.sai42.common.exception.CommonErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 보안 필터 단계의 403 응답. 기업 단위 권한 거부는 각 모듈이 권한 메서드에서 BusinessException으로 던진다.
 */
@Component
class RestAccessDeniedHandler implements AccessDeniedHandler {

	private final SecurityErrorResponseWriter writer;

	RestAccessDeniedHandler(SecurityErrorResponseWriter writer) {
		this.writer = writer;
	}

	@Override
	public void handle(HttpServletRequest request, HttpServletResponse response,
		AccessDeniedException accessDeniedException) throws IOException {
		writer.write(response, CommonErrorCode.ROLE_NOT_ALLOWED);
	}
}

package a509.sai42.common.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;

import a509.sai42.common.exception.ErrorCode;
import a509.sai42.common.exception.ErrorResponses;
import jakarta.servlet.http.HttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

/**
 * 보안 필터 단계 오류는 @RestControllerAdvice에 도달하지 않으므로 같은 오류 형식(API 명세 3.3)을 직접 쓴다.
 */
@Component
class SecurityErrorResponseWriter {

	private final JsonMapper jsonMapper;

	SecurityErrorResponseWriter(JsonMapper jsonMapper) {
		this.jsonMapper = jsonMapper;
	}

	void write(HttpServletResponse response, ErrorCode errorCode) throws IOException {
		response.setStatus(errorCode.status().value());
		response.setContentType(MediaType.APPLICATION_JSON_VALUE);
		response.setCharacterEncoding(StandardCharsets.UTF_8.name());
		jsonMapper.writeValue(response.getOutputStream(), ErrorResponses.body(errorCode));
	}
}

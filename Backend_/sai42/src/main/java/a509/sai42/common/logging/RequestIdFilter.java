package a509.sai42.common.logging;

import java.io.IOException;

import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 요청마다 requestId를 MDC와 응답 헤더에 넣는다. 보안 필터보다 먼저 실행해 401·403 응답에도 같은 값이 남게 한다.
 * 형식이 맞는 X-Request-Id가 들어오면 그대로 이어 쓴다(내부 서비스 간 추적).
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestIdFilter extends OncePerRequestFilter {

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
		throws ServletException, IOException {
		String incoming = request.getHeader(RequestIdContext.HEADER);
		String requestId = RequestIdContext.isValid(incoming) ? incoming : RequestIdContext.newRequestId();
		MDC.put(MdcKeys.REQUEST_ID, requestId);
		response.setHeader(RequestIdContext.HEADER, requestId);
		try {
			chain.doFilter(request, response);
		} finally {
			MDC.remove(MdcKeys.REQUEST_ID);
		}
	}
}

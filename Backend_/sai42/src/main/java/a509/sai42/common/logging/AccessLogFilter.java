package a509.sai42.common.logging;

import java.io.IOException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 요청 한 줄 로그(메서드·경로·상태·처리 시간). 헤더와 본문은 남기지 않고, 쿼리는 마스킹한다.
 * RequestIdFilter 다음에 실행되어 같은 requestId로 남는다.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class AccessLogFilter extends OncePerRequestFilter {

	private static final Logger log = LoggerFactory.getLogger("sai42.access");

	private final SensitiveDataMasker masker;

	public AccessLogFilter(SensitiveDataMasker masker) {
		this.masker = masker;
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
		throws ServletException, IOException {
		long startedAt = System.nanoTime();
		try {
			chain.doFilter(request, response);
		} finally {
			long elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000;
			log.info("{} {} {} {}ms", request.getMethod(), maskedUri(request), response.getStatus(), elapsedMillis);
		}
	}

	// 상태 확인 호출은 주기적으로 들어오므로 남기지 않는다.
	@Override
	protected boolean shouldNotFilter(HttpServletRequest request) {
		return request.getRequestURI().startsWith("/actuator/health");
	}

	private String maskedUri(HttpServletRequest request) {
		String query = request.getQueryString();
		String uri = query == null ? request.getRequestURI() : request.getRequestURI() + "?" + query;
		return masker.maskText(uri);
	}
}

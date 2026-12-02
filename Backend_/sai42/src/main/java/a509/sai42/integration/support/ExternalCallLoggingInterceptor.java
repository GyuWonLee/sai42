package a509.sai42.integration.support;

import java.io.IOException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;

import a509.sai42.common.logging.RequestIdContext;
import a509.sai42.common.logging.SensitiveDataMasker;

/**
 * 외부 호출 한 줄 로그(메서드·마스킹된 URL·상태·시간)와 요청 ID 전달(API 명세 3.8 X-Request-Id).
 * 헤더·본문은 남기지 않는다.
 */
class ExternalCallLoggingInterceptor implements ClientHttpRequestInterceptor {

	private static final Logger log = LoggerFactory.getLogger("sai42.external");

	private final SensitiveDataMasker masker;

	ExternalCallLoggingInterceptor(SensitiveDataMasker masker) {
		this.masker = masker;
	}

	@Override
	public ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
		throws IOException {
		String requestId = RequestIdContext.current();
		if (requestId != null && !request.getHeaders().containsHeader(RequestIdContext.HEADER)) {
			request.getHeaders().set(RequestIdContext.HEADER, requestId);
		}
		String target = request.getMethod() + " " + masker.maskText(request.getURI().toString());
		long startedAt = System.nanoTime();
		try {
			ClientHttpResponse response = execution.execute(request, body);
			log.info("{} {} {}ms", target, response.getStatusCode().value(), elapsedMillis(startedAt));
			return response;
		} catch (IOException e) {
			// 예외 메시지에 URL이 섞일 수 있어 원래 예외 대신 마스킹한 메시지로 바꿔 던진다.
			String message = masker.maskText(e.getMessage());
			log.warn("{} 실패 {}ms: {}", target, elapsedMillis(startedAt), message);
			throw new IOException(e.getClass().getSimpleName() + ": " + message);
		}
	}

	private static long elapsedMillis(long startedAt) {
		return (System.nanoTime() - startedAt) / 1_000_000;
	}
}

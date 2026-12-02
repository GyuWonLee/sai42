package a509.sai42.analysis.llm.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.http.client.HttpRedirects;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import com.sun.net.httpserver.HttpServer;

import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.llm.api.ChatCompletionGateway.ChatRequest;
import a509.sai42.analysis.llm.config.LlmAssessmentProperties;
import a509.sai42.analysis.llm.persistence.AssessmentWireStore;

/**
 * BE3 유료·AI POST는 리다이렉트를 따라가지 않는다(11-11, BE2). 실제 HTTP 서버가 307·308로 다른 주소를 가리켜도
 * 같은 본문을 그 주소로 다시 보내지 않고, 3xx를 호출자에게 그대로 돌려 실패로 처리한다.
 */
class PaidCallHttpRedirectTest {

	HttpServer server;
	final AtomicInteger first = new AtomicInteger(), redirected = new AtomicInteger();
	volatile int status = 307;

	@BeforeEach
	void start() throws Exception {
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/v1/chat/completions", exchange -> {
			first.incrementAndGet();
			exchange.getRequestBody().readAllBytes();
			exchange.getResponseHeaders().add("Location", base() + "/elsewhere");
			exchange.sendResponseHeaders(status, -1);
			exchange.close();
		});
		server.createContext("/elsewhere", exchange -> {
			redirected.incrementAndGet();
			exchange.getRequestBody().readAllBytes();
			byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(200, body.length);
			exchange.getResponseBody().write(body);
			exchange.close();
		});
		server.start();
	}

	@AfterEach
	void stop() {
		server.stop(0);
	}

	String base() {
		return "http://127.0.0.1:" + server.getAddress().getPort();
	}

	@Test
	void 설정은_리다이렉트를_따라가지_않는다() {
		assertThat(PaidCallHttp.settings(Duration.ofSeconds(1), Duration.ofSeconds(2)).redirects()).isEqualTo(HttpRedirects.DONT_FOLLOW);
	}

	@Test
	void 유료_POST가_307_308을_받아도_같은_본문을_다른_주소로_다시_보내지_않는다() {
		var client = RestClient.builder().requestFactory(PaidCallHttp.requestFactory(Duration.ofSeconds(2), Duration.ofSeconds(2)))
			.baseUrl(base()).build();
		for (int code : new int[] {307, 308}) {
			status = code;
			var response = client.post().uri("/v1/chat/completions").contentType(MediaType.APPLICATION_JSON).body("{\"paid\":true}")
				.retrieve().toBodilessEntity();
			assertThat(response.getStatusCode().value()).as("3xx가 그대로 돌아온다").isEqualTo(code);
		}
		assertThat(first.get()).isEqualTo(2);
		assertThat(redirected.get()).as("리다이렉트 대상으로 다시 보내지 않는다").isZero();
	}

	@Test
	void 유료_POST가_429_503을_받아도_HTTP_클라이언트가_같은_본문을_다시_보내지_않는다() {
		// Apache HttpClient 5 기본 재시도 전략은 429·503이면 POST도 한 번 더 보낸다(종단 시험 11-12에서 발견). 유료 호출은 원장 밖 재송신이 없어야 한다
		var client = RestClient.builder().requestFactory(PaidCallHttp.requestFactory(Duration.ofSeconds(2), Duration.ofSeconds(5)))
			.baseUrl(base()).build();
		for (int code : new int[] {429, 503}) {
			status = code;
			assertThatThrownBy(() -> client.post().uri("/v1/chat/completions").contentType(MediaType.APPLICATION_JSON).body("{\"paid\":true}")
				.retrieve().toBodilessEntity()).isInstanceOf(org.springframework.web.client.RestClientResponseException.class);
		}
		assertThat(first.get()).as("응답마다 한 번만 보냈다").isEqualTo(2);
		assertThat(redirected.get()).isZero();
	}

	@Test
	void GMS_채팅_클라이언트는_307을_실패로_남기고_다시_보내지_않는다() {
		var properties = new LlmAssessmentProperties(true, base(), "/v1/chat/completions", "secret-key", "gpt-test", Duration.ofSeconds(2), 256, 500,
			20, 20, "GMS");
		var client = new GmsChatCompletionClient(RestClient.builder(), properties, mock(AssessmentWireStore.class));
		var request = new ChatRequest(AssessmentFailure.Stage.SCORING, UUID.randomUUID(), "gpt-test", "rules", "fixture", "response-v1", 256);
		assertThatThrownBy(() -> client.complete(request)).isInstanceOf(AssessmentFailure.class);
		assertThat(first.get()).isEqualTo(1);
		assertThat(redirected.get()).isZero();
	}
}

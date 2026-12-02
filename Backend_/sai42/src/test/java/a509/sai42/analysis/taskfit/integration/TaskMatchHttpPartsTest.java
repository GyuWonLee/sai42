package a509.sai42.analysis.taskfit.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import tools.jackson.databind.json.JsonMapper;

/** 9.6 HTTP 부품(11-11): AI 준비·후처리는 내부 토큰으로 한 번만 부르고 상태·본문을 그대로 돌려주며, GMS 송신은 받은 바이트 그대로 보낸다. */
class TaskMatchHttpPartsTest {

	@Test
	void AI_준비_후처리는_내부_토큰으로_부르고_오류_봉투도_그대로_돌려준다() {
		var builder = RestClient.builder().baseUrl("http://ai.internal");
		var server = MockRestServiceServer.bindTo(builder).build();
		server.expect(requestTo("http://ai.internal/internal/v1/task-matches/prepare")).andExpect(method(HttpMethod.POST))
			.andExpect(header("Authorization", "Bearer internal-token"))
			.andRespond(withSuccess("{\"schemaVersion\":\"task-match-1.2\"}", MediaType.APPLICATION_JSON));
		server.expect(requestTo("http://ai.internal/internal/v1/task-matches")).andExpect(method(HttpMethod.POST))
			.andRespond(withStatus(HttpStatus.UNPROCESSABLE_ENTITY).contentType(MediaType.APPLICATION_JSON).body("{\"error\":{\"code\":\"REJECTED\"}}"));
		server.expect(requestTo("http://ai.internal/internal/v1/task-matches")).andRespond(withStatus(HttpStatus.BAD_GATEWAY).body("not json"));
		var endpoint = new RestTaskMatchAiEndpoint(builder.build(), "internal-token");
		var body = new JsonMapper().createObjectNode().put("requestId", "r1");
		var prepared = endpoint.prepare(body);
		assertThat(prepared.status()).isEqualTo(200);
		assertThat(prepared.body().path("schemaVersion").asString()).isEqualTo("task-match-1.2");
		var rejected = endpoint.validate(body);
		assertThat(rejected.status()).isEqualTo(422);
		assertThat(rejected.body().path("error").path("code").asString()).isEqualTo("REJECTED");
		var gateway = endpoint.validate(body);
		assertThat(gateway.status()).isEqualTo(502);
		assertThat(gateway.body()).as("JSON이 아니면 본문 없이 상태만").isNull();
		server.verify();
		assertThatThrownBy(() -> new RestTaskMatchAiEndpoint(builder.build(), " ")).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void GMS_송신은_받은_바이트_그대로_보내고_원응답을_그대로_돌려준다() {
		var builder = RestClient.builder().baseUrl("https://gms.test/v1");
		var server = MockRestServiceServer.bindTo(builder).build();
		byte[] exact = "{\"model\":\"m\",\"store\":false,\"messages\":[]}".getBytes(StandardCharsets.UTF_8);
		server.expect(requestTo("https://gms.test/v1/chat/completions")).andExpect(header("Authorization", "Bearer gms-key"))
			.andExpect(content().bytes(exact)).andRespond(withSuccess("{\"choices\":[]}", MediaType.APPLICATION_JSON));
		server.expect(requestTo("https://gms.test/v1/chat/completions")).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).body("slow down"));
		var transport = new GmsTaskMatchTransport(builder.build(), "/chat/completions", "gms-key");
		var ok = transport.send(exact);
		assertThat(ok.status()).isEqualTo(200);
		assertThat(new String(ok.body(), StandardCharsets.UTF_8)).isEqualTo("{\"choices\":[]}");
		var limited = transport.send(exact);
		assertThat(limited.status()).isEqualTo(429);
		assertThat(new String(limited.body(), StandardCharsets.UTF_8)).isEqualTo("slow down");
		server.verify();
	}

	/** 인프라 11-11: 제한은 연결·응답 수신을 포함한 전체 시간이다. 넘으면 기다림을 멈추고 연결 실패로 올린다(재시도 없음). */
	@Test
	void 전체_제한을_넘으면_기다리지_않고_연결_실패로_올린다() {
		var deadline = new CallDeadline(java.time.Duration.ofMillis(200));
		long started = System.nanoTime();
		assertThatThrownBy(() -> deadline.call(() -> {
			try {
				Thread.sleep(5_000);
			} catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
			return "late";
		})).isInstanceOf(org.springframework.web.client.ResourceAccessException.class).hasMessageContaining("total deadline");
		assertThat(java.time.Duration.ofNanos(System.nanoTime() - started)).isLessThan(java.time.Duration.ofSeconds(3));
		assertThat(deadline.call(() -> "ok")).isEqualTo("ok");
		assertThatThrownBy(() -> deadline.call(() -> { throw new IllegalStateException("boom"); })).isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(() -> new CallDeadline(java.time.Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
	}

	/** 인프라 11-11: 연결 대기는 최대 5초(전체 제한이 더 짧으면 그 값). */
	@Test
	void 연결_대기는_최대_5초다() {
		assertThat(TaskMatchConfiguration.connectLimit(java.time.Duration.ofSeconds(30))).isEqualTo(java.time.Duration.ofSeconds(5));
		assertThat(TaskMatchConfiguration.connectLimit(java.time.Duration.ofSeconds(3))).isEqualTo(java.time.Duration.ofSeconds(3));
	}

	@Test
	void 팩토리는_분석_시도마다_원장에_묶인_클라이언트를_만든다() {
		var factory = new TaskMatchClientFactory(new RestTaskMatchAiEndpoint(RestClient.create(), "t"),
			new GmsTaskMatchTransport(RestClient.create(), "/chat/completions", "k"), "model");
		var ledger = org.mockito.Mockito.mock(a509.sai42.analysis.llm.persistence.LedgerCallAdapter.class);
		var binding = new LedgerTaskMatchClient.Binding(ledger, new a509.sai42.analysis.llm.persistence.LlmLedgerCommands.Attempt(java.util.UUID.randomUUID(), 1),
			new JsonMapper().createObjectNode(), "worker-a", 120);
		assertThat(factory.client(binding)).isNotSameAs(factory.client(binding));
		assertThat(factory.stage(binding)).isNotNull();
		assertThatThrownBy(() -> new TaskMatchProperties(true, "", "t", null).requireConfigured()).hasMessageContaining("BE3_TASK_MATCH_BASE_URL");
	}
}

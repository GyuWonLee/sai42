package a509.sai42.notice.structuring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import a509.sai42.integration.ai.gms.GmsResponsesClient;
import a509.sai42.integration.ai.gms.GmsResponsesClient.RawFailure;
import a509.sai42.integration.ai.gms.GmsResponsesClient.RawOutcome;
import a509.sai42.notice.structuring.NoticeModelSender.Reply;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 구조화 GMS 송신: AI sendExact 결과 → 159 상태(인계 표). 실제 GMS 호출 없음. */
class GmsNoticeModelSenderTest {

	private final JsonMapper json = JsonMapper.builder().build();
	private final GmsNoticeModelSender sender = new GmsNoticeModelSender(null, json);

	private static final byte[] OK = """
		{"id":"resp_1","model":"gpt-x","status":"completed","usage":{"input_tokens":1200,"output_tokens":340}}"""
		.getBytes(StandardCharsets.UTF_8);

	@Test
	void 완전한_2xx만_RESPONDED이고_원응답_바이트와_usage를_남긴다() {
		Reply r = sender.reply(new RawOutcome(200, OK, null, null, OK.length, true));
		assertThat(r.status()).isEqualTo("RESPONDED");
		assertThat(r.body()).isEqualTo(OK);
		assertThat(r.providerRequestId()).isEqualTo("resp_1");
		assertThat(r.modelName()).isEqualTo("gpt-x");
		assertThat(r.inputTokens()).isEqualTo(1200);
		assertThat(r.outputTokens()).isEqualTo(340);

		// JSON이 아니어도 원응답은 그대로 RESPONDED(해석은 후처리 몫), 부가 정보만 없다
		byte[] text = "not json".getBytes(StandardCharsets.UTF_8);
		Reply plain = sender.reply(new RawOutcome(200, text, null, null, text.length, true));
		assertThat(plain.status()).isEqualTo("RESPONDED");
		assertThat(plain.inputTokens()).isNull();
	}

	@Test
	void 불완전_수신은_2xx여도_UNKNOWN이고_받은_접두부와_수신_크기를_그대로_남긴다() {
		// AI 리뷰 P2: 접두부·관측 크기·완전 수신 여부가 159 기록 전에 사라지면 안 된다
		Reply incomplete = sender.reply(new RawOutcome(200, OK, null, null, OK.length + 10L, false));
		assertThat(incomplete).extracting(Reply::status, Reply::errorCode).containsExactly("UNKNOWN", "RESPONSE_INCOMPLETE");
		assertThat(incomplete.body()).isEqualTo(OK);
		assertThat(incomplete.observedBytes()).isEqualTo(OK.length + 10L);
		assertThat(incomplete.complete()).isFalse();
		// 159 결과로 옮겨도 그대로다(후처리에는 넘기지 않는다 — RESPONDED가 아님)
		var recorded = PostprocessModelStage.record(incomplete);
		assertThat(recorded.status()).isEqualTo("UNKNOWN");
		assertThat(recorded.responseBody()).isEqualTo(OK);
		assertThat(recorded.observedBytes()).isEqualTo(OK.length + 10L);
		assertThat(recorded.complete()).isFalse();

		Reply tooLarge = sender.reply(new RawOutcome(200, OK, RawFailure.RESPONSE_TOO_LARGE, null, 16L * 1024 * 1024 + 1, false));
		assertThat(tooLarge).extracting(Reply::status, Reply::errorCode, Reply::observedBytes, Reply::complete)
			.containsExactly("UNKNOWN", "RESPONSE_TOO_LARGE", 16L * 1024 * 1024 + 1, false);
		assertThat(sender.reply(new RawOutcome(null, null, RawFailure.TIMEOUT, null, 0, false)))
			.extracting(Reply::status, Reply::errorCode, Reply::body, Reply::complete).containsExactly("UNKNOWN", "TIMEOUT", null, false);
		assertThat(sender.reply(new RawOutcome(null, null, RawFailure.CALL_FAILED, null, 0, false)))
			.extracting(Reply::status, Reply::errorCode).containsExactly("UNKNOWN", "CALL_FAILED");
		// 완전 수신 응답은 RESPONDED이고 수신 크기 = 본문 길이
		var ok = PostprocessModelStage.record(sender.reply(new RawOutcome(200, OK, null, null, OK.length, true)));
		assertThat(ok.status()).isEqualTo("RESPONDED");
		assertThat(ok.observedBytes()).isEqualTo((long) OK.length);
		assertThat(ok.complete()).isTrue();
		// 송신기가 RESPONDED라고 해도 끝까지 받지 못했으면 159에는 RESPONDED로 남기지 않는다
		assertThat(PostprocessModelStage.record(new Reply("RESPONDED", 200, OK, null, null, null, null, null, OK.length + 1L, false)))
			.extracting(r -> r.status() + ":" + r.errorCode()).isEqualTo("UNKNOWN:RESPONSE_INCOMPLETE");
	}

	@Test
	void 송신_전_연결_실패와_429는_FAILED_그_밖의_HTTP_오류는_UNKNOWN() {
		assertThat(sender.reply(new RawOutcome(null, null, RawFailure.CONNECTION_FAILED, null, 0, false)))
			.extracting(Reply::status, Reply::errorCode).containsExactly("FAILED", "CONNECTION_FAILED");
		byte[] err = "{\"error\":{}}".getBytes(StandardCharsets.UTF_8);
		assertThat(sender.reply(new RawOutcome(429, err, RawFailure.HTTP_ERROR, java.time.Duration.ofSeconds(3), err.length, true)))
			.extracting(Reply::status, Reply::errorCode).containsExactly("FAILED", "HTTP_429");
		assertThat(sender.reply(new RawOutcome(500, err, RawFailure.HTTP_ERROR, null, err.length, true)))
			.extracting(Reply::status, Reply::errorCode).containsExactly("UNKNOWN", "HTTP_500");
		assertThat(sender.reply(new RawOutcome(400, err, RawFailure.HTTP_ERROR, null, err.length, true)))
			.extracting(Reply::status, Reply::errorCode).containsExactly("UNKNOWN", "HTTP_400");
	}

	@Test
	void 검증한_모델_요청_바이트를_그대로_보내고_원응답을_돌려받는다() throws Exception {
		JsonNode next;
		try (InputStream in = Objects.requireNonNull(getClass()
			.getResourceAsStream("/contracts/ai-structuring-v2/normal/01.response.json"))) {
			next = json.readTree(in).get("nextModelRequest");
		}
		StructuringModelRequest model = StructuringModelRequest.prepare(next);
		RestClient.Builder builder = RestClient.builder().baseUrl("https://gms.example.test");
		MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
		server.expect(requestTo("https://gms.example.test/responses")).andExpect(method(HttpMethod.POST))
			.andExpect(content().bytes(model.bytes()))
			.andRespond(withSuccess(OK, MediaType.APPLICATION_JSON));
		server.expect(requestTo("https://gms.example.test/responses"))
			.andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
		GmsNoticeModelSender real = new GmsNoticeModelSender(new GmsResponsesClient(builder.build(), "k", json), json);

		Reply reply = real.send(model);
		assertThat(reply.status()).isEqualTo("RESPONDED");
		assertThat(StructuringModelRequest.sha256(reply.body())).isEqualTo(StructuringModelRequest.sha256(OK));
		assertThat(real.send(model)).extracting(Reply::status, Reply::errorCode).containsExactly("FAILED", "HTTP_429");
		server.verify();
	}
}

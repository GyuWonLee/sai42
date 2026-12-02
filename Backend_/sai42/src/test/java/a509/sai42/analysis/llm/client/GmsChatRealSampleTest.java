package a509.sai42.analysis.llm.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.llm.api.ChatCompletionGateway.ChatRequest;
import a509.sai42.analysis.llm.config.LlmAssessmentProperties;

/**
 * GMS {@code /chat/completions} 실응답 표본(AI·인프라 11-12 전달, {@code contracts/gms-real-samples}).
 * 합성 시험({@link GmsChatCompletionClientTest})이 가정한 응답 모양이 실제 응답과 같은지 확인한다.
 * <ul>
 *   <li>200 {@code stop}: 실제 응답의 추가 칸({@code refusal}·{@code annotations}·{@code service_tier}·토큰 세부)이 있어도 내용·모델·토큰을 읽는다.</li>
 *   <li>400: 게이트웨이가 공급자 오류를 감싼 본문. 요청 형식 오류라 거절({@code PROVIDER_REJECTED})이고 다시 보내지 않으며, 오류 원문을 메시지에 싣지 않는다.
 *       BE3 요청에는 {@code temperature}를 넣지 않으므로 이 오류는 운영 경로에서 나지 않는다(요청 모양도 함께 확인).</li>
 * </ul>
 */
class GmsChatRealSampleTest {

	RestClient.Builder builder = RestClient.builder();
	MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
	LlmAssessmentProperties properties = new LlmAssessmentProperties(true, "https://gms.test", "/v1/chat/completions", "secret-key",
		"gpt-6.1-sol", Duration.ofSeconds(5), 256, 500, 20, 20, "GMS");
	a509.sai42.analysis.llm.persistence.AssessmentWireStore wire = org.mockito.Mockito.mock(
		a509.sai42.analysis.llm.persistence.AssessmentWireStore.class, org.mockito.Mockito.CALLS_REAL_METHODS);
	GmsChatCompletionClient client = new GmsChatCompletionClient(builder.baseUrl(properties.baseUrl()).build(), properties, wire);

	static String sample(String name) throws IOException {
		try (InputStream in = GmsChatRealSampleTest.class.getResourceAsStream("/contracts/gms-real-samples/" + name)) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	ChatRequest request() {
		return new ChatRequest(AssessmentFailure.Stage.SCORING, UUID.randomUUID(), "gpt-6.1-sol", "system rules", "### DATA\n{}",
			"scoring-response-v2", 256);
	}

	@Test
	void 실제_200_stop_응답에서_내용_모델_토큰_요청_ID를_읽는다() throws IOException {
		server.expect(requestTo("https://gms.test/v1/chat/completions"))
			.andExpect(jsonPath("$.temperature").doesNotExist())
			.andRespond(withSuccess(sample("chat-200-stop.json"), MediaType.APPLICATION_JSON));

		var completion = client.complete(request());

		assertEquals("{\"ok\":true,\"stage\":\"SCORING\"}", completion.text());
		assertEquals("gpt-6.1-sol", completion.modelVersion());
		assertEquals(33, completion.promptTokens());
		assertEquals("chatcmpl-EicCVZu1XYZt7lE2MTw8ZfJQL2fX0", completion.providerRequestId());
		server.verify();
	}

	@Test
	void 실제_400_응답은_다시_보내지_않는_거절이고_오류_원문을_싣지_않는다() throws IOException {
		server.expect(requestTo("https://gms.test/v1/chat/completions"))
			.andRespond(withStatus(HttpStatus.BAD_REQUEST).contentType(MediaType.APPLICATION_JSON).body(sample("chat-400-temperature-unsupported.json")));

		var failure = assertThrows(AssessmentFailure.class, () -> client.complete(request()));

		assertEquals(AssessmentFailure.Kind.PROVIDER_REJECTED, failure.kind());
		assertFalse(failure.getMessage().contains("temperature"), "공급자 오류 원문은 실패 메시지에 싣지 않는다");
		server.verify(); // 한 번만 보냈다(재시도 없음)
	}
}

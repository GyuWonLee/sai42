package a509.sai42.integration.ai.structuring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import a509.sai42.notice.structuring.PostprocessRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * AI 구조화 후처리 호출을 Mock HTTP로 검증한다. 고정 자료는 AI 11-09 계약 표본
 * ({@code contract/postprocess-v1}, 합성 예시)을 그대로 쓴다. 실제 AI 주소 호출 없음.
 */
class StructuringPostprocessApiClientTest {

	private static final String BASE = "https://ai.example.test";
	private static final String TOKEN = "test-internal-token";
	private static final String URL = BASE + "/internal/v1/structuring/postprocess";

	private final JsonMapper jsonMapper = JsonMapper.builder().build();
	private MockRestServiceServer server;
	private StructuringPostprocessApiClient client;

	@BeforeEach
	void setUp() {
		RestClient.Builder builder = RestClient.builder().baseUrl(BASE);
		server = MockRestServiceServer.bindTo(builder).build();
		client = new StructuringPostprocessApiClient(builder.build(), TOKEN, jsonMapper);
	}

	@Test
	void 요청_객체를_계약_표본과_같은_JSON으로_보내고_FINAL_응답을_트리_그대로_돌려준다() throws IOException {
		String requestJson = fixture("02-final.request.json");
		PostprocessRequest request = jsonMapper.readValue(requestJson, PostprocessRequest.class);
		server.expect(requestTo(URL)).andExpect(method(HttpMethod.POST))
			.andExpect(header("Authorization", "Bearer " + TOKEN))
			.andExpect(content().json(requestJson))
			.andRespond(withSuccess(fixture("02-final.response.json"), MediaType.APPLICATION_JSON));

		JsonNode response = client.postprocess(request);

		assertThat(response.path("responsePhase").asString()).isEqualTo("FINAL");
		assertThat(response).isEqualTo(jsonMapper.readTree(fixture("02-final.response.json")));
		server.verify();
	}

	@Test
	void AI_오류_응답은_코드와_재시도_정보를_예외로_옮기고_본문은_메시지에_넣지_않는다() {
		server.expect(requestTo(URL)).andRespond(withStatus(HttpStatus.UNPROCESSABLE_ENTITY)
			.contentType(MediaType.APPLICATION_JSON)
			.body("{\"success\":false,\"error\":{\"code\":\"UNSUPPORTED_SCHEMA_MAJOR\",\"retryable\":false,\"message\":\"secret detail\"}}"));

		StructuringApiException e = catchThrowableOfType(StructuringApiException.class,
			() -> client.postprocess(java.util.Map.of("postprocessSchemaMajor", 9)));

		assertThat(e.httpStatus()).isEqualTo(422);
		assertThat(e.code()).isEqualTo("UNSUPPORTED_SCHEMA_MAJOR");
		assertThat(e.retryable()).isFalse();
		assertThat(e.getMessage()).doesNotContain("secret detail");
	}

	@Test
	void 해석할_수_없는_오류_본문과_객체가_아닌_성공_본문은_구분된_코드로_실패한다() {
		server.expect(requestTo(URL)).andRespond(withStatus(HttpStatus.BAD_GATEWAY).body("<html>bad gateway</html>"));
		StructuringApiException gateway = catchThrowableOfType(StructuringApiException.class,
			() -> client.postprocess(java.util.Map.of()));
		assertThat(gateway.httpStatus()).isEqualTo(502);
		assertThat(gateway.code()).isEqualTo(StructuringApiException.UNRECOGNIZED_ERROR);
		assertThat(gateway.retryable()).isNull();

		server.reset();
		server.expect(requestTo(URL)).andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));
		StructuringApiException invalid = catchThrowableOfType(StructuringApiException.class,
			() -> client.postprocess(java.util.Map.of()));
		assertThat(invalid.code()).isEqualTo(StructuringApiException.INVALID_RESPONSE);
	}

	private static String fixture(String name) throws IOException {
		try (InputStream in = StructuringPostprocessApiClientTest.class.getResourceAsStream("/contract/postprocess-v1/" + name)) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}
}

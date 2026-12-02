package a509.sai42.notice.structuring;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** GMS 응답을 다음 후처리 요청에 받은 그대로 싣는지(다시 직렬화해 숫자 표기가 바뀌지 않는지). */
class PostprocessRawJsonTest {

	private final JsonMapper json = JsonMapper.builder().build();

	private static byte[] utf8(String s) {
		return s.getBytes(StandardCharsets.UTF_8);
	}

	@Test
	void GMS_응답은_숫자_표기와_키_순서를_바꾸지_않고_그대로_실린다() {
		String body = "{\"z\":1.10,\"a\":12345678901234567890123,\"f\":0.1000000000000000055511151231257827,\"e\":1e5,\"k\":\"한글\"}";
		JsonNode raw = PostprocessModelStage.rawJson(json, utf8(body));
		var input = new PostprocessRequest.StageInput("RESPONDED", null, "a".repeat(64), raw);

		String written = json.writeValueAsString(input);

		assertThat(written).contains("\"response\":" + body);
	}

	@Test
	void JSON_객체가_아니거나_뒤에_다른_값이_있으면_받지_않는다() {
		assertThat(PostprocessModelStage.rawJson(json, utf8("[1,2]"))).isNull();
		assertThat(PostprocessModelStage.rawJson(json, utf8("{\"a\":1} {\"b\":2}"))).isNull();
		assertThat(PostprocessModelStage.rawJson(json, utf8("{\"a\":"))).isNull();
		assertThat(PostprocessModelStage.rawJson(json, utf8("{\"a\":1}"))).isNotNull();
		assertThat(PostprocessModelStage.rawJson(json, null)).isNull();
	}
}

package a509.sai42.analysis.taskfit.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

/**
 * Python json.dumps(ensure_ascii=False, sort_keys=True, separators=(",",":")) 바이트와 같은지(AI 1.2 계약). 출처별 실제 표본 대조는
 * {@link TaskMatchWireContractTest}가 한다. 여기서는 표본에 없는 경계(제어 문자, 보조 평면 키 정렬, 실수·짝 없는 서로게이트)를 본다.
 */
class TaskMatchWireBytesTest {

	final JsonMapper json = new JsonMapper();

	String wire(String jsonText) {
		return new String(TaskMatchWireBytes.of(json.readTree(jsonText)), StandardCharsets.UTF_8);
	}

	@Test
	void 키를_코드_포인트_순서로_정렬하고_공백_없이_쓴다() {
		assertThat(wire("{\"b\":1,\"a\":[3,1],\"c\":{\"z\":true,\"y\":null}}")).isEqualTo("{\"a\":[3,1],\"b\":1,\"c\":{\"y\":null,\"z\":true}}");
		// UTF-16 단위로는 U+FF21(Ａ)이 보조 평면 문자보다 뒤지만, 코드 포인트로는 앞이다(Python 순서)
		String supplementary = new String(Character.toChars(0x1F600));
		assertThat(wire("{\"" + supplementary + "\":1,\"Ａ\":2}")).isEqualTo("{\"Ａ\":2,\"" + supplementary + "\":1}");
	}

	@Test
	void 따옴표_역슬래시_제어_문자만_이스케이프하고_한글과_슬래시는_그대로_쓴다() {
		assertThat(wire("{\"t\":\"한글/\\\"q\\\" \\\\ \\n\\t\\u0001\\u001f \"}"))
			.isEqualTo("{\"t\":\"한글/\\\"q\\\" \\\\ \\n\\t\\u0001\\u001f \"}");
	}

	@Test
	void 실수와_짝_없는_서로게이트는_보내기_전에_거절한다() {
		assertThatThrownBy(() -> wire("{\"x\":0.5}")).isInstanceOf(IllegalArgumentException.class);
		var node = json.createObjectNode().put("t", "\uD800");
		assertThatThrownBy(() -> TaskMatchWireBytes.of(node)).isInstanceOf(IllegalArgumentException.class);
	}
}

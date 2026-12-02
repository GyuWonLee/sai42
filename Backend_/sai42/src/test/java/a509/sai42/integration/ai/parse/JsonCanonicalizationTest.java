package a509.sai42.integration.ai.parse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * RFC 8785 숫자·문자열·키 순서 규칙. RFC 8785 부록의 숫자 예시와 ECMAScript Number::toString 기준값으로 확인한다.
 */
class JsonCanonicalizationTest {

	@Test
	void 숫자는_ECMAScript_최단_표현으로_쓴다() {
		assertThat(JsonCanonicalization.number(60.0)).isEqualTo("60");
		assertThat(JsonCanonicalization.number(82.19999694824219)).isEqualTo("82.19999694824219");
		assertThat(JsonCanonicalization.number(-0.0)).isEqualTo("0");
		assertThat(JsonCanonicalization.number(1e21)).isEqualTo("1e+21");
		assertThat(JsonCanonicalization.number(1e20)).isEqualTo("100000000000000000000");
		assertThat(JsonCanonicalization.number(1e-7)).isEqualTo("1e-7");
		assertThat(JsonCanonicalization.number(0.000001)).isEqualTo("0.000001");
		assertThat(JsonCanonicalization.number(333333333.3333333)).isEqualTo("333333333.3333333");
		assertThat(JsonCanonicalization.number(4.50)).isEqualTo("4.5");
		assertThat(JsonCanonicalization.number(2e-3)).isEqualTo("0.002");
		assertThat(JsonCanonicalization.number(-1.5e-10)).isEqualTo("-1.5e-10");
		assertThat(JsonCanonicalization.number(9007199254740992.0)).isEqualTo("9007199254740992");
		assertThatThrownBy(() -> JsonCanonicalization.number(Double.NaN)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 키는_UTF16_순서이고_문자열은_정규화하지_않으며_필수_이스케이프만_한다() {
		Map<String, Object> value = new LinkedHashMap<>();
		value.put("b", "é\n\u0001/한");
		value.put("a", List.of(1, true));
		value.put("가", null);
		value.put("B", 1.0);

		assertThat(new String(JsonCanonicalization.canonicalize(value), StandardCharsets.UTF_8))
			.isEqualTo("{\"B\":1,\"a\":[1,true],\"b\":\"é\\n\\u0001/한\",\"가\":null}");
	}
}

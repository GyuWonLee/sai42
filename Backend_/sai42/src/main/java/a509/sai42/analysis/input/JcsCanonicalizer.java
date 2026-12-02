package a509.sai42.analysis.input;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.TreeMap;

import a509.sai42.common.idempotency.RequestHasher;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * BE3 전체 고정 봉투용 RFC 8785(JCS) 정규화(§10, 초안 {@code be3-fixed-input/v1}).
 * <p>JSON 숫자는 정수만 받는다(|n| ≤ 2^53−1). 실수·지수 표기는 거절하므로 ECMAScript 숫자 직렬화가 필요 없고, AI canonicalizer의
 * {@code 1e21} 제한과도 충돌하지 않는다. 소수는 봉투 규칙에서 문자열로 쓴다. 키는 UTF-16 코드 단위 순서(Java {@link String#compareTo}),
 * 문자열은 ECMAScript {@code JSON.stringify}와 같은 이스케이프(제어문자는 소문자 {@code \\u00xx})이며 짝 없는 서로게이트는 거절한다.
 * <p>BE2 R 봉인·P 지문·AI {@code resultContentSha256}과는 다른 규칙이다. 그 해시들은 문자열 원문으로만 봉투에 들어간다.
 */
public final class JcsCanonicalizer {

	static final BigInteger MAX_SAFE = BigInteger.valueOf(9007199254740991L);

	private static final JsonMapper STRICT = JsonMapper.builder()
		.enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
		.enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
		.build();

	private JcsCanonicalizer() {
	}

	/** 중복 키·뒤따르는 토큰을 거절하며 읽는다. */
	public static JsonNode parse(String text) {
		try {
			return STRICT.readTree(text);
		} catch (RuntimeException ex) {
			throw new IllegalArgumentException("Invalid JSON for canonicalization", ex);
		}
	}

	public static String canonicalize(JsonNode node) {
		StringBuilder out = new StringBuilder();
		write(out, node);
		return out.toString();
	}

	public static String sha256(JsonNode node) {
		return RequestHasher.sha256(canonicalize(node).getBytes(StandardCharsets.UTF_8));
	}

	private static void write(StringBuilder out, JsonNode node) {
		if (node == null || node.isMissingNode()) throw new IllegalArgumentException("Missing value");
		if (node.isNull()) out.append("null");
		else if (node.isBoolean()) out.append(node.booleanValue());
		else if (node.isNumber()) {
			if (!node.isIntegralNumber()) throw new IllegalArgumentException("Only integers are allowed; use decimal strings");
			BigInteger value = node.bigIntegerValue();
			if (value.abs().compareTo(MAX_SAFE) > 0) throw new IllegalArgumentException("Integer outside ±(2^53-1)");
			out.append(value);
		} else if (node.isString()) string(out, node.asString());
		else if (node.isArray()) {
			out.append('[');
			boolean first = true;
			for (JsonNode element : node) {
				if (!first) out.append(',');
				first = false;
				write(out, element);
			}
			out.append(']');
		} else if (node.isObject()) {
			Map<String, JsonNode> sorted = new TreeMap<>();
			for (var entry : node.properties()) sorted.put(entry.getKey(), entry.getValue());
			out.append('{');
			boolean first = true;
			for (var entry : sorted.entrySet()) {
				if (!first) out.append(',');
				first = false;
				string(out, entry.getKey());
				out.append(':');
				write(out, entry.getValue());
			}
			out.append('}');
		} else throw new IllegalArgumentException("Unsupported JSON value: " + node.getNodeType());
	}

	private static void string(StringBuilder out, String value) {
		out.append('"');
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			switch (c) {
				case '"' -> out.append("\\\"");
				case '\\' -> out.append("\\\\");
				case '\b' -> out.append("\\b");
				case '\f' -> out.append("\\f");
				case '\n' -> out.append("\\n");
				case '\r' -> out.append("\\r");
				case '\t' -> out.append("\\t");
				default -> {
					if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
					else if (Character.isHighSurrogate(c)) {
						if (i + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(i + 1)))
							throw new IllegalArgumentException("Lone surrogate");
						out.append(c).append(value.charAt(++i));
					} else if (Character.isLowSurrogate(c)) throw new IllegalArgumentException("Lone surrogate");
					else out.append(c);
				}
			}
		}
		out.append('"');
	}
}

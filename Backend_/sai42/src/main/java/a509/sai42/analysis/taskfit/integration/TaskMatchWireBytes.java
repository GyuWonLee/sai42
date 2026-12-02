package a509.sai42.analysis.taskfit.integration;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import tools.jackson.databind.JsonNode;

/**
 * 9.6 {@code task-match-1.2}의 GMS 송신 바이트(AI 계약 "SHA 정의와 실제 송신", 11-10). AI가 준 {@code wireRequestSha256}은
 * 이 바이트의 SHA-256이고, BE3는 같은 바이트를 만들어 실제로 보낸다. 기준은 Python
 * json.dumps(obj, ensure_ascii=False, sort_keys=True, separators=(",", ":"), allow_nan=False).encode("utf-8")다.
 * <ul>
 *   <li>객체 키는 코드 포인트 순서로 정렬하고 배열 순서는 그대로 둔다. 공백·개행·BOM이 없다.</li>
 *   <li>문자열은 {@code "}·{@code \}와 제어 문자(U+0000~U+001F)만 이스케이프한다. 제어 문자는 {@code \n \r \t \b \f}, 그 밖은 소문자
 *       16진수 네 자리 유니코드 이스케이프다. 비ASCII·{@code /}·U+2028/2029는 그대로 UTF-8로 쓴다. 짝 없는 서로게이트는 UTF-8로 쓸 수 없어 거절한다.</li>
 *   <li>숫자는 정수만 받는다. Python 실수 표기와 맞추는 규칙이 계약에 없어 실수가 오면 거절한다(송신 전에 멈춤).</li>
 * </ul>
 */
public final class TaskMatchWireBytes {

	private TaskMatchWireBytes() {
	}

	public static byte[] of(JsonNode node) {
		StringBuilder out = new StringBuilder();
		write(node, out);
		return out.toString().getBytes(StandardCharsets.UTF_8);
	}

	private static void write(JsonNode node, StringBuilder out) {
		if (node == null || node.isNull()) {
			out.append("null");
		} else if (node.isObject()) {
			List<Map.Entry<String, JsonNode>> entries = new ArrayList<>(node.properties());
			entries.sort((a, b) -> compareCodePoints(a.getKey(), b.getKey()));
			out.append('{');
			for (int i = 0; i < entries.size(); i++) {
				if (i > 0) out.append(',');
				string(entries.get(i).getKey(), out);
				out.append(':');
				write(entries.get(i).getValue(), out);
			}
			out.append('}');
		} else if (node.isArray()) {
			out.append('[');
			for (int i = 0; i < node.size(); i++) {
				if (i > 0) out.append(',');
				write(node.get(i), out);
			}
			out.append(']');
		} else if (node.isString()) {
			string(node.asString(), out);
		} else if (node.isBoolean()) {
			out.append(node.asBoolean() ? "true" : "false");
		} else if (node.isIntegralNumber()) {
			out.append(node.bigIntegerValue().toString());
		} else {
			throw new IllegalArgumentException("Unsupported JSON value for task-match wire bytes: " + node.getNodeType());
		}
	}

	private static void string(String value, StringBuilder out) {
		out.append('"');
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			if (Character.isHighSurrogate(c)) {
				if (i + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(i + 1)))
					throw new IllegalArgumentException("Unpaired surrogate in task-match wire string");
				out.append(c).append(value.charAt(++i));
				continue;
			}
			if (Character.isLowSurrogate(c)) throw new IllegalArgumentException("Unpaired surrogate in task-match wire string");
			switch (c) {
				case '"' -> out.append("\\\"");
				case '\\' -> out.append("\\\\");
				case '\n' -> out.append("\\n");
				case '\r' -> out.append("\\r");
				case '\t' -> out.append("\\t");
				case '\b' -> out.append("\\b");
				case '\f' -> out.append("\\f");
				default -> {
					if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
					else out.append(c);
				}
			}
		}
		out.append('"');
	}

	/** Python 문자열 비교(코드 포인트 순서). Java {@link String#compareTo}는 UTF-16 단위라 보조 평면 문자에서 다르다. */
	static int compareCodePoints(String a, String b) {
		int i = 0;
		int j = 0;
		while (i < a.length() && j < b.length()) {
			int ca = a.codePointAt(i);
			int cb = b.codePointAt(j);
			if (ca != cb) return Integer.compare(ca, cb);
			i += Character.charCount(ca);
			j += Character.charCount(cb);
		}
		return Integer.compare(a.length() - i, b.length() - j);
	}
}

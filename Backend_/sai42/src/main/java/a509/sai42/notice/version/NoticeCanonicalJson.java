package a509.sai42.notice.version;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * 003 해시용 BE2 정규 JSON 직렬화와 SHA-256(ERD 2026-11-04 003 input_components_json 계약: "BE2 정규 JSON 규격").
 *
 * <p>규칙(74 보고서 12-1, 143 {@code acl-item-set-v1}의 직렬화 규칙과 같고 의미 객체는 003 전용):</p>
 * <ul>
 *   <li>객체 키는 재귀적으로 UTF-8 바이트 오름차순, 구분 공백 없음, 배열 순서 보존</li>
 *   <li>문자열·키는 CRLF·CR을 LF로 바꾸고 NFC로 정규화한 뒤 UTF-8 원문으로 쓴다. JSON 필수 이스케이프만 한다
 *       ({@code "}·{@code \}·{@code \b \f \n \r \t}, 그 밖의 U+0000~U+001F는 소문자 {@code \}{@code u00xx})</li>
 *   <li>JSON null과 빈 문자열을 구분한다. 정수는 10진 그대로, 그 밖의 숫자(소수·지수)는 규칙이 없어 거절한다</li>
 *   <li>해시는 직렬화한 UTF-8 바이트의 SHA-256 소문자 16진 64자</li>
 * </ul>
 *
 * <p>입력은 Jackson이 만든 일반 Java 값({@link Map}·{@link List}·String·정수·Boolean·null)이다. PostgreSQL {@code jsonb::text}와
 * 같다고 가정하지 않는다(키 정렬·공백이 다름).</p>
 */
public final class NoticeCanonicalJson {

	private NoticeCanonicalJson() {
	}

	public static byte[] serialize(Object value) {
		StringBuilder out = new StringBuilder();
		write(value, out);
		return out.toString().getBytes(StandardCharsets.UTF_8);
	}

	public static String sha256Hex(Object value) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(serialize(value)));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256을 쓸 수 없습니다.", e);
		}
	}

	private static void write(Object value, StringBuilder out) {
		switch (value) {
			case null -> out.append("null");
			case String text -> writeString(text, out);
			case Boolean bool -> out.append(bool);
			case Integer number -> out.append(number);
			case Long number -> out.append(number);
			case Short number -> out.append(number);
			case BigInteger number -> out.append(number);
			case Map<?, ?> map -> writeObject(map, out);
			case List<?> list -> {
				out.append('[');
				for (int i = 0; i < list.size(); i++) {
					if (i > 0) {
						out.append(',');
					}
					write(list.get(i), out);
				}
				out.append(']');
			}
			default -> throw new IllegalArgumentException("정규 JSON 규칙이 없는 값입니다: " + value.getClass().getName());
		}
	}

	private static void writeObject(Map<?, ?> map, StringBuilder out) {
		List<Map.Entry<byte[], Object>> entries = new ArrayList<>();
		List<String> keys = new ArrayList<>();
		for (Map.Entry<?, ?> entry : map.entrySet()) {
			if (!(entry.getKey() instanceof String key)) {
				throw new IllegalArgumentException("객체 키는 문자열이어야 합니다.");
			}
			String normalized = normalize(key);
			if (keys.contains(normalized)) {
				throw new IllegalArgumentException("정규화 뒤 같은 키가 둘 이상입니다: " + normalized);
			}
			keys.add(normalized);
			entries.add(Map.entry(normalized.getBytes(StandardCharsets.UTF_8), new Object[] {normalized, entry.getValue()}));
		}
		entries.sort((a, b) -> Arrays.compareUnsigned(a.getKey(), b.getKey()));
		out.append('{');
		for (int i = 0; i < entries.size(); i++) {
			if (i > 0) {
				out.append(',');
			}
			Object[] pair = (Object[]) entries.get(i).getValue();
			writeRaw((String) pair[0], out);
			out.append(':');
			write(pair[1], out);
		}
		out.append('}');
	}

	private static void writeString(String text, StringBuilder out) {
		writeRaw(normalize(text), out);
	}

	private static void writeRaw(String normalized, StringBuilder out) {
		out.append('"');
		for (int i = 0; i < normalized.length(); i++) {
			char c = normalized.charAt(i);
			switch (c) {
				case '"' -> out.append("\\\"");
				case '\\' -> out.append("\\\\");
				case '\b' -> out.append("\\b");
				case '\f' -> out.append("\\f");
				case '\n' -> out.append("\\n");
				case '\r' -> out.append("\\r");
				case '\t' -> out.append("\\t");
				default -> {
					if (c < 0x20) {
						out.append(String.format("\\u%04x", (int) c));
					} else {
						out.append(c);
					}
				}
			}
		}
		out.append('"');
	}

	private static String normalize(String text) {
		return Normalizer.normalize(text.replace("\r\n", "\n").replace('\r', '\n'), Normalizer.Form.NFC);
	}
}

package a509.sai42.integration.ai.parse;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * RFC 8785 JSON Canonicalization Scheme(JCS). AI 파싱 결과 봉투의 {@code resultContentSha256}("이 필드를 뺀 봉투의 JCS SHA-256")
 * 검증용이다. 003 해시용 BE2 정규 JSON({@code NoticeCanonicalJson}, NFC·LF 정규화 포함)과 규칙이 다르므로 섞어 쓰지 않는다.
 *
 * <ul>
 *   <li>객체 키는 UTF-16 코드 단위 순(Java {@link String#compareTo}), 공백 없음, 문자열 정규화 없음</li>
 *   <li>문자열 이스케이프는 ECMAScript JSON.stringify와 같다({@code "}·{@code \}·{@code \b \f \n \r \t}, 그 밖의 U+0000~U+001F는
 *       소문자 {@code \}{@code u00xx}, 그 밖은 원문)</li>
 *   <li>숫자는 ECMAScript Number::toString(최단 왕복 자릿수, 지수는 10^21 이상·10^-7 미만에서만)</li>
 * </ul>
 * 입력은 Jackson이 만든 일반 Java 값(Map·List·String·Number·Boolean·null)이다.
 */
public final class JsonCanonicalization {

	private JsonCanonicalization() {
	}

	public static byte[] canonicalize(Object value) {
		StringBuilder out = new StringBuilder();
		write(value, out);
		return out.toString().getBytes(StandardCharsets.UTF_8);
	}

	public static String sha256Hex(Object value) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonicalize(value)));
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
			case Double number -> out.append(number(number));
			case Float number -> out.append(number(number.doubleValue()));
			case BigDecimal number -> out.append(number(number.doubleValue()));
			case Map<?, ?> map -> {
				List<String> keys = new ArrayList<>();
				for (Object key : map.keySet()) {
					if (!(key instanceof String text)) {
						throw new IllegalArgumentException("객체 키는 문자열이어야 합니다.");
					}
					keys.add(text);
				}
				keys.sort(String::compareTo);
				out.append('{');
				for (int i = 0; i < keys.size(); i++) {
					if (i > 0) {
						out.append(',');
					}
					writeString(keys.get(i), out);
					out.append(':');
					write(map.get(keys.get(i)), out);
				}
				out.append('}');
			}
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
			default -> throw new IllegalArgumentException("JSON 값이 아닙니다: " + value.getClass().getName());
		}
	}

	/** ECMAScript Number::toString. */
	static String number(double value) {
		if (Double.isNaN(value) || Double.isInfinite(value)) {
			throw new IllegalArgumentException("JSON에 쓸 수 없는 숫자입니다: " + value);
		}
		if (value == 0) {
			return "0";
		}
		// Double.toString(JDK 19+)은 최단 왕복 자릿수를 낸다. 그 자릿수를 ECMAScript 형식으로 다시 배치한다
		BigDecimal decimal = new BigDecimal(Double.toString(Math.abs(value))).stripTrailingZeros();
		String digits = decimal.unscaledValue().toString();
		int k = digits.length();
		int n = k - decimal.scale();
		StringBuilder out = new StringBuilder(value < 0 ? "-" : "");
		if (k <= n && n <= 21) {
			out.append(digits).append("0".repeat(n - k));
		} else if (0 < n && n <= 21) {
			out.append(digits, 0, n).append('.').append(digits, n, k);
		} else if (-6 < n && n <= 0) {
			out.append("0.").append("0".repeat(-n)).append(digits);
		} else {
			int exponent = n - 1;
			out.append(digits.charAt(0));
			if (k > 1) {
				out.append('.').append(digits, 1, k);
			}
			out.append('e').append(exponent < 0 ? '-' : '+').append(Math.abs(exponent));
		}
		return out.toString();
	}

	private static void writeString(String text, StringBuilder out) {
		out.append('"');
		for (int i = 0; i < text.length(); i++) {
			char c = text.charAt(i);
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
}

package a509.sai42.common.logging;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 로그·예외 메시지·api_call 기록에 비밀값이 남지 않게 가린다.
 * 공공데이터 API는 인증키를 URL 쿼리에 넣으므로 URL과 응답 본문 텍스트도 같은 규칙으로 가린다.
 */
public class SensitiveDataMasker {

	public static final String MASK = "****";

	// 외부 API 인증키, S3·local 서명 URL 인증 쿼리
	public static final List<String> DEFAULT_QUERY_PARAMS = List.of(
		"serviceKey", "crtfc_key", "crtfcKey", "accessKey", "access_key", "apiKey", "api_key", "apprvKey", "apprv_key",
		"X-Amz-Signature", "X-Amz-Credential", "X-Amz-Security-Token", "signature");

	public static final List<String> DEFAULT_HEADERS = List.of(
		"Authorization", "Proxy-Authorization", "Cookie", "Set-Cookie");

	private final Set<String> queryParams;
	private final Set<String> headers;
	private final Pattern queryPattern;

	public SensitiveDataMasker(List<String> queryParams, List<String> headers) {
		this.queryParams = lowerCase(queryParams);
		this.headers = lowerCase(headers);
		String names = queryParams.stream().map(Pattern::quote).collect(Collectors.joining("|"));
		// name=value 형태. 이름은 대소문자를 구분하지 않는다(serviceKey·ServiceKey 모두 가림).
		this.queryPattern = Pattern.compile("(?i)(?<![\\w-])(" + names + ")=([^&\\s\"'<>]*)");
	}

	public static SensitiveDataMasker defaults() {
		return new SensitiveDataMasker(DEFAULT_QUERY_PARAMS, DEFAULT_HEADERS);
	}

	/**
	 * URL·응답 본문·예외 메시지 안의 비밀 쿼리 값을 가린다.
	 */
	public String maskText(String text) {
		if (text == null || text.isEmpty()) {
			return text;
		}
		Matcher matcher = queryPattern.matcher(text);
		StringBuilder masked = new StringBuilder();
		while (matcher.find()) {
			matcher.appendReplacement(masked, Matcher.quoteReplacement(matcher.group(1) + "=" + MASK));
		}
		matcher.appendTail(masked);
		return masked.toString();
	}

	public String maskHeader(String name, String value) {
		return isSensitiveHeader(name) ? MASK : value;
	}

	public boolean isSensitiveHeader(String name) {
		return name != null && headers.contains(name.toLowerCase(Locale.ROOT));
	}

	public boolean isSensitiveParam(String name) {
		return name != null && queryParams.contains(name.toLowerCase(Locale.ROOT));
	}

	/**
	 * 요청 파라미터에서 인증키를 뺀다. api_call.request_params_json은 키 이름 자체를 금지한다(ERD 041 CHECK).
	 */
	public <V> Map<String, V> withoutSensitiveParams(Map<String, V> params) {
		Map<String, V> result = new LinkedHashMap<>();
		params.forEach((name, value) -> {
			if (!isSensitiveParam(name) && !isSensitiveHeader(name)) {
				result.put(name, value);
			}
		});
		return result;
	}

	private static Set<String> lowerCase(List<String> values) {
		return values.stream().map(value -> value.toLowerCase(Locale.ROOT)).collect(Collectors.toUnmodifiableSet());
	}
}

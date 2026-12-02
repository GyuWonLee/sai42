package a509.sai42.integration.procurement.notice;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 예외 메시지·예외 원인·원문 응답에서 서비스키를 가린다.
 *
 * <p>Spring이 예외 메시지의 URL에서 쿼리스트링을 빼 주는 동작에 의존하지 않기 위해 둔다.
 * 키 원문과 URL 인코딩 형태, 그리고 {@code serviceKey=...} 형태의 쿼리 파라미터를 모두 가린다.</p>
 *
 * <p>공통 마스킹 유틸이 생기면 그쪽으로 옮길 후보다. 지금은 나라장터 연동 안에서만 쓴다.</p>
 */
final class SensitiveValueMasker {

	static final String MASK = "****";

	private static final Pattern SERVICE_KEY_PARAM =
			Pattern.compile("(?i)(service_?key=)[^&\\s\"'<>]+");
	private static final int MAX_CAUSE_DEPTH = 16;

	private final List<String> secretForms;

	SensitiveValueMasker(String secret) {
		Set<String> forms = new LinkedHashSet<>();
		if (secret != null && !secret.isBlank()) {
			forms.add(secret);
			forms.add(URLEncoder.encode(secret, StandardCharsets.UTF_8));
			forms.add(URLEncoder.encode(secret, StandardCharsets.UTF_8).replace("+", "%20"));
		}
		this.secretForms = List.copyOf(forms);
	}

	String mask(String text) {
		if (text == null || text.isEmpty()) {
			return text;
		}
		String masked = text;
		for (String form : secretForms) {
			masked = masked.replace(form, MASK);
		}
		// 그룹 1(파라미터 이름)은 남기고 값만 가린다. MASK에는 치환 특수문자가 없다.
		return SERVICE_KEY_PARAM.matcher(masked).replaceAll("$1" + Matcher.quoteReplacement(MASK));
	}

	/**
	 * 예외 원인 체인 전체를 메시지만 가린 사본으로 바꾼다. 스택 프레임은 원본을 그대로 유지한다.
	 * suppressed 예외는 옮기지 않는다.
	 */
	Throwable maskCauseChain(Throwable throwable) {
		return copy(throwable, Collections.newSetFromMap(new IdentityHashMap<>()), 0);
	}

	private Throwable copy(Throwable original, Set<Throwable> visited, int depth) {
		if (original == null || depth >= MAX_CAUSE_DEPTH || !visited.add(original)) {
			return null;
		}
		Throwable maskedCause = copy(original.getCause(), visited, depth + 1);
		MaskedCause masked = new MaskedCause(
				original.getClass().getName() + ": " + mask(String.valueOf(original.getMessage())), maskedCause);
		masked.setStackTrace(original.getStackTrace());
		return masked;
	}

	/** 민감값을 가린 예외 원인 사본. 원래 예외 타입명은 메시지 앞에 남긴다. */
	static final class MaskedCause extends RuntimeException {

		private MaskedCause(String message, Throwable cause) {
			super(message, cause, false, true);
		}
	}
}

package a509.sai42.common.idempotency;

import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;

/**
 * 멱등 키 범위(API 명세 3.7): 호출 주체 + HTTP method + 정규화된 path + Idempotency-Key.
 *
 * @param callerId 로그인 사용자 ID. 가입 전 요청은 서버가 발급한 이메일 인증 challengeId
 */
public record IdempotencyScope(UUID callerId, String httpMethod, String normalizedPath, String key) {

	public static final String HEADER = "Idempotency-Key";

	// 클라이언트는 UUID 등 충분히 긴 임의 값을 보낸다. 제어 문자·공백은 거절한다.
	private static final Pattern KEY_FORMAT = Pattern.compile("^[A-Za-z0-9._:-]{8,128}$");

	public IdempotencyScope {
		Objects.requireNonNull(callerId, "callerId");
		Objects.requireNonNull(httpMethod, "httpMethod");
		Objects.requireNonNull(normalizedPath, "normalizedPath");
		Objects.requireNonNull(key, "key");
	}

	/**
	 * 헤더 값을 검증해 범위를 만든다. 멱등 키가 필수인 API(가입, 문서 업로드, 추출 확인, 준비 시작, 소속 확인 서류 제출)에서 쓴다.
	 */
	public static IdempotencyScope of(UUID callerId, String httpMethod, String requestPath, String headerValue) {
		if (headerValue == null || !KEY_FORMAT.matcher(headerValue).matches()) {
			throw new BusinessException(CommonErrorCode.INVALID_REQUEST,
				HEADER + " 헤더가 없거나 형식이 올바르지 않습니다.");
		}
		return new IdempotencyScope(callerId, httpMethod.toUpperCase(Locale.ROOT), normalizePath(requestPath),
			headerValue);
	}

	// 쿼리 제거, 중복·끝 슬래시 제거. 경로 변수(기업 ID 등)는 범위에 포함한다.
	static String normalizePath(String path) {
		String withoutQuery = path.split("\\?", 2)[0];
		String collapsed = withoutQuery.replaceAll("/{2,}", "/");
		if (collapsed.length() > 1 && collapsed.endsWith("/")) {
			collapsed = collapsed.substring(0, collapsed.length() - 1);
		}
		return collapsed;
	}
}

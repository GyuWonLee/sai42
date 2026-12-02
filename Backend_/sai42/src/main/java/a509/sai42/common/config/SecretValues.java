package a509.sai42.common.config;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 서명·HMAC 비밀값 기동 검사. 값을 모르면 위조할 수 없다는 점에 기대므로 길이만으로는 부족하다.
 * `.env.example`의 예시 값(`Your_...`)은 32바이트를 넘어도 공개된 값이라 거절한다.
 * 오류 메시지에는 값 자체를 넣지 않는다.
 */
public final class SecretValues {

	public static final int MIN_BYTES = 32;
	private static final String EXAMPLE_PREFIX = "your_";

	private SecretValues() {
	}

	/**
	 * @param name 환경 변수 이름(오류 메시지용)
	 */
	public static void require(String secret, String name) {
		if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < MIN_BYTES) {
			throw new IllegalStateException(name + "은 32바이트 이상이어야 합니다.");
		}
		if (secret.strip().toLowerCase(Locale.ROOT).startsWith(EXAMPLE_PREFIX)) {
			throw new IllegalStateException(name + "에 .env.example의 예시 값을 쓸 수 없습니다. "
				+ "직접 생성한 무작위 값(예: openssl rand -base64 48)을 넣어 주세요.");
		}
	}
}

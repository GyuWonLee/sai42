package a509.sai42.common.idempotency;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * 멱등 요청 동일성 판단용 해시. 본문 필드와 업로드 파일 내용 해시(SHA-256)를 함께 넣는다.
 * 키 순서와 무관하게 같은 값이면 같은 해시가 나오도록 정렬된 JSON으로 만든다.
 *
 * <pre>
 * String fileSha256 = RequestHasher.sha256(file.getInputStream()); // 저장 전에 계산하고, 저장 시에도 재사용한다
 * String hash = RequestHasher.builder()
 *     .add("body", request)
 *     .addFileHash("file", fileSha256)
 *     .build();
 * </pre>
 */
public final class RequestHasher {

	private static final JsonMapper CANONICAL_JSON = JsonMapper.builder()
		.enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
		.enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
		.build();

	private final Map<String, Object> parts = new TreeMap<>();

	private RequestHasher() {
	}

	public static RequestHasher builder() {
		return new RequestHasher();
	}

	public RequestHasher add(String name, Object value) {
		parts.put(name, value);
		return this;
	}

	public RequestHasher addFileHash(String name, String sha256Hex) {
		parts.put("file:" + name, sha256Hex);
		return this;
	}

	public String build() {
		return sha256(CANONICAL_JSON.writeValueAsBytes(parts));
	}

	public static String sha256(byte[] bytes) {
		MessageDigest digest = newDigest();
		return HexFormat.of().formatHex(digest.digest(bytes));
	}

	public static String sha256(String text) {
		return sha256(text.getBytes(StandardCharsets.UTF_8));
	}

	/**
	 * 스트림을 끝까지 읽어 해시를 계산한다. 스트림은 호출한 쪽이 닫는다.
	 */
	public static String sha256(InputStream inputStream) {
		MessageDigest digest = newDigest();
		byte[] buffer = new byte[8192];
		try {
			int read;
			while ((read = inputStream.read(buffer)) != -1) {
				digest.update(buffer, 0, read);
			}
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		return HexFormat.of().formatHex(digest.digest());
	}

	private static MessageDigest newDigest() {
		try {
			return MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}
}

package a509.sai42.notice.attachment;

import java.util.Optional;
import java.util.regex.Pattern;

import a509.sai42.integration.storage.StorageArea;

/**
 * 007 {@code storage_uri}와 공고 첨부 저장 키의 변환.
 *
 * <p><b>형식은 BE1과 확정한 {@code notice-attachments/{key}}다(2026-11-03).</b> 키({@code FileStorage.newKey}: {@code yyyy/MM/{uuid}.{ext}})에는
 * 영역 접두사를 넣지 않고, 접두사는 {@code storage_uri}를 만들 때만 붙인다. 예약 행이 저장 키를 기억해야 정리 작업이
 * 지울 수 있으므로 이 한 곳에서만 만들고 읽는다.</p>
 *
 * <p>읽을 때는 {@link StorageArea#NOTICE_ATTACHMENTS} 접두사와 저장 키 형식이 맞을 때만 키를 돌려준다.
 * 다른 영역(기업 문서·소속 확인 서류) 경로나 형식이 다른 값은 지우지 않도록 빈 값을 돌려준다.</p>
 */
public final class NoticeAttachmentStorageLocation {

	static final StorageArea AREA = StorageArea.NOTICE_ATTACHMENTS;
	static final String URI_PREFIX = AREA.prefix() + "/";
	// FileStorage.newKey 형식: yyyy/MM/{uuid}.{ext}
	private static final Pattern KEY = Pattern.compile(
		"^\\d{4}/\\d{2}/[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\.[a-z0-9]{1,10}$");

	private NoticeAttachmentStorageLocation() {
	}

	public static String toStorageUri(String key) {
		if (key == null || !KEY.matcher(key).matches()) {
			throw new IllegalArgumentException("공고 첨부 저장 키 형식이 아닙니다.");
		}
		return URI_PREFIX + key;
	}

	public static Optional<String> keyOf(String storageUri) {
		if (storageUri == null || !storageUri.startsWith(URI_PREFIX)) {
			return Optional.empty();
		}
		String key = storageUri.substring(URI_PREFIX.length());
		return KEY.matcher(key).matches() ? Optional.of(key) : Optional.empty();
	}
}

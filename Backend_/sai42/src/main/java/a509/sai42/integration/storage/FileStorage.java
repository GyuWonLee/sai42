package a509.sai42.integration.storage;

import java.io.InputStream;
import java.net.URI;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

import a509.sai42.common.entity.IdGenerator;

/**
 * 파일 저장소 공통 인터페이스. 기업 문서 업로드와 공고 첨부가 함께 쓴다.
 * local은 로컬 폴더(LocalFileStorage), dev·prod는 S3 호환 구현을 저장소 지급 후 추가한다.
 *
 * 사용 순서:
 * 1. key = FileStorage.newKey(area, "pdf") 로 키를 정하고 업로드 intent(영역·키·시각)를 DB에 먼저 기록한다.
 * 2. store(...)로 저장한다. DB에 연결되지 않은 파일은 intent 기준 정리 작업이 지운다.
 * 3. 삭제는 DB 접근 차단을 먼저 커밋한 뒤 delete(...)를 호출한다(파기 3단계).
 */
public interface FileStorage {

	Pattern EXTENSION = Pattern.compile("^[a-z0-9]{1,10}$");

	/**
	 * 같은 키가 이미 있으면 덮어쓰지 않고 예외를 던진다.
	 */
	StoredFile store(StorageArea area, String key, InputStream content, String contentType);

	/**
	 * 스트림은 호출한 쪽이 닫는다. 없으면 StoredObjectNotFoundException.
	 */
	InputStream open(StorageArea area, String key);

	boolean exists(StorageArea area, String key);

	/**
	 * 이미 없으면 false. 실패하면 예외를 던지고, 호출한 쪽이 재시도 작업으로 남긴다.
	 */
	boolean delete(StorageArea area, String key);

	/**
	 * AI 서비스에 넘길 짧은 만료의 읽기 전용 URL(API 명세 9.1). 소속 확인 서류 영역은 발급하지 않는다.
	 * URL 원문은 로그에 남기지 않는다(서명 쿼리는 마스킹 대상).
	 */
	default URI createSignedReadUrl(StorageArea area, String key, Duration ttl) {
		return createSignedReadUrl(area, key, ttl, null);
	}

	/** 다운로드 응답의 Content-Disposition을 URL 서명에 포함한다. null이면 기존 읽기 응답을 사용한다. */
	URI createSignedReadUrl(StorageArea area, String key, Duration ttl, String contentDisposition);

	/**
	 * 영역 안의 새 키: yyyy/MM/{uuid}.{확장자}. 원래 파일명은 키에 넣지 않는다.
	 */
	static String newKey(StorageArea area, String extension) {
		String normalized = extension.toLowerCase(Locale.ROOT);
		if (!EXTENSION.matcher(normalized).matches()) {
			throw new IllegalArgumentException("허용되지 않는 확장자: " + extension);
		}
		UUID id = IdGenerator.newId();
		LocalDate today = LocalDate.now(ZoneOffset.UTC);
		return "%d/%02d/%s.%s".formatted(today.getYear(), today.getMonthValue(), id, normalized);
	}
}

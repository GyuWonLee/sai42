package a509.sai42.integration.storage;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.regex.Pattern;

import org.springframework.web.util.UriComponentsBuilder;

/**
 * 로컬 폴더 저장소(local·임시 서버용). 경로는 {localRoot}/{영역 접두사}/{키}.
 * 서명 URL은 앱의 읽기 전용 경로(LocalSignedFileController)를 HMAC·만료 시각으로 서명해 만든다.
 */
public class LocalFileStorage implements FileStorage {

	// 키는 newKey 형식(yyyy/MM/uuid.ext) 또는 영숫자·-·_·.·/ 조합만 허용한다.
	private static final Pattern KEY_FORMAT = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]*(/[A-Za-z0-9][A-Za-z0-9._-]*)*$");
	static final String READ_PATH = "/internal/v1/files";

	private final Path root;
	private final LocalUrlSigner signer;
	private final FileStorageProperties properties;
	private final Clock clock;

	public LocalFileStorage(FileStorageProperties properties, LocalUrlSigner signer, Clock clock) {
		this.root = Path.of(properties.localRoot()).toAbsolutePath().normalize();
		this.signer = signer;
		this.properties = properties;
		this.clock = clock;
	}

	@Override
	public StoredFile store(StorageArea area, String key, InputStream content, String contentType) {
		Path target = resolve(area, key);
		Path temp = null;
		try {
			Files.createDirectories(target.getParent());
			temp = Files.createTempFile(target.getParent(), ".upload-", ".tmp");
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			long size;
			try (InputStream in = new DigestInputStream(content, digest);
				 OutputStream out = Files.newOutputStream(temp)) {
				size = in.transferTo(out);
			}
			publishWithoutReplace(temp, target);
			return new StoredFile(area, key, size, HexFormat.of().formatHex(digest.digest()), contentType);
		} catch (FileAlreadyExistsException e) {
			throw new StorageException("이미 있는 키입니다: " + area.prefix() + "/" + key, e);
		} catch (IOException | NoSuchAlgorithmException e) {
			throw new StorageException("파일 저장 실패: " + area.prefix() + "/" + key, e);
		} finally {
			deleteQuietly(temp);
		}
	}

	@Override
	public InputStream open(StorageArea area, String key) {
		try {
			return Files.newInputStream(resolve(area, key));
		} catch (NoSuchFileException e) {
			throw new StoredObjectNotFoundException(area, key);
		} catch (IOException e) {
			throw new StorageException("파일 읽기 실패: " + area.prefix() + "/" + key, e);
		}
	}

	@Override
	public boolean exists(StorageArea area, String key) {
		return Files.isRegularFile(resolve(area, key));
	}

	@Override
	public boolean delete(StorageArea area, String key) {
		try {
			return Files.deleteIfExists(resolve(area, key));
		} catch (IOException e) {
			throw new StorageException("파일 삭제 실패: " + area.prefix() + "/" + key, e);
		}
	}

	@Override
	public URI createSignedReadUrl(StorageArea area, String key, Duration ttl, String contentDisposition) {
		if (!area.signedUrlAllowed()) {
			throw new IllegalArgumentException(area + " 영역은 서명 URL을 발급하지 않습니다.");
		}
		if (ttl.isNegative() || ttl.isZero() || ttl.compareTo(properties.signedUrlMaxTtl()) > 0) {
			throw new IllegalArgumentException("서명 URL 유효 시간은 0보다 크고 " + properties.signedUrlMaxTtl() + " 이하여야 합니다.");
		}
		resolve(area, key);
		long expires = Instant.now(clock).plus(ttl).getEpochSecond();
		var url = UriComponentsBuilder.fromUriString(properties.signedUrlBase())
			.path(READ_PATH)
			.queryParam("area", area.name())
			.queryParam("key", key)
			.queryParam("expires", expires)
			.queryParam("signature", signer.sign(area, key, expires, contentDisposition));
		if (contentDisposition == null) {
			return url.build().encode().toUri();
		}
		return url.queryParam("disposition", "{disposition}").encode().buildAndExpand(contentDisposition).toUri();
	}

	/**
	 * 같은 키가 있으면 덮어쓰지 않는다. "확인 후 이동"은 동시 저장 시 경합이 생기고, ATOMIC_MOVE는 대상을 덮어쓰는 OS가 있다.
	 * 하드 링크 생성은 대상이 있으면 OS가 원자적으로 실패시키므로, 다 쓴 임시 파일을 링크로 게시한다.
	 * 하드 링크를 지원하지 않는 파일 시스템은 복사(대상이 없을 때만 생성)로 대신한다.
	 */
	private static void publishWithoutReplace(Path temp, Path target) throws IOException {
		try {
			Files.createLink(target, temp);
		} catch (UnsupportedOperationException e) {
			Files.copy(temp, target);
		}
	}

	Path resolve(StorageArea area, String key) {
		if (key == null || !KEY_FORMAT.matcher(key).matches() || key.contains("..")) {
			throw new IllegalArgumentException("허용되지 않는 저장 키입니다.");
		}
		Path areaRoot = root.resolve(area.prefix()).normalize();
		Path path = areaRoot.resolve(key).normalize();
		if (!path.startsWith(areaRoot)) {
			throw new IllegalArgumentException("허용되지 않는 저장 키입니다.");
		}
		return path;
	}

	private static void deleteQuietly(Path path) {
		if (path == null) {
			return;
		}
		try {
			Files.deleteIfExists(path);
		} catch (IOException ignored) {
			// 임시 파일 정리 실패는 저장 결과에 영향을 주지 않는다.
		}
	}
}

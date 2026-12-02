package a509.sai42.integration.procurement.attachment;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.StorageArea;
import a509.sai42.integration.storage.StoredFile;

/**
 * 공고 첨부 원본을 받아 {@link StorageArea#NOTICE_ATTACHMENTS}에 저장한다.
 *
 * <ul>
 *   <li>허용 호스트만 받는다. 리다이렉트는 직접 따라가며 매번 호스트를 다시 검사한다.</li>
 *   <li>크기 상한을 넘으면 저장하지 않는다. 빈 응답도 저장하지 않는다.</li>
 *   <li>헤더 수신 뒤 본문 전체를 {@code downloadTimeout} 안에 받지 못하면 본문을 닫고 TIMEOUT으로 끝낸다.</li>
 *   <li>저장소는 임시 파일에 쓴 뒤 키로 게시하므로 저장 실패 시 그 키에 이번 호출의 파일이 생기지 않는다.
 *       그래서 실패 정리로 키를 지우지 않는다(같은 키의 이전 정상 파일을 지우지 않기 위해).
 *       이번 호출이 실제로 만든 파일(빈 응답)만 지운다.</li>
 *   <li>Content-Type은 원천 값을 그대로 넘긴다(007 {@code mime_type}은 원천 보존용 text).</li>
 * </ul>
 *
 * <p>DB 기록(007 {@code stored_object}·006 {@code document})과 저장 키의 intent 기록은 호출하는 저장 서비스가
 * 맡는다(FileStorage 사용 순서). URL 원문은 로그에 남기지 않고 호스트만 남긴다.</p>
 */
public class NoticeAttachmentDownloader {

	private static final Logger log = LoggerFactory.getLogger(NoticeAttachmentDownloader.class);
	private static final Set<Integer> REDIRECTS = Set.of(301, 302, 303, 307, 308);
	private static final Pattern EXTENDED_FILENAME =
		Pattern.compile("filename\\*\\s*=\\s*([^']*)'[^']*'([^;]+)", Pattern.CASE_INSENSITIVE);
	private static final Pattern QUOTED_FILENAME =
		Pattern.compile("filename\\s*=\\s*\"((?:[^\"\\\\]|\\\\.)*)\"", Pattern.CASE_INSENSITIVE);
	private static final Pattern TOKEN_FILENAME = Pattern.compile("filename\\s*=\\s*([^;\"\\s]+)",
		Pattern.CASE_INSENSITIVE);

	private final HttpClient httpClient;
	private final FileStorage storage;
	private final AttachmentDownloadProperties properties;

	public NoticeAttachmentDownloader(HttpClient httpClient, FileStorage storage,
		AttachmentDownloadProperties properties) {
		this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
		this.storage = Objects.requireNonNull(storage, "storage");
		this.properties = Objects.requireNonNull(properties, "properties");
	}

	/**
	 * @param sourceUrl  원천 첨부 URL
	 * @param storageKey 저장 서비스가 미리 정하고 intent를 기록한 키({@link FileStorage#newKey})
	 */
	public AttachmentDownloadOutcome download(String sourceUrl, String storageKey) {
		Objects.requireNonNull(storageKey, "storageKey");
		return receive(sourceUrl, failure -> failure,
			(uri, response, body) -> store(uri, response, body, storageKey));
	}

	/**
	 * 원천 첨부를 저장소가 아니라 {@code directory} 안의 임시 파일로 받는다. 저장 서비스가 해시·크기를 먼저 알고
	 * 007 예약 행(UPLOAD_PENDING)을 만든 뒤 업로드할 때 쓴다. 호스트·리다이렉트·크기 상한·제한 시간·빈 응답 규칙은
	 * {@link #download}와 같다. 성공한 임시 파일은 호출한 쪽이 지운다. 실패하면 이 메서드가 임시 파일을 지운다.
	 */
	public AttachmentFetchOutcome fetch(String sourceUrl, Path directory) {
		Objects.requireNonNull(directory, "directory");
		return receive(sourceUrl, failure -> new AttachmentFetchOutcome.Failed(failure.reason(), failure.httpStatus()),
			(uri, response, body) -> writeTemp(uri, response, body, directory));
	}

	private <T> T receive(String sourceUrl, Function<AttachmentDownloadOutcome.Failed, T> onFailure,
		Receiver<T> receiver) {
		URI uri = parseHttpUri(sourceUrl);
		if (uri == null) {
			return onFailure.apply(failed(AttachmentDownloadFailure.INVALID_URL, null));
		}
		for (int redirects = 0; ; redirects++) {
			if (!properties.allows(uri.getHost())) {
				return onFailure.apply(failed(AttachmentDownloadFailure.HOST_NOT_ALLOWED, null));
			}
			HttpResponse<InputStream> response;
			try {
				response = httpClient.send(request(uri), HttpResponse.BodyHandlers.ofInputStream());
			} catch (HttpTimeoutException e) {
				return onFailure.apply(failed(AttachmentDownloadFailure.TIMEOUT, null));
			} catch (IOException e) {
				log.warn("첨부 다운로드 통신 실패 host={} type={}", uri.getHost(), e.getClass().getSimpleName());
				return onFailure.apply(failed(AttachmentDownloadFailure.IO_ERROR, null));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return onFailure.apply(failed(AttachmentDownloadFailure.IO_ERROR, null));
			}
			InputStream body = response.body();
			try {
				int status = response.statusCode();
				if (REDIRECTS.contains(status)) {
					if (redirects >= properties.maxRedirects()) {
						return onFailure.apply(failed(AttachmentDownloadFailure.TOO_MANY_REDIRECTS, status));
					}
					String location = response.headers().firstValue("Location").orElse(null);
					URI next = location == null ? null : resolve(uri, location);
					if (next == null) {
						return onFailure.apply(failed(AttachmentDownloadFailure.INVALID_URL, status));
					}
					uri = next;
					continue;
				}
				if (status != 200) {
					return onFailure.apply(failed(classify(status), status));
				}
				return receiver.accept(uri, response, body);
			} finally {
				// 닫기 실패는 이미 정해진 결과를 바꾸지 않는다(저장 성공을 실패로 뒤집지 않음).
				closeQuietly(body, uri);
			}
		}
	}

	private AttachmentDownloadOutcome store(URI uri, HttpResponse<InputStream> response, InputStream body,
		String storageKey) {
		OptionalLong declared = response.headers().firstValueAsLong("Content-Length");
		if (declared.isPresent() && declared.getAsLong() > properties.maxBytes()) {
			return failed(AttachmentDownloadFailure.TOO_LARGE, 200);
		}
		String contentType = response.headers().firstValue("Content-Type").orElse(null);
		LimitedInputStream limited = new LimitedInputStream(body, properties.maxBytes());
		CompletableFuture<Void> watchdog = CompletableFuture.runAsync(limited::expire,
			CompletableFuture.delayedExecutor(properties.downloadTimeout().toMillis(), TimeUnit.MILLISECONDS));
		StoredFile file;
		try {
			file = storage.store(StorageArea.NOTICE_ATTACHMENTS, storageKey, limited, contentType);
		} catch (RuntimeException e) {
			// 저장 실패면 이번 호출의 파일은 키에 게시되지 않았다. 키를 지우지 않는다(이전 정상 파일 보존).
			if (limited.timedOut) {
				return failed(AttachmentDownloadFailure.TIMEOUT, 200);
			}
			if (limited.exceeded) {
				return failed(AttachmentDownloadFailure.TOO_LARGE, 200);
			}
			if (limited.readFailed) {
				return failed(AttachmentDownloadFailure.IO_ERROR, 200);
			}
			// 저장소 쪽 오류(같은 키 존재 등)는 다운로드 실패가 아니므로 호출한 쪽에 그대로 알린다.
			throw e;
		} finally {
			watchdog.cancel(false);
		}
		if (file.size() == 0) {
			// 이 파일은 이번 호출이 방금 만들었다.
			removeQuietly(storageKey);
			return failed(AttachmentDownloadFailure.EMPTY_BODY, 200);
		}
		String fileName = contentDispositionFileName(response.headers().firstValue("Content-Disposition").orElse(null));
		return new AttachmentDownloadOutcome.Stored(file, uri, fileName);
	}

	private AttachmentFetchOutcome writeTemp(URI uri, HttpResponse<InputStream> response, InputStream body,
		Path directory) {
		OptionalLong declared = response.headers().firstValueAsLong("Content-Length");
		if (declared.isPresent() && declared.getAsLong() > properties.maxBytes()) {
			return new AttachmentFetchOutcome.Failed(AttachmentDownloadFailure.TOO_LARGE, 200);
		}
		String contentType = response.headers().firstValue("Content-Type").orElse(null);
		LimitedInputStream limited = new LimitedInputStream(body, properties.maxBytes());
		CompletableFuture<Void> watchdog = CompletableFuture.runAsync(limited::expire,
			CompletableFuture.delayedExecutor(properties.downloadTimeout().toMillis(), TimeUnit.MILLISECONDS));
		Path temp = null;
		try {
			Files.createDirectories(directory);
			temp = Files.createTempFile(directory, ".notice-attachment-", ".tmp");
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			long size;
			try (InputStream in = new DigestInputStream(limited, digest);
				 OutputStream out = Files.newOutputStream(temp)) {
				size = in.transferTo(out);
			}
			if (size == 0) {
				deleteTempQuietly(temp);
				return new AttachmentFetchOutcome.Failed(AttachmentDownloadFailure.EMPTY_BODY, 200);
			}
			String fileName = contentDispositionFileName(
				response.headers().firstValue("Content-Disposition").orElse(null));
			return new AttachmentFetchOutcome.Fetched(temp, size, HexFormat.of().formatHex(digest.digest()),
				contentType, uri, fileName);
		} catch (IOException e) {
			deleteTempQuietly(temp);
			if (limited.timedOut) {
				return new AttachmentFetchOutcome.Failed(AttachmentDownloadFailure.TIMEOUT, 200);
			}
			if (limited.exceeded) {
				return new AttachmentFetchOutcome.Failed(AttachmentDownloadFailure.TOO_LARGE, 200);
			}
			if (limited.readFailed) {
				return new AttachmentFetchOutcome.Failed(AttachmentDownloadFailure.IO_ERROR, 200);
			}
			// 원천이 아니라 로컬 임시 파일 쓰기 실패다. 다운로드 실패 사유로 바꾸지 않는다.
			throw new UncheckedIOException("첨부 임시 파일 쓰기 실패", e);
		} catch (NoSuchAlgorithmException e) {
			deleteTempQuietly(temp);
			throw new IllegalStateException("SHA-256을 쓸 수 없습니다", e);
		} catch (RuntimeException e) {
			deleteTempQuietly(temp);
			throw e;
		} finally {
			watchdog.cancel(false);
		}
	}

	private static void deleteTempQuietly(Path temp) {
		if (temp == null) {
			return;
		}
		try {
			Files.deleteIfExists(temp);
		} catch (IOException e) {
			log.warn("첨부 임시 파일 삭제 실패 file={}", temp.getFileName(), e);
		}
	}

	private HttpRequest request(URI uri) {
		return HttpRequest.newBuilder(uri).GET().timeout(properties.readTimeout()).build();
	}

	private static AttachmentDownloadFailure classify(int status) {
		// 408 Request Timeout은 원천 서버가 요청을 기다리다 끊은 일시 오류라 재시도 대상이다(응답 코드는 Failed에 남는다).
		if (status == 408) {
			return AttachmentDownloadFailure.TIMEOUT;
		}
		if (status == 404 || status == 410) {
			return AttachmentDownloadFailure.NOT_FOUND;
		}
		if (status == 401 || status == 403) {
			return AttachmentDownloadFailure.ACCESS_DENIED;
		}
		if (status == 429) {
			return AttachmentDownloadFailure.RATE_LIMITED;
		}
		if (status >= 500) {
			return AttachmentDownloadFailure.SERVER_ERROR;
		}
		if (status == 204) {
			return AttachmentDownloadFailure.EMPTY_BODY;
		}
		return AttachmentDownloadFailure.CLIENT_ERROR;
	}

	/**
	 * RFC 6266 Content-Disposition의 파일명. {@code filename*}(RFC 5987)을 우선하고 없으면 {@code filename}을 쓴다.
	 * 해석할 수 없으면 null이다. 값은 원천 서버가 준 그대로이며 정제하지 않는다.
	 */
	static String contentDispositionFileName(String header) {
		if (header == null || header.isBlank()) {
			return null;
		}
		Matcher extended = EXTENDED_FILENAME.matcher(header);
		if (extended.find()) {
			try {
				String charset = extended.group(1).isBlank() ? "UTF-8" : extended.group(1).strip();
				String decoded = URLDecoder.decode(extended.group(2).strip().replace("+", "%2B"), Charset.forName(charset));
				if (!decoded.isBlank()) {
					return decoded;
				}
			} catch (IllegalArgumentException e) {
				// 잘못된 인코딩·문자셋이면 filename 값을 본다.
			}
		}
		Matcher quoted = QUOTED_FILENAME.matcher(header);
		if (quoted.find()) {
			String value = quoted.group(1).replaceAll("\\\\(.)", "$1");
			return value.isBlank() ? null : value;
		}
		Matcher token = TOKEN_FILENAME.matcher(header);
		if (token.find()) {
			return token.group(1);
		}
		return null;
	}

	private static URI parseHttpUri(String value) {
		if (value == null || value.isBlank()) {
			return null;
		}
		try {
			return httpUriOrNull(new URI(value.strip()));
		} catch (URISyntaxException e) {
			return null;
		}
	}

	private static URI resolve(URI base, String location) {
		try {
			return httpUriOrNull(base.resolve(new URI(location.strip())));
		} catch (URISyntaxException | IllegalArgumentException e) {
			return null;
		}
	}

	private static URI httpUriOrNull(URI uri) {
		String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
		if (!scheme.equals("http") && !scheme.equals("https")) {
			return null;
		}
		if (uri.getHost() == null || uri.getRawUserInfo() != null) {
			return null;
		}
		return uri;
	}

	private void removeQuietly(String storageKey) {
		try {
			storage.delete(StorageArea.NOTICE_ATTACHMENTS, storageKey);
		} catch (RuntimeException e) {
			// 지우지 못한 파일은 DB에 연결되지 않으므로 intent 기준 정리 작업이 지운다.
			log.warn("첨부 빈 응답 저장분 삭제 실패 key={}", storageKey, e);
		}
	}

	private static void closeQuietly(InputStream body, URI uri) {
		try {
			body.close();
		} catch (IOException e) {
			log.debug("첨부 응답 본문 닫기 실패 host={}", uri.getHost(), e);
		}
	}

	private static AttachmentDownloadOutcome.Failed failed(AttachmentDownloadFailure reason, Integer status) {
		return new AttachmentDownloadOutcome.Failed(reason, status);
	}

	@FunctionalInterface
	private interface Receiver<T> {

		T accept(URI uri, HttpResponse<InputStream> response, InputStream body);
	}

	/**
	 * 상한을 넘거나, 원천 읽기에 실패하거나, 전체 제한 시간이 지나면 IOException을 던지고 원인을 구분할 표시를 남긴다.
	 * 제한 시간이 지나면 감시 작업이 원천 스트림을 닫아 막힌 읽기를 풀고, 그 뒤의 읽기는 끝(-1)이 아니라 실패로 본다.
	 */
	private static final class LimitedInputStream extends FilterInputStream {

		private final long limit;
		private long count;
		private volatile boolean timedOut;
		private boolean exceeded;
		private boolean readFailed;

		private LimitedInputStream(InputStream in, long limit) {
			super(in);
			this.limit = limit;
		}

		void expire() {
			timedOut = true;
			try {
				in.close();
			} catch (IOException e) {
				// 닫기 실패여도 다음 읽기에서 timedOut으로 실패한다.
			}
		}

		@Override
		public int read() throws IOException {
			int value = guarded(() -> super.read());
			if (value >= 0) {
				count(1);
			}
			return value;
		}

		@Override
		public int read(byte[] buffer, int offset, int length) throws IOException {
			int read = guarded(() -> super.read(buffer, offset, length));
			if (read > 0) {
				count(read);
			}
			return read;
		}

		private void count(long read) throws IOException {
			count += read;
			if (count > limit) {
				exceeded = true;
				throw new IOException("첨부 크기 상한 초과");
			}
		}

		private int guarded(IoRead read) throws IOException {
			checkTimeout();
			int result;
			try {
				result = read.get();
			} catch (IOException e) {
				checkTimeout();
				readFailed = true;
				throw e;
			}
			// 감시 작업이 스트림을 닫아 끝(-1)처럼 보여도 성공으로 저장되지 않게 한다.
			checkTimeout();
			return result;
		}

		private void checkTimeout() throws IOException {
			if (timedOut) {
				throw new IOException("첨부 다운로드 제한 시간 초과");
			}
		}

		@FunctionalInterface
		private interface IoRead {

			int get() throws IOException;
		}
	}
}

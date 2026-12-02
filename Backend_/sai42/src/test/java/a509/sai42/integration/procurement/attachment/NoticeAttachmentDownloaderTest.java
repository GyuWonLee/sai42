package a509.sai42.integration.procurement.attachment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.FileStorageProperties;
import a509.sai42.integration.storage.LocalFileStorage;
import a509.sai42.integration.storage.LocalUrlSigner;
import a509.sai42.integration.storage.StorageArea;
import a509.sai42.integration.storage.StorageException;

class NoticeAttachmentDownloaderTest {

	private static final String SECRET = "test-only-file-signing-secret-0123456789";

	@TempDir
	Path root;

	HttpServer server;
	AtomicInteger requests;
	LocalFileStorage storage;
	String base;

	@BeforeEach
	void setUp() throws IOException {
		Clock clock = Clock.fixed(Instant.parse("2026-10-30T03:00:00Z"), ZoneOffset.UTC);
		storage = new LocalFileStorage(
			new FileStorageProperties("local", root.toString(), SECRET, "http://localhost:8080", Duration.ofMinutes(10)),
			new LocalUrlSigner(SECRET, clock), clock);
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		requests = new AtomicInteger();
		server.start();
		base = "http://127.0.0.1:" + server.getAddress().getPort();
	}

	@AfterEach
	void tearDown() {
		server.stop(0);
	}

	@Test
	void 허용_호스트의_파일을_받아_크기와_SHA256을_계산해_저장한다() throws Exception {
		byte[] content = "제안요청서 본문".getBytes(StandardCharsets.UTF_8);
		respond("/file", exchange -> send(exchange, 200, "application/haansofthwp", content));
		String key = newKey();

		var outcome = downloader(1_000).download(base + "/file", key);

		assertThat(outcome).isInstanceOf(AttachmentDownloadOutcome.Stored.class);
		var stored = (AttachmentDownloadOutcome.Stored) outcome;
		assertThat(stored.file().size()).isEqualTo(content.length);
		assertThat(stored.file().sha256()).isEqualTo(sha256(content));
		assertThat(stored.file().contentType()).isEqualTo("application/haansofthwp");
		try (InputStream in = storage.open(StorageArea.NOTICE_ATTACHMENTS, key)) {
			assertThat(in.readAllBytes()).isEqualTo(content);
		}
	}

	@Test
	void 허용되지_않은_호스트는_요청하지_않는다() {
		var outcome = downloader(1_000, List.of("g2b.go.kr")).download(base + "/file", newKey());

		assertFailure(outcome, AttachmentDownloadFailure.HOST_NOT_ALLOWED, false);
		assertThat(requests).hasValue(0);
	}

	@Test
	void HTTP가_아니거나_형식이_틀린_URL은_거절한다() {
		NoticeAttachmentDownloader downloader = downloader(1_000);

		assertFailure(downloader.download("ftp://127.0.0.1/file", newKey()), AttachmentDownloadFailure.INVALID_URL, false);
		assertFailure(downloader.download("not a url", newKey()), AttachmentDownloadFailure.INVALID_URL, false);
		assertFailure(downloader.download("http://user@127.0.0.1/file", newKey()),
			AttachmentDownloadFailure.INVALID_URL, false);
	}

	@Test
	void 없는_파일은_재시도하지_않는_실패이고_서버_오류는_재시도_대상이다() {
		respond("/gone", exchange -> send(exchange, 404, null, new byte[0]));
		respond("/busy", exchange -> send(exchange, 503, null, new byte[0]));
		String goneKey = newKey();

		assertFailure(downloader(1_000).download(base + "/gone", goneKey), AttachmentDownloadFailure.NOT_FOUND, false);
		assertFailure(downloader(1_000).download(base + "/busy", newKey()), AttachmentDownloadFailure.SERVER_ERROR,
			true);
		assertThat(storage.exists(StorageArea.NOTICE_ATTACHMENTS, goneKey)).isFalse();
	}

	@Test
	void HTTP_401_403은_접근_거부로_나누고_그_밖의_4xx는_CLIENT_ERROR다() {
		respond("/login", exchange -> send(exchange, 401, null, new byte[0]));
		respond("/forbidden", exchange -> send(exchange, 403, null, new byte[0]));
		respond("/bad", exchange -> send(exchange, 400, null, new byte[0]));

		assertFailure(downloader(1_000).download(base + "/login", newKey()), AttachmentDownloadFailure.ACCESS_DENIED,
			false);
		assertFailure(downloader(1_000).download(base + "/forbidden", newKey()), AttachmentDownloadFailure.ACCESS_DENIED,
			false);
		assertFailure(downloader(1_000).download(base + "/bad", newKey()), AttachmentDownloadFailure.CLIENT_ERROR, false);
	}

	@Test
	void HTTP_408은_재시도할_수_있는_TIMEOUT이고_응답_코드를_남긴다() {
		respond("/slow", exchange -> send(exchange, 408, null, new byte[0]));

		var outcome = downloader(1_000).download(base + "/slow", newKey());

		assertFailure(outcome, AttachmentDownloadFailure.TIMEOUT, true);
		assertThat(((AttachmentDownloadOutcome.Failed) outcome).httpStatus()).isEqualTo(408);
	}

	@Test
	void 선언된_크기가_상한을_넘으면_받지_않는다() {
		respond("/big", exchange -> send(exchange, 200, null, new byte[2_000]));
		String key = newKey();

		assertFailure(downloader(1_000).download(base + "/big", key), AttachmentDownloadFailure.TOO_LARGE, false);
		assertThat(storage.exists(StorageArea.NOTICE_ATTACHMENTS, key)).isFalse();
	}

	@Test
	void 크기를_알리지_않은_응답이_상한을_넘으면_저장하지_않는다() {
		respond("/chunked", exchange -> {
			exchange.sendResponseHeaders(200, 0);
			try (OutputStream out = exchange.getResponseBody()) {
				out.write(new byte[2_000]);
			}
		});
		String key = newKey();

		assertFailure(downloader(1_000).download(base + "/chunked", key), AttachmentDownloadFailure.TOO_LARGE, false);
		assertThat(storage.exists(StorageArea.NOTICE_ATTACHMENTS, key)).isFalse();
	}

	@Test
	void 빈_응답은_저장하지_않는다() {
		respond("/empty", exchange -> {
			exchange.sendResponseHeaders(200, 0);
			exchange.getResponseBody().close();
		});
		String key = newKey();

		assertFailure(downloader(1_000).download(base + "/empty", key), AttachmentDownloadFailure.EMPTY_BODY, false);
		assertThat(storage.exists(StorageArea.NOTICE_ATTACHMENTS, key)).isFalse();
	}

	@Test
	void 리다이렉트는_허용_호스트일_때만_따라간다() {
		byte[] content = "규격서".getBytes(StandardCharsets.UTF_8);
		respond("/moved", exchange -> redirect(exchange, "/real"));
		respond("/real", exchange -> send(exchange, 200, null, content));
		respond("/outside", exchange -> redirect(exchange, "https://example.com/file"));

		var stored = downloader(1_000).download(base + "/moved", newKey());
		var outside = downloader(1_000).download(base + "/outside", newKey());

		assertThat(stored).isInstanceOf(AttachmentDownloadOutcome.Stored.class);
		assertThat(((AttachmentDownloadOutcome.Stored) stored).finalUri().getPath()).isEqualTo("/real");
		assertFailure(outside, AttachmentDownloadFailure.HOST_NOT_ALLOWED, false);
	}

	@Test
	void 리다이렉트가_상한을_넘으면_멈춘다() {
		respond("/loop", exchange -> redirect(exchange, "/loop"));

		assertFailure(downloader(1_000).download(base + "/loop", newKey()), AttachmentDownloadFailure.TOO_MANY_REDIRECTS,
			false);
		assertThat(requests).hasValue(4);
	}

	@Test
	void 본문_전송이_멈추면_전체_제한_시간_안에_TIMEOUT으로_끝내고_저장하지_않는다() {
		respond("/stall", exchange -> {
			exchange.sendResponseHeaders(200, 0);
			OutputStream out = exchange.getResponseBody();
			out.write(new byte[10]);
			out.flush();
			try {
				Thread.sleep(5_000);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		});
		String key = newKey();
		long started = System.nanoTime();

		var outcome = downloader(1_000, List.of("127.0.0.1"), Duration.ofMillis(300)).download(base + "/stall", key);

		assertFailure(outcome, AttachmentDownloadFailure.TIMEOUT, true);
		assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(3));
		assertThat(storage.exists(StorageArea.NOTICE_ATTACHMENTS, key)).isFalse();
	}

	@Test
	void 같은_키의_이전_정상_파일은_크기_초과나_읽기_실패로_끝나도_지우지_않는다() throws IOException {
		byte[] original = "이전 정상 파일".getBytes(StandardCharsets.UTF_8);
		respond("/ok", exchange -> send(exchange, 200, null, original));
		respond("/chunked", exchange -> {
			exchange.sendResponseHeaders(200, 0);
			try (OutputStream out = exchange.getResponseBody()) {
				out.write(new byte[2_000]);
			}
		});
		respond("/cut", exchange -> {
			exchange.sendResponseHeaders(200, 500);
			OutputStream out = exchange.getResponseBody();
			out.write(new byte[10]);
			out.flush();
			// 선언한 길이보다 적게 보내고 연결을 닫는다(respond가 exchange를 닫는다).
		});
		String key = newKey();
		NoticeAttachmentDownloader downloader = downloader(1_000);
		downloader.download(base + "/ok", key);

		assertFailure(downloader.download(base + "/chunked", key), AttachmentDownloadFailure.TOO_LARGE, false);
		assertFailure(downloader.download(base + "/cut", key), AttachmentDownloadFailure.IO_ERROR, true);
		try (InputStream in = storage.open(StorageArea.NOTICE_ATTACHMENTS, key)) {
			assertThat(in.readAllBytes()).isEqualTo(original);
		}
	}

	@Test
	void 응답_Content_Disposition의_파일명을_함께_돌려준다() {
		byte[] content = "a".getBytes(StandardCharsets.UTF_8);
		respond("/named", exchange -> {
			exchange.getResponseHeaders()
				.add("Content-Disposition", "attachment; filename=\"spec.hwp\"; filename*=UTF-8''%EA%B3%BC%EC%97%85%EC%A7%80%EC%8B%9C%EC%84%9C.hwp");
			send(exchange, 200, null, content);
		});
		respond("/plain", exchange -> send(exchange, 200, null, content));

		var named = (AttachmentDownloadOutcome.Stored) downloader(1_000).download(base + "/named", newKey());
		var plain = (AttachmentDownloadOutcome.Stored) downloader(1_000).download(base + "/plain", newKey());

		assertThat(named.responseFileName()).isEqualTo("과업지시서.hwp");
		assertThat(plain.responseFileName()).isNull();
	}

	@Test
	void Content_Disposition_파일명은_확장형을_우선하고_없으면_일반형을_쓴다() {
		assertThat(NoticeAttachmentDownloader.contentDispositionFileName("attachment; filename=\"a b.pdf\""))
			.isEqualTo("a b.pdf");
		assertThat(NoticeAttachmentDownloader.contentDispositionFileName("attachment; filename=plain.pdf"))
			.isEqualTo("plain.pdf");
		assertThat(NoticeAttachmentDownloader.contentDispositionFileName("attachment; filename*=UTF-8''a%2Bb+c.pdf"))
			.isEqualTo("a+b+c.pdf");
		assertThat(NoticeAttachmentDownloader.contentDispositionFileName("attachment; filename*=UTF-8''%ZZ; filename=x.pdf"))
			.isEqualTo("x.pdf");
		assertThat(NoticeAttachmentDownloader.contentDispositionFileName("attachment")).isNull();
		assertThat(NoticeAttachmentDownloader.contentDispositionFileName(null)).isNull();
	}

	@Test
	void 같은_키가_이미_있으면_다운로드_실패가_아니라_저장소_오류로_알린다() {
		respond("/file", exchange -> send(exchange, 200, null, "a".getBytes(StandardCharsets.UTF_8)));
		String key = newKey();
		NoticeAttachmentDownloader downloader = downloader(1_000);
		downloader.download(base + "/file", key);

		assertThatThrownBy(() -> downloader.download(base + "/file", key)).isInstanceOf(StorageException.class);
	}

	@Test
	void fetch는_저장소에_쓰지_않고_임시_파일에_받아_크기와_SHA256을_계산한다(@TempDir Path fetchDir) throws Exception {
		byte[] content = "제안요청서 본문".getBytes(StandardCharsets.UTF_8);
		respond("/fetch", exchange -> {
			exchange.getResponseHeaders().add("Content-Disposition", "attachment; filename=\"spec.hwp\"");
			send(exchange, 200, "application/haansofthwp", content);
		});

		var outcome = downloader(1_000).fetch(base + "/fetch", fetchDir);

		assertThat(outcome).isInstanceOf(AttachmentFetchOutcome.Fetched.class);
		var fetched = (AttachmentFetchOutcome.Fetched) outcome;
		assertThat(fetched.size()).isEqualTo(content.length);
		assertThat(fetched.sha256()).isEqualTo(
			HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content)));
		assertThat(fetched.contentType()).isEqualTo("application/haansofthwp");
		assertThat(fetched.responseFileName()).isEqualTo("spec.hwp");
		assertThat(java.nio.file.Files.readAllBytes(fetched.file())).isEqualTo(content);
		try (var stored = java.nio.file.Files.walk(root)) {
			assertThat(stored.filter(java.nio.file.Files::isRegularFile)).isEmpty();
		}
	}

	@Test
	void fetch는_빈_응답과_상한_초과에서_임시_파일을_남기지_않는다(@TempDir Path fetchDir) throws Exception {
		respond("/empty", exchange -> send(exchange, 200, "application/pdf", new byte[0]));
		respond("/large", exchange -> {
			exchange.sendResponseHeaders(200, 0); // 길이 미표시(청크) → 받는 중에 상한 초과
			try (OutputStream out = exchange.getResponseBody()) {
				out.write(new byte[2_000]);
			}
		});

		assertThat(downloader(1_000).fetch(base + "/empty", fetchDir))
			.isEqualTo(new AttachmentFetchOutcome.Failed(AttachmentDownloadFailure.EMPTY_BODY, 200));
		assertThat(downloader(1_000).fetch(base + "/large", fetchDir))
			.isEqualTo(new AttachmentFetchOutcome.Failed(AttachmentDownloadFailure.TOO_LARGE, 200));
		assertThat(downloader(1_000).fetch("ftp://127.0.0.1/x", fetchDir))
			.isEqualTo(new AttachmentFetchOutcome.Failed(AttachmentDownloadFailure.INVALID_URL, null));
		try (var left = java.nio.file.Files.list(fetchDir)) {
			assertThat(left).isEmpty();
		}
	}

	private NoticeAttachmentDownloader downloader(long maxBytes) {
		return downloader(maxBytes, List.of("127.0.0.1"));
	}

	private NoticeAttachmentDownloader downloader(long maxBytes, List<String> hosts) {
		return downloader(maxBytes, hosts, Duration.ofSeconds(10));
	}

	private NoticeAttachmentDownloader downloader(long maxBytes, List<String> hosts, Duration downloadTimeout) {
		var properties = new AttachmentDownloadProperties(hosts, maxBytes, Duration.ofSeconds(2), Duration.ofSeconds(5),
			3, downloadTimeout);
		HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
		return new NoticeAttachmentDownloader(client, storage, properties);
	}

	private void respond(String path, Handler handler) {
		server.createContext(path, exchange -> {
			requests.incrementAndGet();
			try (exchange) {
				handler.handle(exchange);
			}
		});
	}

	private static void send(HttpExchange exchange, int status, String contentType, byte[] body) throws IOException {
		if (contentType != null) {
			exchange.getResponseHeaders().add("Content-Type", contentType);
		}
		exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
		if (body.length > 0) {
			try (OutputStream out = exchange.getResponseBody()) {
				out.write(body);
			}
		}
	}

	private static void redirect(HttpExchange exchange, String location) throws IOException {
		exchange.getResponseHeaders().add("Location", location);
		exchange.sendResponseHeaders(302, -1);
	}

	private static void assertFailure(AttachmentDownloadOutcome outcome, AttachmentDownloadFailure reason,
		boolean retryable) {
		assertThat(outcome).isInstanceOf(AttachmentDownloadOutcome.Failed.class);
		var failed = (AttachmentDownloadOutcome.Failed) outcome;
		assertThat(failed.reason()).isEqualTo(reason);
		assertThat(failed.retryable()).isEqualTo(retryable);
	}

	private static String newKey() {
		return FileStorage.newKey(StorageArea.NOTICE_ATTACHMENTS, "bin");
	}

	private static String sha256(byte[] content) throws NoSuchAlgorithmException {
		return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
	}

	@FunctionalInterface
	private interface Handler {

		void handle(HttpExchange exchange) throws IOException;
	}
}

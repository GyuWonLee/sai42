package a509.sai42.integration.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.util.UriComponents;
import org.springframework.web.util.UriComponentsBuilder;

import a509.sai42.common.idempotency.RequestHasher;
import a509.sai42.integration.storage.LocalUrlSigner.Verification;

class LocalFileStorageTest {

	private static final String SECRET = "test-only-file-signing-secret-0123456789";
	private static final Instant NOW = Instant.parse("2026-10-26T07:00:00Z");

	@TempDir
	Path root;

	LocalUrlSigner signer;
	LocalFileStorage storage;

	@BeforeEach
	void setUp() {
		Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
		signer = new LocalUrlSigner(SECRET, clock);
		storage = new LocalFileStorage(
			new FileStorageProperties("local", root.toString(), SECRET, "http://localhost:8080", Duration.ofMinutes(10)),
			signer, clock);
	}

	@Test
	void 저장하면서_크기와_SHA256을_계산하고_다시_읽을_수_있다() throws IOException {
		byte[] content = "사업자등록증".getBytes(StandardCharsets.UTF_8);
		String key = FileStorage.newKey(StorageArea.COMPANY_DOCUMENTS, "PDF");

		StoredFile stored = storage.store(StorageArea.COMPANY_DOCUMENTS, key, new ByteArrayInputStream(content),
			"application/pdf");

		assertThat(key).matches("^\\d{4}/\\d{2}/[0-9a-f-]{36}\\.pdf$");
		assertThat(stored.size()).isEqualTo(content.length);
		assertThat(stored.sha256()).isEqualTo(RequestHasher.sha256(content));
		assertThat(root.resolve("company-documents").resolve(key)).exists();
		try (InputStream in = storage.open(StorageArea.COMPANY_DOCUMENTS, key)) {
			assertThat(in.readAllBytes()).isEqualTo(content);
		}
	}

	@Test
	void 같은_키는_덮어쓰지_않는다() {
		String key = FileStorage.newKey(StorageArea.NOTICE_ATTACHMENTS, "hwpx");
		storage.store(StorageArea.NOTICE_ATTACHMENTS, key, input("first"), null);

		assertThatThrownBy(() -> storage.store(StorageArea.NOTICE_ATTACHMENTS, key, input("second"), null))
			.isInstanceOf(StorageException.class);
	}

	@Test
	void 같은_키를_동시에_저장하면_하나만_성공하고_첫_내용이_유지된다() throws Exception {
		String key = FileStorage.newKey(StorageArea.COMPANY_DOCUMENTS, "pdf");
		int writers = 8;
		ExecutorService pool = Executors.newFixedThreadPool(writers);
		CountDownLatch ready = new CountDownLatch(1);
		List<Future<String>> futures = new ArrayList<>();
		for (int i = 0; i < writers; i++) {
			String body = "writer-" + i;
			futures.add(pool.submit(() -> {
				ready.await();
				try {
					storage.store(StorageArea.COMPANY_DOCUMENTS, key, input(body), null);
					return body;
				} catch (StorageException e) {
					return null;
				}
			}));
		}
		ready.countDown();

		List<String> winners = new ArrayList<>();
		for (Future<String> future : futures) {
			if (future.get() != null) {
				winners.add(future.get());
			}
		}
		pool.shutdown();

		assertThat(winners).hasSize(1);
		try (InputStream in = storage.open(StorageArea.COMPANY_DOCUMENTS, key)) {
			assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo(winners.getFirst());
		}
		try (var files = Files.list(root.resolve("company-documents").resolve(key).getParent())) {
			assertThat(files.filter(path -> path.getFileName().toString().endsWith(".tmp"))).isEmpty();
		}
	}

	@Test
	void 삭제는_여러_번_호출해도_안전하다() {
		String key = FileStorage.newKey(StorageArea.AFFILIATION_DOCUMENTS, "png");
		storage.store(StorageArea.AFFILIATION_DOCUMENTS, key, input("cert"), "image/png");

		assertThat(storage.delete(StorageArea.AFFILIATION_DOCUMENTS, key)).isTrue();
		assertThat(storage.delete(StorageArea.AFFILIATION_DOCUMENTS, key)).isFalse();
		assertThatThrownBy(() -> storage.open(StorageArea.AFFILIATION_DOCUMENTS, key))
			.isInstanceOf(StoredObjectNotFoundException.class);
	}

	@Test
	void 영역_밖을_가리키는_키는_거절한다() {
		for (String key : new String[] {"../affiliation-documents/x.pdf", "/etc/passwd", "a/../../x", "a\\b.pdf", ""}) {
			assertThatThrownBy(() -> storage.store(StorageArea.COMPANY_DOCUMENTS, key, input("x"), null))
				.as(key)
				.isInstanceOf(IllegalArgumentException.class);
		}
	}

	@Test
	void 서명_URL은_만료_전에만_유효하고_변조되면_무효다() {
		String key = FileStorage.newKey(StorageArea.COMPANY_DOCUMENTS, "pdf");

		URI url = storage.createSignedReadUrl(StorageArea.COMPANY_DOCUMENTS, key, Duration.ofMinutes(5));

		UriComponents components = UriComponentsBuilder.fromUri(url).build();
		long expires = Long.parseLong(components.getQueryParams().getFirst("expires"));
		String signature = components.getQueryParams().getFirst("signature");
		assertThat(url.getPath()).isEqualTo("/internal/v1/files");
		assertThat(expires).isEqualTo(NOW.plus(Duration.ofMinutes(5)).getEpochSecond());
		assertThat(signer.verify(StorageArea.COMPANY_DOCUMENTS, key, expires, signature)).isEqualTo(Verification.VALID);
		assertThat(signer.verify(StorageArea.COMPANY_DOCUMENTS, key, expires + 60, signature))
			.isEqualTo(Verification.INVALID);
		assertThat(signer.verify(StorageArea.NOTICE_ATTACHMENTS, key, expires, signature))
			.isEqualTo(Verification.INVALID);

		LocalUrlSigner later = new LocalUrlSigner(SECRET, Clock.fixed(NOW.plus(Duration.ofMinutes(6)), ZoneOffset.UTC));
		assertThat(later.verify(StorageArea.COMPANY_DOCUMENTS, key, expires, signature))
			.isEqualTo(Verification.EXPIRED);
	}

	@Test
	void 소속_확인_서류는_서명_URL을_발급하지_않고_유효_시간_상한을_넘을_수_없다() {
		String key = FileStorage.newKey(StorageArea.AFFILIATION_DOCUMENTS, "pdf");

		assertThatThrownBy(() -> storage.createSignedReadUrl(StorageArea.AFFILIATION_DOCUMENTS, key, Duration.ofMinutes(1)))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> storage.createSignedReadUrl(StorageArea.COMPANY_DOCUMENTS, key, Duration.ofHours(1)))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 서명_비밀값이_짧으면_시작하지_않는다() {
		assertThatThrownBy(() -> new LocalUrlSigner("short", Clock.systemUTC()))
			.isInstanceOf(IllegalStateException.class);
	}

	private static InputStream input(String text) {
		return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
	}
}

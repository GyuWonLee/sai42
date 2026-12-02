package a509.sai42.notice.attachment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.sun.net.httpserver.HttpServer;

import a509.sai42.integration.procurement.attachment.AttachmentDownloadProperties;
import a509.sai42.integration.procurement.attachment.AttachmentFetchOutcome;
import a509.sai42.integration.procurement.attachment.NoticeAttachmentDownloader;
import a509.sai42.integration.procurement.attachment.NoticeAttachmentRole;
import a509.sai42.integration.procurement.attachment.NoticeAttachmentSource;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.FileStorageProperties;
import a509.sai42.integration.storage.LocalFileStorage;
import a509.sai42.integration.storage.LocalUrlSigner;
import a509.sai42.integration.storage.StorageArea;
import a509.sai42.integration.storage.StorageException;
import a509.sai42.integration.storage.StoredFile;

/**
 * 007 예약·완료·정리 경합 검증.
 *
 * <p><b>격리 DB</b>: 이 클래스 전용 PostgreSQL 16 컨테이너에 저장소 마이그레이션 전체를 적용한다(UPLOAD_PENDING은 BE1 공용
 * 마이그레이션 {@code V202611031000_01}이 추가하며 테스트 전용 대체 스크립트는 없다). 다른 테스트의 DB에는 영향이 없다.</p>
 */
class NoticeAttachmentStorageTest {

	private static final String SECRET = "test-only-file-signing-secret-0123456789";
	private static final String TEST_RETENTION_CLASS = "TEST_ONLY_RETENTION";
	private static final String TEST_REASON = "TEST_UPLOAD_ABANDONED";

	static PostgreSQLContainer postgres;
	static DriverManagerDataSource dataSource;

	@TempDir
	Path root;
	@TempDir
	Path temp;

	JdbcTemplate jdbc;
	TransactionTemplate tx;
	ControllableStorage storage;
	StoredObjectStore objects;

	@BeforeAll
	static void startDatabase() {
		postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"));
		postgres.start();
		Flyway.configure().dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
			.locations("classpath:db/migration").outOfOrder(false).load().migrate();
		dataSource = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
	}

	@AfterAll
	static void stopDatabase() {
		postgres.stop();
	}

	@BeforeEach
	void setUp() {
		jdbc = new JdbcTemplate(dataSource);
		tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
		jdbc.execute("TRUNCATE stored_object, document, opportunity_revision, opportunity CASCADE");
		Clock clock = Clock.systemUTC();
		storage = new ControllableStorage(new LocalFileStorage(
			new FileStorageProperties("local", root.toString(), SECRET, "http://localhost:8080", Duration.ofMinutes(10)),
			new LocalUrlSigner(SECRET, clock), clock));
		objects = new StoredObjectStore(jdbc);
	}

	@AfterEach
	void 저장소는_트랜잭션_밖에서만_불린다() {
		assertThat(storage.callsInTransaction).isEmpty();
	}

	// ---- 정상·연결 ----

	@Test
	void 예약_업로드_완료는_007_STORED와_006_연결을_함께_반영한다() throws Exception {
		UUID documentId = insertDocument();
		var storer = storer(settings(Duration.ofMinutes(30)));
		var file = fetched("본문");

		var reservation = storer.reserve(file, "hwp");
		assertThat(status(reservation.id())).isEqualTo("UPLOAD_PENDING");
		assertThat(storer.upload(reservation, file)).isEmpty();
		var result = storer.complete(reservation, documentId);

		assertThat(result).isEqualTo(new NoticeAttachmentStorer.Result.Stored(reservation.id()));
		assertThat(status(reservation.id())).isEqualTo("STORED");
		Map<String, Object> document = jdbc.queryForMap(
			"SELECT stored_object_id, download_status, content_hash FROM document WHERE id = ?", documentId);
		assertThat(document).containsEntry("stored_object_id", reservation.id())
			.containsEntry("download_status", "DOWNLOADED").containsEntry("content_hash", file.sha256());
		assertThat(jdbc.queryForObject("SELECT storage_uri FROM stored_object WHERE id = ?", String.class,
			reservation.id())).isEqualTo("notice-attachments/" + reservation.key());
		assertThat(storage.exists(StorageArea.NOTICE_ATTACHMENTS, reservation.key())).isTrue();
	}

	@Test
	void 문서_연결이_거절되면_STORED_전환도_되돌린다() throws Exception {
		UUID documentId = insertDocument();
		jdbc.update("UPDATE document SET download_status = 'URL_INVALID' WHERE id = ?", documentId);
		var storer = storer(settings(Duration.ofMinutes(30)));
		var file = fetched("본문");
		var reservation = storer.reserve(file, "pdf");
		storer.upload(reservation, file);

		var result = storer.complete(reservation, documentId);

		assertThat(result).isInstanceOf(NoticeAttachmentStorer.Result.LinkRejected.class);
		assertThat(status(reservation.id())).isEqualTo("UPLOAD_PENDING");
		assertThat(jdbc.queryForObject("SELECT stored_object_id FROM document WHERE id = ?", UUID.class, documentId))
			.isNull();
	}

	@Test
	void 같은_예약의_중복_완료는_저장된_파일을_지우지_않는다() throws Exception {
		UUID documentId = insertDocument();
		var storer = storer(settings(Duration.ofMinutes(30)));
		var file = fetched("본문");
		var reservation = storer.reserve(file, "pdf");
		storer.upload(reservation, file);
		storer.complete(reservation, documentId);

		var again = storer.complete(reservation, documentId);

		assertThat(again).isInstanceOf(NoticeAttachmentStorer.Result.AlreadyCompleted.class);
		assertThat(again.retryable()).isFalse();
		assertThat(storage.exists(StorageArea.NOTICE_ATTACHMENTS, reservation.key())).isTrue();
	}

	@Test
	void 다른_문서에_연결된_STORED_예약을_완료하려_하면_계약_위반이고_파일은_지우지_않는다() throws Exception {
		UUID first = insertDocument();
		UUID second = insertDocument();
		var storer = storer(settings(Duration.ofMinutes(30)));
		var file = fetched("본문");
		var reservation = storer.reserve(file, "pdf");
		storer.upload(reservation, file);
		storer.complete(reservation, first);

		var result = storer.complete(reservation, second);

		assertThat(result).isInstanceOf(NoticeAttachmentStorer.Result.ContractViolation.class);
		assertThat(storage.exists(StorageArea.NOTICE_ATTACHMENTS, reservation.key())).isTrue();
	}

	@Test
	void 업로드_실패는_예약을_남기고_정리_작업이_회수한다() throws Exception {
		var storer = storer(settings(Duration.ZERO));
		var file = fetched("본문");
		var reservation = storer.reserve(file, "pdf");
		storage.failStores.set(true);

		assertThat(storer.upload(reservation, file)).get()
			.isInstanceOf(NoticeAttachmentStorer.Result.UploadFailed.class);
		assertThat(status(reservation.id())).isEqualTo("UPLOAD_PENDING");

		var report = cleanup(settings(Duration.ZERO)).cleanAbandoned();
		assertThat(report).isEqualTo(new NoticeAttachmentCleanup.Report(1, 1, 0));
		assertThat(status(reservation.id())).isEqualTo("DELETED");
	}

	// ---- 정리 기본 동작 ----

	@Test
	void 버려진_예약을_DELETE_PENDING_커밋_후_지우고_DELETED와_사유_시각을_남긴다() throws Exception {
		var storer = storer(settings(Duration.ZERO));
		var file = fetched("본문");
		var reservation = storer.reserve(file, "pdf");
		storer.upload(reservation, file);
		storage.onDelete = () -> assertThat(status(reservation.id())).isEqualTo("DELETE_PENDING");

		var report = cleanup(settings(Duration.ZERO)).cleanAbandoned();

		assertThat(report).isEqualTo(new NoticeAttachmentCleanup.Report(1, 1, 0));
		var row = objects.find(reservation.id()).orElseThrow();
		assertThat(row.storageStatus()).isEqualTo("DELETED");
		assertThat(row.deletionReason()).isEqualTo(TEST_REASON);
		assertThat(row.deleted()).isTrue();
		assertThat(storage.exists(StorageArea.NOTICE_ATTACHMENTS, reservation.key())).isFalse();
	}

	@Test
	void 대기_시간이_지나지_않은_예약은_정리하지_않는다() throws Exception {
		var storer = storer(settings(Duration.ofMinutes(30)));
		var reservation = storer.reserve(fetched("본문"), "pdf");

		assertThat(cleanup(settings(Duration.ofMinutes(30))).cleanAbandoned().claimed()).isZero();
		assertThat(status(reservation.id())).isEqualTo("UPLOAD_PENDING");
	}

	@Test
	void 저장소에_객체가_이미_없으면_삭제_성공으로_본다() throws Exception {
		var storer = storer(settings(Duration.ZERO));
		var reservation = storer.reserve(fetched("본문"), "pdf");

		var report = cleanup(settings(Duration.ZERO)).cleanAbandoned();

		assertThat(report).isEqualTo(new NoticeAttachmentCleanup.Report(1, 1, 0));
		assertThat(status(reservation.id())).isEqualTo("DELETED");
	}

	@Test
	void STORED_행과_다른_저장_영역_경로는_정리_대상이_아니다() throws Exception {
		UUID documentId = insertDocument();
		var storer = storer(settings(Duration.ZERO));
		var file = fetched("본문");
		var stored = storer.reserve(file, "pdf");
		storer.upload(stored, file);
		storer.complete(stored, documentId);
		// 다른 영역 경로가 든 예약·삭제 실패 행(형식상 들어올 수 없지만 방어 확인)
		String otherKey = FileStorage.newKey(StorageArea.COMPANY_DOCUMENTS, "pdf");
		storage.store(StorageArea.COMPANY_DOCUMENTS, otherKey, new ByteArrayInputStream(new byte[] {1}), null);
		UUID otherPending = UUID.randomUUID();
		UUID otherFailed = UUID.randomUUID();
		objects.reserve(otherPending, "company-documents/" + otherKey, "ab", 1, null, TEST_RETENTION_CLASS);
		objects.reserve(otherFailed, "company-documents/" + otherKey, "ab", 1, null, TEST_RETENTION_CLASS);
		jdbc.update("UPDATE stored_object SET storage_status = 'DELETE_FAILED' WHERE id = ?", otherFailed);

		var cleanup = cleanup(settings(Duration.ZERO));
		assertThat(cleanup.cleanAbandoned().claimed()).isZero();
		assertThat(cleanup.retryDeletions().claimed()).isZero();

		assertThat(status(stored.id())).isEqualTo("STORED");
		assertThat(storage.exists(StorageArea.NOTICE_ATTACHMENTS, stored.key())).isTrue();
		assertThat(status(otherPending)).isEqualTo("UPLOAD_PENDING");
		assertThat(status(otherFailed)).isEqualTo("DELETE_FAILED");
		assertThat(storage.exists(StorageArea.COMPANY_DOCUMENTS, otherKey)).isTrue();
	}

	// ---- 경합 ----

	@Test
	void 정리가_먼저_잡으면_업로드_완료는_기다렸다가_0행이_되고_보상_삭제한다() throws Exception {
		UUID documentId = insertDocument();
		var storer = storer(settings(Duration.ZERO));
		var file = fetched("본문");
		var reservation = storer.reserve(file, "pdf");
		storer.upload(reservation, file);
		CountDownLatch claimed = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);

		CompletableFuture<List<StoredObjectStore.Claimed>> cleanerTx = CompletableFuture.supplyAsync(
			() -> tx.execute(status -> {
				var rows = objects.claimAbandoned(Duration.ZERO, TEST_REASON, 10);
				claimed.countDown();
				await(release);
				return rows;
			}));
		assertThat(claimed.await(10, TimeUnit.SECONDS)).isTrue();
		var completion = CompletableFuture.supplyAsync(() -> storer.complete(reservation, documentId));
		// 정리 트랜잭션이 행을 잠그고 있어 완료 갱신이 기다린다.
		assertThatThrownBy(() -> completion.get(500, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
		release.countDown();
		assertThat(cleanerTx.get(10, TimeUnit.SECONDS)).hasSize(1);

		var result = completion.get(10, TimeUnit.SECONDS);
		assertThat(result).isEqualTo(new NoticeAttachmentStorer.Result.CleanupPreempted(
			reservation.id(), "DELETE_PENDING", true, true));
		assertThat(result.retryable()).isTrue();
		assertThat(storage.exists(StorageArea.NOTICE_ATTACHMENTS, reservation.key())).isFalse();
		assertThat(jdbc.queryForObject("SELECT stored_object_id FROM document WHERE id = ?", UUID.class, documentId))
			.isNull();
		// 멈춘 DELETE_PENDING은 재처리로 끝난다.
		assertThat(cleanup(settings(Duration.ZERO)).retryDeletions()).isEqualTo(new NoticeAttachmentCleanup.Report(1, 1, 0));
		assertThat(status(reservation.id())).isEqualTo("DELETED");
	}

	@Test
	void 완료가_먼저_잡으면_정리는_건너뛰고_STORED는_이후에도_정리되지_않는다() throws Exception {
		UUID documentId = insertDocument();
		var storer = storer(settings(Duration.ZERO));
		var file = fetched("본문");
		var reservation = storer.reserve(file, "pdf");
		storer.upload(reservation, file);
		CountDownLatch locked = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);

		CompletableFuture<Boolean> completerTx = CompletableFuture.supplyAsync(() -> tx.execute(status -> {
			boolean marked = objects.markStored(reservation.id());
			jdbc.update("UPDATE document SET stored_object_id = ?, download_status = 'DOWNLOADED' WHERE id = ?",
				reservation.id(), documentId);
			locked.countDown();
			await(release);
			return marked;
		}));
		assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
		var cleanup = cleanup(settings(Duration.ZERO));
		// SKIP LOCKED라 기다리지 않고 0건
		assertThat(cleanup.cleanAbandoned().claimed()).isZero();
		release.countDown();
		assertThat(completerTx.get(10, TimeUnit.SECONDS)).isTrue();

		assertThat(cleanup.cleanAbandoned().claimed()).isZero();
		assertThat(status(reservation.id())).isEqualTo("STORED");
		assertThat(storage.exists(StorageArea.NOTICE_ATTACHMENTS, reservation.key())).isTrue();
	}

	@Test
	void 정리가_끝난_뒤_업로드가_늦게_끝나면_보상_삭제하고_재시도_가능으로_돌려준다() throws Exception {
		UUID documentId = insertDocument();
		var storer = storer(settings(Duration.ZERO));
		var file = fetched("본문");
		var reservation = storer.reserve(file, "pdf");
		assertThat(cleanup(settings(Duration.ZERO)).cleanAbandoned().deleted()).isEqualTo(1);
		assertThat(status(reservation.id())).isEqualTo("DELETED");

		storer.upload(reservation, file); // 늦게 끝난 업로드가 객체를 다시 만든다
		assertThat(storage.exists(StorageArea.NOTICE_ATTACHMENTS, reservation.key())).isTrue();
		var result = storer.complete(reservation, documentId);

		assertThat(result).isEqualTo(new NoticeAttachmentStorer.Result.CleanupPreempted(
			reservation.id(), "DELETED", true, true));
		assertThat(storage.exists(StorageArea.NOTICE_ATTACHMENTS, reservation.key())).isFalse();
		assertThat(status(reservation.id())).isEqualTo("DELETED");
	}

	@Test
	void 늦은_업로드의_보상_삭제도_실패하면_DELETE_FAILED로_되돌려_재정리한다() throws Exception {
		UUID documentId = insertDocument();
		var storer = storer(settings(Duration.ZERO));
		var file = fetched("본문");
		var reservation = storer.reserve(file, "pdf");
		cleanup(settings(Duration.ZERO)).cleanAbandoned();
		storer.upload(reservation, file);
		storage.failDeletes.set(true);

		var result = storer.complete(reservation, documentId);

		assertThat(result).isEqualTo(new NoticeAttachmentStorer.Result.CleanupPreempted(
			reservation.id(), "DELETED", false, true));
		var row = objects.find(reservation.id()).orElseThrow();
		assertThat(row.storageStatus()).isEqualTo("DELETE_FAILED");
		assertThat(row.deleted()).isFalse();
		assertThat(row.deletionReason()).isEqualTo(TEST_REASON);
		assertThat(storage.exists(StorageArea.NOTICE_ATTACHMENTS, reservation.key())).isTrue();

		storage.failDeletes.set(false);
		assertThat(cleanup(settings(Duration.ZERO)).retryDeletions()).isEqualTo(new NoticeAttachmentCleanup.Report(1, 1, 0));
		assertThat(status(reservation.id())).isEqualTo("DELETED");
		assertThat(storage.exists(StorageArea.NOTICE_ATTACHMENTS, reservation.key())).isFalse();
	}

	@Test
	void 정리_사유가_버려진_예약이_아닌_DELETED_행은_DELETE_FAILED로_되돌리지_않는다() throws Exception {
		UUID documentId = insertDocument();
		var storer = storer(settings(Duration.ZERO));
		var file = fetched("본문");
		var reservation = storer.reserve(file, "pdf");
		cleanup(settings(Duration.ZERO)).cleanAbandoned();
		// 다른 사유로 DELETED가 된 행(BE1 합의: 되돌림은 버려진 예약 정리 사유의 행에만 허용)
		jdbc.update("UPDATE stored_object SET deletion_reason = 'OTHER_REASON' WHERE id = ?", reservation.id());
		storer.upload(reservation, file);
		storage.failDeletes.set(true);

		var result = storer.complete(reservation, documentId);

		assertThat(result).isEqualTo(new NoticeAttachmentStorer.Result.CleanupPreempted(
			reservation.id(), "DELETED", false, false));
		var row = objects.find(reservation.id()).orElseThrow();
		assertThat(row.storageStatus()).isEqualTo("DELETED");
		assertThat(row.deleted()).isTrue();
		assertThat(row.deletionReason()).isEqualTo("OTHER_REASON");
		assertThat(storage.exists(StorageArea.NOTICE_ATTACHMENTS, reservation.key())).isTrue();
		storage.failDeletes.set(false);
		assertThat(cleanup(settings(Duration.ZERO)).retryDeletions()).isEqualTo(new NoticeAttachmentCleanup.Report(0, 0, 0));
	}

	@Test
	void 버려진_예약_정리_사유는_BE1과_같은_UPLOAD_ABANDONED다() {
		assertThat(NoticeAttachmentStorageSettings.UPLOAD_ABANDONED).isEqualTo("UPLOAD_ABANDONED");
	}

	@Test
	void 정리_중_보상_대상이_DELETE_PENDING이면_보상_삭제가_실패해도_재처리_기록이_남아_있다() throws Exception {
		UUID documentId = insertDocument();
		var storer = storer(settings(Duration.ZERO));
		var file = fetched("본문");
		var reservation = storer.reserve(file, "pdf");
		storer.upload(reservation, file);
		tx.execute(status -> objects.claimAbandoned(Duration.ZERO, TEST_REASON, 10));
		storage.failDeletes.set(true);

		var result = storer.complete(reservation, documentId);

		assertThat(result).isEqualTo(new NoticeAttachmentStorer.Result.CleanupPreempted(
			reservation.id(), "DELETE_PENDING", false, true));
		assertThat(status(reservation.id())).isEqualTo("DELETE_PENDING");
		storage.failDeletes.set(false);
		assertThat(cleanup(settings(Duration.ZERO)).retryDeletions().deleted()).isEqualTo(1);
		assertThat(storage.exists(StorageArea.NOTICE_ATTACHMENTS, reservation.key())).isFalse();
	}

	@Test
	void DELETE_PENDING_중_서버가_멈추면_대기_시간_뒤_재처리로_지운다() throws Exception {
		var storer = storer(settings(Duration.ZERO));
		var file = fetched("본문");
		var reservation = storer.reserve(file, "pdf");
		storer.upload(reservation, file);
		// 정리 1단계(DELETE_PENDING 커밋)만 하고 서버가 멈춘 상황
		tx.execute(status -> objects.claimAbandoned(Duration.ZERO, TEST_REASON, 10));

		assertThat(cleanup(new NoticeAttachmentStorageSettings(TEST_RETENTION_CLASS, Duration.ZERO,
			Duration.ofHours(1), TEST_REASON, 10)).retryDeletions().claimed()).isZero();
		var report = cleanup(settings(Duration.ZERO)).retryDeletions();

		assertThat(report).isEqualTo(new NoticeAttachmentCleanup.Report(1, 1, 0));
		var row = objects.find(reservation.id()).orElseThrow();
		assertThat(row.storageStatus()).isEqualTo("DELETED");
		assertThat(row.deletionReason()).isEqualTo(TEST_REASON);
		assertThat(storage.exists(StorageArea.NOTICE_ATTACHMENTS, reservation.key())).isFalse();
	}

	@Test
	void 삭제_실패는_DELETE_FAILED로_남고_재시도로_DELETED가_된다() throws Exception {
		var storer = storer(settings(Duration.ZERO));
		var file = fetched("본문");
		var reservation = storer.reserve(file, "pdf");
		storer.upload(reservation, file);
		storage.failDeletes.set(true);

		var cleanup = cleanup(settings(Duration.ZERO));
		assertThat(cleanup.cleanAbandoned()).isEqualTo(new NoticeAttachmentCleanup.Report(1, 0, 1));
		assertThat(status(reservation.id())).isEqualTo("DELETE_FAILED");
		assertThat(storage.exists(StorageArea.NOTICE_ATTACHMENTS, reservation.key())).isTrue();

		storage.failDeletes.set(false);
		assertThat(cleanup.retryDeletions()).isEqualTo(new NoticeAttachmentCleanup.Report(1, 1, 0));
		assertThat(status(reservation.id())).isEqualTo("DELETED");
	}

	// ---- 바깥 트랜잭션에서 호출 ----

	@Test
	void 바깥_트랜잭션이_롤백돼도_예약은_먼저_커밋된다() throws Exception {
		var storer = storer(settings(Duration.ofMinutes(30)));
		var file = fetched("본문");
		JdbcTemplate other = otherConnection();

		var reservation = tx.execute(status -> {
			var r = storer.reserve(file, "pdf");
			// 다른 연결에서 바로 보인다 = 바깥 트랜잭션과 별도로 커밋됨
			assertThat(other.queryForObject("SELECT storage_status FROM stored_object WHERE id = ?", String.class,
				r.id())).isEqualTo("UPLOAD_PENDING");
			status.setRollbackOnly();
			return r;
		});

		assertThat(status(reservation.id())).isEqualTo("UPLOAD_PENDING");
	}

	@Test
	void 진입점은_바깥_트랜잭션_안에서_부르면_아무것도_하지_않고_거절한다() throws Exception {
		var storer = storer(settings(Duration.ZERO));
		var file = fetched("본문");
		var reservation = storer.reserve(file, "pdf");
		storer.upload(reservation, file);
		var cleanup = cleanup(settings(Duration.ZERO));
		var source = new NoticeAttachmentSource(NoticeAttachmentRole.SPECIFICATION_ATTACHMENT, 1, "ntceSpecDocUrl1",
			"http://127.0.0.1:1/never", null);
		UUID documentId = insertDocument();
		int before = jdbc.queryForObject("SELECT count(*) FROM stored_object", Integer.class);

		tx.executeWithoutResult(status -> {
			assertThatThrownBy(() -> storer.store(documentId, source)).isInstanceOf(IllegalStateException.class);
			assertThatThrownBy(cleanup::cleanAbandoned).isInstanceOf(IllegalStateException.class);
			assertThatThrownBy(cleanup::retryDeletions).isInstanceOf(IllegalStateException.class);
			assertThatThrownBy(() -> storer.upload(reservation, file)).isInstanceOf(IllegalStateException.class);
		});

		assertThat(jdbc.queryForObject("SELECT count(*) FROM stored_object", Integer.class)).isEqualTo(before);
		assertThat(status(reservation.id())).isEqualTo("UPLOAD_PENDING");
		assertThat(storage.exists(StorageArea.NOTICE_ATTACHMENTS, reservation.key())).isTrue();
	}

	@Test
	void 완료도_바깥_트랜잭션_안에서는_거절하고_007_006을_바꾸지_않는다() throws Exception {
		UUID documentId = insertDocument();
		var storer = storer(settings(Duration.ofMinutes(30)));
		var file = fetched("본문");
		var reservation = storer.reserve(file, "pdf");
		storer.upload(reservation, file);

		tx.executeWithoutResult(status -> assertThatThrownBy(() -> storer.complete(reservation, documentId))
			.isInstanceOf(IllegalStateException.class));

		assertThat(status(reservation.id())).isEqualTo("UPLOAD_PENDING");
		assertThat(jdbc.queryForObject("SELECT stored_object_id FROM document WHERE id = ?", UUID.class, documentId))
			.isNull();
	}

	// ---- 전체 흐름 ----

	@Test
	void 원천에서_받아_예약_업로드_완료까지_한_번에_처리하고_임시_파일을_남기지_않는다() throws Exception {
		UUID documentId = insertDocument();
		byte[] content = "제안요청서".getBytes(StandardCharsets.UTF_8);
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/file", exchange -> {
			try (exchange) {
				exchange.getResponseHeaders().add("Content-Type", "application/pdf");
				exchange.sendResponseHeaders(200, content.length);
				try (OutputStream out = exchange.getResponseBody()) {
					out.write(content);
				}
			}
		});
		server.start();
		try {
			var downloader = new NoticeAttachmentDownloader(
				HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(), storage,
				new AttachmentDownloadProperties(List.of("127.0.0.1"), 1_000L, Duration.ofSeconds(2),
					Duration.ofSeconds(5), 3, Duration.ofSeconds(10)));
			var storer = new NoticeAttachmentStorer(downloader, storage, objects, jdbc, tx,
				settings(Duration.ofMinutes(30)), temp);
			var source = new NoticeAttachmentSource(NoticeAttachmentRole.SPECIFICATION_ATTACHMENT, 1, "ntceSpecDocUrl1",
				"http://127.0.0.1:" + server.getAddress().getPort() + "/file", "규격서.pdf");

			var result = storer.store(documentId, source);

			assertThat(result).isInstanceOf(NoticeAttachmentStorer.Result.Stored.class);
			UUID objectId = ((NoticeAttachmentStorer.Result.Stored) result).storedObjectId();
			assertThat(jdbc.queryForMap("SELECT content_hash, byte_size, hash_algorithm, mime_type, retention_class "
				+ "FROM stored_object WHERE id = ?", objectId))
				.containsEntry("content_hash", sha256(content)).containsEntry("byte_size", (long) content.length)
				.containsEntry("hash_algorithm", "SHA-256").containsEntry("mime_type", "application/pdf")
				.containsEntry("retention_class", TEST_RETENTION_CLASS);
			try (var files = Files.list(temp)) {
				assertThat(files).isEmpty();
			}
		} finally {
			server.stop(0);
		}
	}

	@Test
	void URL_없는_첨부는_다운로드하지_않고_URL_MISSING으로_원인을_남기며_예약을_만들지_않는다() throws Exception {
		UUID documentId = insertDocument();
		var storer = storer(settings(Duration.ofMinutes(30)));
		var source = new NoticeAttachmentSource(NoticeAttachmentRole.SPECIFICATION_ATTACHMENT, 3, "ntceSpecDocUrl3",
			null, "과업지시서.hwp");

		var result = storer.store(documentId, source);

		assertThat(result).isEqualTo(new NoticeAttachmentStorer.Result.DownloadFailed(
			new AttachmentFetchOutcome.Failed(a509.sai42.integration.procurement.attachment.AttachmentDownloadFailure.URL_MISSING,
				null)));
		assertThat(result.retryable()).isFalse();
		assertThat(jdbc.queryForObject("SELECT count(*) FROM stored_object", Integer.class)).isZero();
	}

	@Test
	void 설정값에는_기본값이_없다() {
		assertThatThrownBy(() -> new NoticeAttachmentStorageSettings(null, Duration.ZERO, Duration.ZERO, "r", 1))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new NoticeAttachmentStorageSettings("c", null, Duration.ZERO, "r", 1))
			.isInstanceOf(NullPointerException.class);
		assertThatThrownBy(() -> new NoticeAttachmentStorageSettings("c", Duration.ZERO, Duration.ZERO, " ", 1))
			.isInstanceOf(IllegalArgumentException.class);
	}

	// ---- PENDING 처리 작업(수집과 분리, 운영 비활성) ----

	@Test
	void PENDING_처리는_DRAFT의_URL_있는_PENDING만_골라_저장하고_나머지는_건드리지_않는다() throws Exception {
		byte[] content = "규격서 본문".getBytes(StandardCharsets.UTF_8);
		HttpServer server = sourceServer(content);
		try {
			String url = "http://127.0.0.1:" + server.getAddress().getPort();
			UUID first = insertPending("DRAFT", "ntceSpecDocUrl1", " " + url + "/ok ");
			UUID second = insertPending("DRAFT", "ntceSpecDocUrl2", url + "/ok");
			UUID finalized = insertPending("FINALIZED", "ntceSpecDocUrl1", url + "/ok");
			UUID noUrl = insertPending("DRAFT", "ntceSpecDocUrl3", null);
			var pending = pendingDownloads(downloadingStorer(), 3);

			assertThat(pending.findPending(10)).extracting(NoticeAttachmentPendingDownloads.PendingDocument::documentId)
				.containsExactly(first, second);
			var processed = pending.run(10).processed();

			assertThat(processed).extracting(p -> p.result().getClass().getSimpleName()).containsOnly("Stored");
			for (UUID id : List.of(first, second)) {
				assertThat(jdbc.queryForMap("""
					SELECT d.download_status, d.content_hash, o.storage_status FROM document d
					JOIN stored_object o ON o.id = d.stored_object_id WHERE d.id = ?
					""", id)).containsEntry("download_status", "DOWNLOADED").containsEntry("content_hash", sha256(content))
					.containsEntry("storage_status", "STORED");
			}
			// 006 원천 URL 원문(앞뒤 공백 포함)은 그대로 남는다
			assertThat(jdbc.queryForObject("SELECT source_url FROM document WHERE id = ?", String.class, first))
				.isEqualTo(" " + url + "/ok ");
			for (UUID untouched : List.of(finalized, noUrl)) {
				assertThat(jdbc.queryForObject("SELECT download_status FROM document WHERE id = ?", String.class, untouched))
					.isEqualTo("PENDING");
			}
			// 다시 돌려도 이미 연결된 행은 고르지 않는다
			assertThat(pending.run(10).processed()).isEmpty();
		} finally {
			server.stop(0);
		}
	}

	@Test
	void PENDING_처리에서_다운로드가_실패하면_006은_PENDING으로_두고_007을_만들지_않으며_다음_실행에서_다시_고른다() throws Exception {
		HttpServer server = sourceServer("x".getBytes(StandardCharsets.UTF_8));
		try {
			UUID missing = insertPending("DRAFT", "ntceSpecDocUrl1",
				"http://127.0.0.1:" + server.getAddress().getPort() + "/missing");
			var pending = pendingDownloads(downloadingStorer(), 3);

			var processed = pending.run(10).processed();

			assertThat(processed).singleElement()
				.satisfies(p -> assertThat(p.result()).isInstanceOf(NoticeAttachmentStorer.Result.DownloadFailed.class));
			assertThat(jdbc.queryForObject("SELECT download_status FROM document WHERE id = ?", String.class, missing))
				.isEqualTo("PENDING");
			assertThat(jdbc.queryForObject("SELECT count(*) FROM stored_object", Integer.class)).isZero();
			assertThat(pending.findPending(10)).extracting(NoticeAttachmentPendingDownloads.PendingDocument::documentId)
				.containsExactly(missing);
		} finally {
			server.stop(0);
		}
	}

	@Test
	void PENDING_처리는_트랜잭션_안에서_부르면_아무것도_하지_않고_거절한다() {
		insertPending("DRAFT", "ntceSpecDocUrl1", "http://127.0.0.1:1/ok");
		var pending = pendingDownloads(storer(settings(Duration.ofMinutes(30))), 3);

		assertThatThrownBy(() -> tx.executeWithoutResult(status -> pending.run(10)))
			.isInstanceOf(IllegalStateException.class);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM stored_object", Integer.class)).isZero();
	}

	@Test
	void 다운로드_실패는_성공과_같이_시도로_세고_한도에_닿으면_FAILED로_끝내며_간격_전에는_다시_고르지_않는다() throws Exception {
		HttpServer server = sourceServer("x".getBytes(StandardCharsets.UTF_8));
		try {
			UUID missing = insertPending("DRAFT", "ntceSpecDocUrl1",
				"http://127.0.0.1:" + server.getAddress().getPort() + "/missing");
			MutableClock clock = new MutableClock(Instant.parse("2026-11-04T00:00:00Z"));
			var pending = new NoticeAttachmentPendingDownloads(jdbc, downloadingStorer(),
				new NoticeAttachmentRetrySettings(2, Duration.ofMinutes(10)), tx, clock);

			assertThat(pending.run(10).processed()).singleElement()
				.satisfies(p -> assertThat(p.reflected()).isEqualTo(NoticeAttachmentPendingDownloads.Reflected.RETRY));
			assertThat(attempts(missing)).containsEntry("download_status", "PENDING")
				.containsEntry("download_attempt_count", 1).containsEntry("last_download_error_code", "NOT_FOUND")
				.containsEntry("last_download_attempted_at", Timestamp.from(clock.instant()));
			// 간격 전에는 고르지 않는다(점유 역할)
			clock.set(clock.instant().plus(Duration.ofMinutes(9)));
			assertThat(pending.run(10).processed()).isEmpty();
			clock.set(clock.instant().plus(Duration.ofMinutes(1)));
			assertThat(pending.run(10).processed()).singleElement()
				.satisfies(p -> assertThat(p.reflected()).isEqualTo(NoticeAttachmentPendingDownloads.Reflected.FAILED));
			assertThat(attempts(missing)).containsEntry("download_status", "FAILED")
				.containsEntry("download_attempt_count", 2).containsEntry("last_download_error_code", "NOT_FOUND");
			clock.set(clock.instant().plus(Duration.ofHours(1)));
			assertThat(pending.run(10).processed()).isEmpty();
		} finally {
			server.stop(0);
		}
	}

	@Test
	void 호출_전_URL_형식_오류는_시도로_세지_않고_URL_INVALID이며_성공하면_최근_오류를_비운다() throws Exception {
		byte[] content = "본문".getBytes(StandardCharsets.UTF_8);
		HttpServer server = sourceServer(content);
		try {
			UUID invalid = insertPending("DRAFT", "ntceSpecDocUrl1", "not a url");
			UUID ok = insertPending("DRAFT", "ntceSpecDocUrl2", "http://127.0.0.1:" + server.getAddress().getPort() + "/ok");
			jdbc.update("UPDATE document SET download_attempt_count = 1, last_download_attempted_at = ?, "
				+ "last_download_error_code = 'TIMEOUT' WHERE id = ?", Timestamp.from(Instant.parse("2026-11-03T00:00:00Z")), ok);
			var pending = new NoticeAttachmentPendingDownloads(jdbc, downloadingStorer(),
				new NoticeAttachmentRetrySettings(3, Duration.ofMinutes(10)), tx,
				new MutableClock(Instant.parse("2026-11-04T00:00:00Z")));

			pending.run(10);

			assertThat(attempts(invalid)).containsEntry("download_status", "URL_INVALID")
				.containsEntry("download_attempt_count", 0).containsEntry("last_download_attempted_at", null)
				.containsEntry("last_download_error_code", "INVALID_URL");
			assertThat(attempts(ok)).containsEntry("download_status", "DOWNLOADED")
				.containsEntry("download_attempt_count", 2).containsEntry("last_download_error_code", null);
		} finally {
			server.stop(0);
		}
	}

	@Test
	void 저장소_쪽_실패는_시도로_세지_않고_그_실행을_멈추며_남은_점유를_되돌리고_다음_실행에서_다시_고른다() {
		UUID first = insertPending("DRAFT", "ntceSpecDocUrl1", "http://127.0.0.1:1/a");
		UUID second = insertPending("DRAFT", "ntceSpecDocUrl2", "http://127.0.0.1:1/b");
		Instant earlier = Instant.parse("2026-11-03T00:00:00Z");
		jdbc.update("UPDATE document SET download_attempt_count = 2, last_download_attempted_at = ?, "
			+ "last_download_error_code = 'TIMEOUT' WHERE id IN (?, ?)", Timestamp.from(earlier), first, second);
		NoticeAttachmentStorer failingStorage = org.mockito.Mockito.mock(NoticeAttachmentStorer.class);
		org.mockito.Mockito.when(failingStorage.store(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
			.thenReturn(new NoticeAttachmentStorer.Result.UploadFailed(UUID.randomUUID()));
		// 한도 2에 이미 닿은 행도 고른다(영구 방치 없음). 저장 실패라 FAILED로 만들지 않는다
		var pending = new NoticeAttachmentPendingDownloads(jdbc, failingStorage,
			new NoticeAttachmentRetrySettings(2, Duration.ofMinutes(10)), tx,
			new MutableClock(Instant.parse("2026-11-04T00:00:00Z")));

		var run = pending.run(10);

		assertThat(run.storageUnavailable()).isTrue();
		assertThat(run.processed()).singleElement()
			.satisfies(p -> assertThat(p.reflected()).isEqualTo(NoticeAttachmentPendingDownloads.Reflected.STORAGE_FAILED));
		UUID processed = run.processed().getFirst().documentId();
		UUID released = processed.equals(first) ? second : first;
		assertThat(run.released()).containsExactly(released);
		org.mockito.Mockito.verify(failingStorage, org.mockito.Mockito.times(1))
			.store(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
		assertThat(attempts(processed)).containsEntry("download_status", "PENDING")
			.containsEntry("download_attempt_count", 2).containsEntry("last_download_attempted_at", Timestamp.from(earlier))
			.containsEntry("last_download_error_code", "STORAGE_UPLOAD_FAILED");
		assertThat(attempts(released)).containsEntry("download_status", "PENDING")
			.containsEntry("download_attempt_count", 2).containsEntry("last_download_attempted_at", Timestamp.from(earlier))
			.containsEntry("last_download_error_code", "TIMEOUT");
		assertThat(pending.findPending(10)).extracting(NoticeAttachmentPendingDownloads.PendingDocument::documentId)
			.containsExactlyInAnyOrder(first, second);
	}

	@Test
	void 재시도_설정은_양수_한도와_하루_이하_간격만_받는다() {
		assertThatThrownBy(() -> new NoticeAttachmentRetrySettings(0, Duration.ofMinutes(1)))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new NoticeAttachmentRetrySettings(1, Duration.ZERO))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new NoticeAttachmentRetrySettings(1, Duration.ofDays(2)))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 시도_시각_CHECK는_양방향이다() {
		UUID documentId = insertPending("DRAFT", "ntceSpecDocUrl1", "http://127.0.0.1:1/x");
		assertThatThrownBy(() -> jdbc.update("UPDATE document SET download_attempt_count = 1 WHERE id = ?", documentId))
			.isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
		assertThatThrownBy(() -> jdbc.update("UPDATE document SET last_download_attempted_at = now() WHERE id = ?",
			documentId)).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
	}

	private Map<String, Object> attempts(UUID documentId) {
		return jdbc.queryForMap("SELECT download_status, download_attempt_count, last_download_attempted_at, "
			+ "last_download_error_code FROM document WHERE id = ?", documentId);
	}

	private NoticeAttachmentPendingDownloads pendingDownloads(NoticeAttachmentStorer storer, int maxAttempts) {
		return new NoticeAttachmentPendingDownloads(jdbc, storer,
			new NoticeAttachmentRetrySettings(maxAttempts, Duration.ofMillis(1)), tx, java.time.Clock.systemUTC());
	}

	private static final class MutableClock extends java.time.Clock {

		private Instant now;

		MutableClock(Instant now) {
			this.now = now;
		}

		void set(Instant instant) {
			now = instant;
		}

		@Override
		public java.time.ZoneId getZone() {
			return java.time.ZoneOffset.UTC;
		}

		@Override
		public java.time.Clock withZone(java.time.ZoneId zone) {
			return this;
		}

		@Override
		public Instant instant() {
			return now;
		}
	}

	private NoticeAttachmentStorer downloadingStorer() {
		var downloader = new NoticeAttachmentDownloader(
			HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(), storage,
			new AttachmentDownloadProperties(List.of("127.0.0.1"), 1_000L, Duration.ofSeconds(2),
				Duration.ofSeconds(5), 3, Duration.ofSeconds(10)));
		return new NoticeAttachmentStorer(downloader, storage, objects, jdbc, tx, settings(Duration.ofMinutes(30)), temp);
	}

	private static HttpServer sourceServer(byte[] content) throws Exception {
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/ok", exchange -> {
			try (exchange) {
				exchange.getResponseHeaders().add("Content-Type", "application/pdf");
				exchange.sendResponseHeaders(200, content.length);
				try (OutputStream out = exchange.getResponseBody()) {
					out.write(content);
				}
			}
		});
		server.createContext("/missing", exchange -> {
			try (exchange) {
				exchange.sendResponseHeaders(404, -1);
			}
		});
		server.start();
		return server;
	}

	/** 소속 003 상태·원천 키·URL을 지정한 006 PENDING 행. */
	private UUID insertPending(String revisionStatus, String key, String url) {
		UUID documentId = insertDocument();
		if (!"DRAFT".equals(revisionStatus)) {
			jdbc.update("""
				UPDATE opportunity_revision SET revision_status = ?, finalized_at = now()
				WHERE id = (SELECT opportunity_revision_id FROM document WHERE id = ?)
				""", revisionStatus, documentId);
		}
		jdbc.update("UPDATE document SET source_document_key = ?, source_url = ? WHERE id = ?", key, url, documentId);
		return documentId;
	}

	// ---- 도우미 ----

	private NoticeAttachmentStorageSettings settings(Duration abandonAfter) {
		return new NoticeAttachmentStorageSettings(TEST_RETENTION_CLASS, abandonAfter, Duration.ZERO, TEST_REASON, 10);
	}

	private NoticeAttachmentStorer storer(NoticeAttachmentStorageSettings settings) {
		// 단계별 메서드(reserve·upload·complete)만 쓰는 테스트는 다운로더가 필요 없다.
		var downloader = new NoticeAttachmentDownloader(HttpClient.newHttpClient(), storage,
			new AttachmentDownloadProperties(List.of("127.0.0.1"), 1_000L, null, null, null, null));
		return new NoticeAttachmentStorer(downloader, storage, objects, jdbc, tx, settings, temp);
	}

	private NoticeAttachmentCleanup cleanup(NoticeAttachmentStorageSettings settings) {
		return new NoticeAttachmentCleanup(storage, objects, tx, settings);
	}

	private AttachmentFetchOutcome.Fetched fetched(String text) throws Exception {
		byte[] content = (text + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
		Path file = Files.createTempFile(temp, "fetched-", ".tmp");
		Files.write(file, content);
		return new AttachmentFetchOutcome.Fetched(file, content.length, sha256(content), "application/pdf",
			URI.create("http://127.0.0.1/file"), null);
	}

	private static JdbcTemplate otherConnection() {
		// 다른 DataSource 객체라 트랜잭션 동기화에 묶이지 않는 별도 연결을 쓴다.
		return new JdbcTemplate(new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(),
			postgres.getPassword()));
	}

	private String status(UUID id) {
		return jdbc.queryForObject("SELECT storage_status FROM stored_object WHERE id = ?", String.class, id);
	}

	private UUID insertDocument() {
		UUID opportunityId = UUID.randomUUID();
		jdbc.update("""
				INSERT INTO opportunity (id, source_system, first_seen_at, last_seen_at, record_status, opportunity_kind,
				                         unit_type, source_record_key, source_unit_key)
				VALUES (?, 'G2B', now(), now(), 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
				""", opportunityId, UUID.randomUUID().toString());
		UUID revisionId = UUID.randomUUID();
		jdbc.update("""
				INSERT INTO opportunity_revision (id, opportunity_id, revision_no, notice_title, schema_version,
				                                  structure_version, input_hash, canonical_hash, canonical_payload,
				                                  input_source_refs_json, input_components_json, quality_state_json, overall_status,
				                                  current_transition_seq, history_completeness, revision_status)
				VALUES (?, ?, 1, '테스트 공고', '1', 'v1', ?, 'canonical', '{}'::jsonb, '[]'::jsonb, '{"schema":"1","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
				        '{"collection_status":"SUCCEEDED","extraction_status":"RUNNING",
				          "normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
				        'NOT_READY', 1, 'COMPLETE', 'DRAFT')
				""", revisionId, opportunityId, UUID.randomUUID().toString());
		UUID documentId = UUID.randomUUID();
		jdbc.update("""
				INSERT INTO document (id, opportunity_revision_id, source_document_key, document_role, original_name,
				                      source_refs_json, download_status, extraction_status, document_status)
				VALUES (?, ?, 'ntceSpecDocUrl1', 'SPECIFICATION_ATTACHMENT', '규격서.pdf', '[]'::jsonb, 'PENDING', 'NOT_STARTED',
				        'ACTIVE')
				""", documentId, revisionId);
		return documentId;
	}

	private static String sha256(byte[] content) throws Exception {
		return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
	}

	private static void await(CountDownLatch latch) {
		try {
			if (!latch.await(10, TimeUnit.SECONDS)) {
				throw new IllegalStateException("timeout");
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(e);
		}
	}

	/** 실제 로컬 저장소에 쓰되, 저장·삭제 실패와 삭제 직전 확인을 끼울 수 있는 저장소. */
	static final class ControllableStorage implements FileStorage {

		final FileStorage delegate;
		final AtomicBoolean failStores = new AtomicBoolean();
		final AtomicBoolean failDeletes = new AtomicBoolean();
		// 활성 트랜잭션 안에서 저장소가 불린 기록(있으면 안 된다)
		final List<String> callsInTransaction = new CopyOnWriteArrayList<>();
		volatile Runnable onDelete = () -> {
		};

		ControllableStorage(FileStorage delegate) {
			this.delegate = delegate;
		}

		@Override
		public StoredFile store(StorageArea area, String key, InputStream content, String contentType) {
			recordTransaction("store " + key);
			if (failStores.get()) {
				throw new StorageException("테스트 저장 실패", new IOException("injected"));
			}
			return delegate.store(area, key, content, contentType);
		}

		@Override
		public InputStream open(StorageArea area, String key) {
			return delegate.open(area, key);
		}

		@Override
		public boolean exists(StorageArea area, String key) {
			return delegate.exists(area, key);
		}

		@Override
		public boolean delete(StorageArea area, String key) {
			recordTransaction("delete " + key);
			onDelete.run();
			if (failDeletes.get()) {
				throw new StorageException("테스트 삭제 실패", new IOException("injected"));
			}
			return delegate.delete(area, key);
		}

		private void recordTransaction(String call) {
			if (TransactionSynchronizationManager.isActualTransactionActive()) {
				callsInTransaction.add(call);
			}
		}

		@Override
		public URI createSignedReadUrl(StorageArea area, String key, Duration ttl, String contentDisposition) {
			return delegate.createSignedReadUrl(area, key, ttl, contentDisposition);
		}
	}
}

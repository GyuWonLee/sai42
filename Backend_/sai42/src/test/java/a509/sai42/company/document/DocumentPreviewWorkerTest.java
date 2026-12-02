package a509.sai42.company.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.integration.preview.PdfPreviewConverter;
import a509.sai42.integration.preview.PreviewResult;
import a509.sai42.integration.preview.PreviewResult.Outcome;
import a509.sai42.integration.preview.PreviewSourceFormat;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.StorageArea;
import a509.sai42.support.IntegrationTest;

/**
 * 기업 문서 PDF 변환 작업(157). 실제 DB·로컬 파일 저장소를 쓰고 변환 부품만 가짜로 둔다.
 */
@IntegrationTest
class DocumentPreviewWorkerTest {

	@MockitoBean
	PdfPreviewConverter converter;
	@MockitoBean
	HwpNativePreview nativePreviews;

	@Autowired
	DocumentPreviewWorker worker;

	@Autowired
	FileStorage fileStorage;

	@Autowired
	JdbcTemplate jdbc;

	@TempDir
	Path temp;

	// 다음 시도 시각을 DB 시계로 1분 전에 둔다(작업자는 앱 시계로 비교해서, 두 시계가 조금만 어긋나도 "아직 아님"이 될 수 있다)
	private static final String PENDING_DUE = """
		INSERT INTO company_document_previews (company_document_id, preview_status, next_attempt_at)
		VALUES (?, 'PENDING', now() - interval '1 minute')
		""";

	private UUID documentId;

	@Test
	void HWP는_PDF_변환기가_쉬어도_AI_SDK_PDF를_받아_저장한다() throws IOException {
		when(converter.ready()).thenReturn(false);
		when(nativePreviews.available()).thenReturn(true);
		markHwp();
		when(nativePreviews.fetch(any(), any())).thenAnswer(invocation -> ok());

		assertThat(worker.runOnce()).isTrue();

		assertThat(preview()).containsEntry("preview_status", "READY");
		// 쉬는 변환기는 넘기지 않는다(SDK PDF만)
		verify(nativePreviews).fetch(any(), isNull());
		verify(converter, never()).convert(any(), any());
	}

	@Test
	void HWP는_PDF_변환기가_준비돼_있으면_변환기를_함께_넘겨_HWPX_경로를_쓸_수_있게_한다() throws IOException {
		when(converter.ready()).thenReturn(true);
		when(nativePreviews.available()).thenReturn(true);
		markHwp();
		when(nativePreviews.fetch(any(), any())).thenAnswer(invocation -> ok());

		assertThat(worker.runOnce()).isTrue();

		assertThat(preview()).containsEntry("preview_status", "READY");
		verify(nativePreviews).fetch(any(), same(converter));
	}

	@Test
	void PDF_변환기가_쉬고_AI_연결도_없으면_HWP를_선점하지_않는다() throws IOException {
		when(converter.ready()).thenReturn(false);
		markHwp();

		assertThat(worker.runOnce()).isFalse();

		assertThat(preview()).containsEntry("preview_status", "PENDING");
		verify(nativePreviews, never()).fetch(any(), any());
	}

	private void markHwp() {
		jdbc.update("""
			UPDATE company_file_objects SET file_format = 'HWP'
			WHERE id = (SELECT company_file_object_id FROM company_documents WHERE id = ?)
			""", documentId);
	}

	@BeforeEach
	void setUp() {
		// 가짜 부품은 기본으로 변환 가능(쉬는 중이 아님)
		when(converter.ready()).thenReturn(true);
		// 다른 테스트가 남긴 대기는 이 테스트 대상이 아니다
		jdbc.update("UPDATE company_document_previews SET next_attempt_at = now() + interval '1 day'");
		documentId = insertHwpxDocument();
		jdbc.update(PENDING_DUE,
			documentId);
	}

	@Test
	void 변환에_성공하면_PDF를_저장하고_READY로_둔다() throws IOException {
		when(converter.convert(any(), eq(PreviewSourceFormat.HWPX))).thenAnswer(invocation -> ok());

		assertThat(worker.runOnce()).isTrue();

		Map<String, Object> preview = preview();
		assertThat(preview).containsEntry("preview_status", "READY").containsEntry("attempt_count", 1)
			.containsEntry("lease_token", null).containsEntry("last_error_code", null);
		Map<String, Object> file = jdbc.queryForMap("""
			SELECT storage_status, storage_uri, file_format, retention_policy_version, mime_type
			FROM company_file_objects WHERE id = ?
			""", preview.get("company_file_object_id"));
		assertThat(file).containsEntry("storage_status", "STORED").containsEntry("file_format", "PDF")
			.containsEntry("retention_policy_version", DocumentPreviewRepository.RETENTION_POLICY)
			.containsEntry("mime_type", "application/pdf");
		String uri = (String)file.get("storage_uri");
		assertThat(uri).startsWith("company-documents/").endsWith(".pdf");
		try (var stored = fileStorage.open(StorageArea.COMPANY_DOCUMENTS, uri.substring("company-documents/".length()))) {
			assertThat(new String(stored.readAllBytes(), StandardCharsets.UTF_8)).startsWith("%PDF-");
		}
		// 다 처리한 건은 다시 잡지 않는다
		assertThat(worker.runOnce()).isFalse();
	}

	@Test
	void 다시_하면_될_수_있는_실패는_1분_10분_뒤_다시_하고_세_번째에_실패로_끝낸다() {
		when(converter.convert(any(), any())).thenAnswer(invocation -> PreviewResult.of(Outcome.RETRYABLE));

		worker.runOnce();
		assertRetryLater(1, 60);
		due();
		worker.runOnce();
		assertRetryLater(2, 600);
		due();
		worker.runOnce();
		assertThat(preview()).containsEntry("preview_status", "FAILED").containsEntry("attempt_count", 3)
			.containsEntry("last_error_code", DocumentPreviewWorker.RETRYABLE);
	}

	@Test
	void 다시_해도_안_되는_실패는_바로_실패로_끝낸다() {
		when(converter.convert(any(), any())).thenAnswer(invocation -> PreviewResult.of(Outcome.PERMANENT));

		worker.runOnce();

		assertThat(preview()).containsEntry("preview_status", "FAILED").containsEntry("attempt_count", 1)
			.containsEntry("last_error_code", DocumentPreviewWorker.PERMANENT).containsEntry("lease_token", null);
	}

	@Test
	void 변환기가_설정_오류로_쉬는_중이면_문서를_잡지_않고_대기_그대로_둔다() {
		when(converter.ready()).thenReturn(false);
		Map<String, Object> before = preview();

		assertThat(worker.runOnce()).isFalse();

		assertThat(preview()).isEqualTo(before);
		verify(converter, never()).convert(any(), any());
	}

	@Test
	void 선점_뒤_설정_오류나_자리_없음이면_횟수를_세지_않고_잠시_뒤로_미룬다() {
		when(converter.convert(any(), any())).thenAnswer(invocation -> PreviewResult.of(Outcome.SETUP));
		worker.runOnce();
		assertPostponed(5, DocumentPreviewWorker.SETUP);

		due();
		when(converter.convert(any(), any())).thenAnswer(invocation -> PreviewResult.of(Outcome.BUSY));
		worker.runOnce();
		assertPostponed(5, DocumentPreviewWorker.BUSY);
	}

	@Test
	void 작업이_죽어_선점이_만료된_진행_중_건은_다시_잡고_횟수에_넣는다() {
		jdbc.update("""
			UPDATE company_document_previews
			SET preview_status = 'PROCESSING', attempt_count = 1, lease_token = ?, lease_expires_at = now() - interval '1 minute'
			WHERE company_document_id = ?
			""", UUID.randomUUID(), documentId);
		when(converter.convert(any(), any())).thenAnswer(invocation -> ok());

		assertThat(worker.runOnce()).isTrue();

		assertThat(preview()).containsEntry("preview_status", "READY").containsEntry("attempt_count", 2);
	}

	@Test
	void 시도_상한에_닿은_뒤_작업이_중단된_건은_다시_변환하지_않고_실패로_끝낸다() {
		jdbc.update("""
			UPDATE company_document_previews
			SET preview_status = 'PROCESSING', attempt_count = 3, lease_token = ?, lease_expires_at = now() - interval '1 minute'
			WHERE company_document_id = ?
			""", UUID.randomUUID(), documentId);

		assertThat(worker.runOnce()).isFalse();

		assertThat(preview()).containsEntry("preview_status", "FAILED").containsEntry("attempt_count", 3)
			.containsEntry("lease_token", null).containsEntry("lease_expires_at", null)
			.containsEntry("last_error_code", DocumentPreviewWorker.INTERRUPTED);
		verify(converter, never()).convert(any(), any());
	}

	@Test
	void 설정_오류로_쉬는_중에도_상한에_닿은_중단_건은_실패로_끝낸다() {
		when(converter.ready()).thenReturn(false);
		jdbc.update("""
			UPDATE company_document_previews
			SET preview_status = 'PROCESSING', attempt_count = 3, lease_token = ?, lease_expires_at = now() - interval '1 minute'
			WHERE company_document_id = ?
			""", UUID.randomUUID(), documentId);

		worker.runOnce();

		assertThat(preview()).containsEntry("preview_status", "FAILED")
			.containsEntry("last_error_code", DocumentPreviewWorker.INTERRUPTED);
	}

	@Test
	void 선점이_살아_있는_진행_중_건과_지운_문서는_잡지_않는다() {
		jdbc.update("""
			UPDATE company_document_previews
			SET preview_status = 'PROCESSING', lease_token = ?, lease_expires_at = now() + interval '5 minutes'
			WHERE company_document_id = ?
			""", UUID.randomUUID(), documentId);
		UUID deleted = insertHwpxDocument();
		jdbc.update(PENDING_DUE,
			deleted);
		markDeleted(deleted);

		assertThat(worker.runOnce()).isFalse();
	}

	@Test
	void 변환_중에_문서가_지워지면_READY로_두지_않고_올린_PDF를_지운다() {
		when(converter.convert(any(), any())).thenAnswer(invocation -> {
			markDeleted(documentId);
			return ok();
		});

		worker.runOnce();

		assertThat(preview()).containsEntry("preview_status", "PROCESSING").containsEntry("company_file_object_id", null);
		// 예약 행만 남고(파일 정리 작업이 거둠) 저장소에는 없다
		Map<String, Object> reserved = jdbc.queryForMap("""
			SELECT storage_status, storage_uri FROM company_file_objects
			WHERE retention_policy_version = ? ORDER BY created_at DESC LIMIT 1
			""", DocumentPreviewRepository.RETENTION_POLICY);
		assertThat(reserved).containsEntry("storage_status", "UPLOAD_PENDING");
		assertThat(fileStorage.exists(StorageArea.COMPANY_DOCUMENTS,
			((String)reserved.get("storage_uri")).substring("company-documents/".length()))).isFalse();
	}

	private PreviewResult ok() throws IOException {
		Path job = Files.createTempDirectory(temp, "job-");
		Path pdf = Files.writeString(job.resolve("preview.pdf"), "%PDF-1.7 converted " + UUID.randomUUID());
		return PreviewResult.ok(pdf, job);
	}

	private void assertRetryLater(int attempts, long seconds) {
		Map<String, Object> preview = preview();
		assertThat(preview).containsEntry("preview_status", "PENDING").containsEntry("attempt_count", attempts)
			.containsEntry("last_error_code", DocumentPreviewWorker.RETRYABLE).containsEntry("lease_token", null);
		assertThat(((Timestamp)preview.get("next_attempt_at")).toInstant())
			.isCloseTo(Instant.now().plusSeconds(seconds), within(30, ChronoUnit.SECONDS));
	}

	private void assertPostponed(long seconds, String errorCode) {
		Map<String, Object> preview = preview();
		assertThat(preview).containsEntry("preview_status", "PENDING").containsEntry("attempt_count", 0)
			.containsEntry("last_error_code", errorCode);
		assertThat(((Timestamp)preview.get("next_attempt_at")).toInstant())
			.isCloseTo(Instant.now().plusSeconds(seconds), within(30, ChronoUnit.SECONDS));
	}

	private void due() {
		jdbc.update("UPDATE company_document_previews SET next_attempt_at = now() - interval '1 minute' WHERE company_document_id = ?",
			documentId);
	}

	private Map<String, Object> preview() {
		return jdbc.queryForMap("SELECT * FROM company_document_previews WHERE company_document_id = ?", documentId);
	}

	private void markDeleted(UUID document) {
		jdbc.update("""
			UPDATE company_documents SET document_status = 'DELETED', deleted_at = now(), deletion_reason = '사용자 삭제'
			WHERE id = ?
			""", document);
	}

	private UUID insertHwpxDocument() {
		UUID company = IdGenerator.newId();
		jdbc.update("INSERT INTO companies (id, business_registration_no, company_status) VALUES (?, ?, 'ACTIVE')",
			company, String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L)));
		UUID user = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO users (id, email_normalized, email_domain, display_name, password_hash, service_role,
			                   account_status, email_verified_at)
			VALUES (?, ?, 'sai42.kr', '테스트', '{bcrypt}hash', 'USER', 'ACTIVE', now())
			""", user, "user-" + user + "@sai42.kr");
		byte[] content = ("hwpx " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
		String key = FileStorage.newKey(StorageArea.COMPANY_DOCUMENTS, "hwpx");
		fileStorage.store(StorageArea.COMPANY_DOCUMENTS, key, new ByteArrayInputStream(content), "application/hwp+zip");
		UUID file = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_file_objects (id, storage_uri, content_hash, hash_algorithm, byte_size, storage_status,
			                                  retention_policy_version, file_format)
			VALUES (?, ?, 'hash', 'SHA-256', ?, 'STORED', 'v1', 'HWPX')
			""", file, StorageArea.COMPANY_DOCUMENTS.prefix() + "/" + key, content.length);
		UUID document = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_documents (id, company_id, uploaded_by_user_id, company_file_object_id, document_type,
			                               original_name, uploaded_at, document_status)
			VALUES (?, ?, ?, ?, 'OTHER', '제안서.hwpx', now(), 'PROCESSED')
			""", document, company, user, file);
		return document;
	}
}

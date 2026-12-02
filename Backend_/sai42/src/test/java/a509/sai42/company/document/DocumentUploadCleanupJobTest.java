package a509.sai42.company.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.StorageArea;
import a509.sai42.integration.storage.StorageException;
import a509.sai42.support.IntegrationTest;

/**
 * 업로드 예약·삭제 재시도 정리. 이 테스트의 파일 행은 아주 오래전에 만든 것으로 넣어 다른 테스트가 남긴 행보다 먼저 고른다.
 */
@IntegrationTest
class DocumentUploadCleanupJobTest {

	private static final Instant LONG_AGO = Instant.parse("2000-01-01T00:00:00Z");
	private static final StorageArea AREA = StorageArea.COMPANY_DOCUMENTS;

	@Autowired
	DocumentUploadCleanupJob job;

	@Autowired
	DocumentRepository documents;

	@Autowired
	Clock clock;

	@Autowired
	JdbcTemplate jdbc;

	@MockitoSpyBean
	FileStorage fileStorage;

	@AfterEach
	void tearDown() {
		reset(fileStorage);
	}

	@Test
	void 대기_시간이_지난_예약은_저장소에서_지우고_업로드_포기로_남긴다() {
		String key = store();
		UUID old = insertFile("UPLOAD_PENDING", key, LONG_AGO, LONG_AGO);
		UUID missing = insertFile("UPLOAD_PENDING", FileStorage.newKey(AREA, "pdf"), LONG_AGO, LONG_AGO);
		UUID recent = insertFile("UPLOAD_PENDING", store(), Instant.now(), Instant.now());
		UUID stored = insertFile("STORED", store(), LONG_AGO, LONG_AGO);

		job.cleanUp();

		assertThat(file(old)).containsEntry("storage_status", "DELETED")
			.containsEntry("deletion_reason", DocumentRepository.UPLOAD_ABANDONED);
		assertThat(file(old).get("deleted_at")).isNotNull();
		assertThat(fileStorage.exists(AREA, key)).isFalse();
		// 저장소에 올리지 못한 예약도 지울 것이 없으니 끝난다
		assertThat(file(missing)).containsEntry("storage_status", "DELETED");
		assertThat(file(recent)).containsEntry("storage_status", "UPLOAD_PENDING");
		assertThat(file(stored)).containsEntry("storage_status", "STORED");
	}

	@Test
	void 저장소_삭제가_실패하면_DELETE_FAILED로_두고_다음_실행에서_다시_지운다() {
		String key = store();
		UUID failing = insertFile("UPLOAD_PENDING", key, LONG_AGO, LONG_AGO);
		doThrow(new StorageException("저장소 오류")).when(fileStorage).delete(eq(AREA), eq(key));

		job.cleanUp();
		assertThat(file(failing)).containsEntry("storage_status", "DELETE_FAILED")
			.containsEntry("deletion_reason", DocumentRepository.UPLOAD_ABANDONED);

		reset(fileStorage);
		laterRun().cleanUp();
		assertThat(file(failing)).containsEntry("storage_status", "DELETED");
		assertThat(fileStorage.exists(AREA, key)).isFalse();
	}

	@Test
	void 삭제_중에_멈춘_행은_대기_시간이_지나면_다시_지우고_삭제_사유는_그대로_둔다() {
		String key = store();
		UUID stuck = insertFile("DELETE_PENDING", key, LONG_AGO, LONG_AGO);
		jdbc.update("UPDATE company_file_objects SET deletion_reason = 'DOCUMENT_DELETED' WHERE id = ?", stuck);
		// 위 UPDATE가 updated_at을 지금으로 바꿨으므로 대기 시간이 지난 뒤의 실행으로 본다
		laterRun().cleanUp();

		assertThat(file(stuck)).containsEntry("storage_status", "DELETED")
			.containsEntry("deletion_reason", "DOCUMENT_DELETED");
		assertThat(fileStorage.exists(AREA, key)).isFalse();
	}

	@Test
	void 소속_확인_서류_영역의_오래된_예약도_저장소_파일까지_지운다() {
		StorageArea affiliation = StorageArea.AFFILIATION_DOCUMENTS;
		String key = FileStorage.newKey(affiliation, "pdf");
		fileStorage.store(affiliation, key, new ByteArrayInputStream("%PDF-1.7 소속".getBytes(StandardCharsets.UTF_8)),
			"application/pdf");
		UUID old = insertFile("UPLOAD_PENDING", affiliation, key, LONG_AGO, LONG_AGO);
		String companyKey = store();
		UUID companyFile = insertFile("UPLOAD_PENDING", companyKey, LONG_AGO, LONG_AGO);

		job.cleanUp();

		assertThat(file(old)).containsEntry("storage_status", "DELETED")
			.containsEntry("deletion_reason", DocumentRepository.UPLOAD_ABANDONED);
		assertThat(fileStorage.exists(affiliation, key)).isFalse();
		// 기업 문서 영역은 전처럼 지운다
		assertThat(file(companyFile)).containsEntry("storage_status", "DELETED");
		assertThat(fileStorage.exists(AREA, companyKey)).isFalse();
	}

	// 대기 시간(30분)이 지난 뒤의 실행. 앱·DB 시계 차이에 흔들리지 않게 기준 시각을 1시간 뒤로 둔다
	private DocumentUploadCleanupJob laterRun() {
		return new DocumentUploadCleanupJob(documents, fileStorage, clock, Duration.ofHours(-1));
	}

	private String store() {
		String key = FileStorage.newKey(AREA, "pdf");
		fileStorage.store(AREA, key, new ByteArrayInputStream(("%PDF-1.7 " + key).getBytes(StandardCharsets.UTF_8)),
			"application/pdf");
		return key;
	}

	private UUID insertFile(String status, String key, Instant createdAt, Instant updatedAt) {
		return insertFile(status, AREA, key, createdAt, updatedAt);
	}

	private UUID insertFile(String status, StorageArea area, String key, Instant createdAt, Instant updatedAt) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_file_objects (id, created_at, updated_at, storage_uri, content_hash, hash_algorithm,
			    byte_size, storage_status, retention_policy_version, file_format)
			VALUES (?, ?, ?, ?, 'hash', 'SHA-256', 10, ?, 'v1', 'PDF')
			""", id, Timestamp.from(createdAt), Timestamp.from(updatedAt), area.prefix() + "/" + key, status);
		return id;
	}

	private Map<String, Object> file(UUID id) {
		return jdbc.queryForMap(
			"SELECT storage_status, deletion_reason, deleted_at FROM company_file_objects WHERE id = ?", id);
	}
}

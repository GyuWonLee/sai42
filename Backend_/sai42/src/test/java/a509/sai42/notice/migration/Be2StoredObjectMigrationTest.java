package a509.sai42.notice.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.support.IntegrationTest;

/**
 * 007 stored_object(V202610291903_02)를 검증한다.
 * mime_type은 원천 값을 보존하는 text이고, file_format은 사전 결정 전이라 아직 없다.
 */
@IntegrationTest
class Be2StoredObjectMigrationTest {

	@Autowired
	JdbcTemplate jdbcTemplate;

	@Test
	void 저장_상태는_공통_DOMAIN이고_mime_type은_DOMAIN이_없는_text다() {
		assertThat(domainOf("storage_status")).isEqualTo("d_file_storage_status");
		assertThat(domainOf("mime_type")).isNull();
		assertThat(jdbcTemplate.queryForObject("""
				SELECT data_type FROM information_schema.columns
				WHERE table_schema = 'public' AND table_name = 'stored_object' AND column_name = 'mime_type'
				""", String.class)).isEqualTo("text");
	}

	@ParameterizedTest
	@ValueSource(strings = {"application/haansofthwp", "application/octet-stream; charset=binary", "알수없음"})
	void 원천_mime_type은_표기와_무관하게_그대로_보존한다(String mimeType) {
		UUID id = insert("STORED", mimeType, 10L);

		assertThat(jdbcTemplate.queryForObject(
			"SELECT mime_type FROM stored_object WHERE id = ?", String.class, id)).isEqualTo(mimeType);
	}

	@Test
	void 원천_mime_type이_없어도_저장한다() {
		UUID id = insert("STORED", null, 0L);

		assertThat(jdbcTemplate.queryForObject(
			"SELECT mime_type IS NULL FROM stored_object WHERE id = ?", Boolean.class, id)).isTrue();
	}

	@ParameterizedTest
	@ValueSource(strings = {"STORED", "DELETE_PENDING", "DELETED", "DELETE_FAILED"})
	void 공통_저장_상태_네_가지를_모두_저장한다(String status) {
		insert(status, "application/pdf", 1L);
	}

	@ParameterizedTest
	@ValueSource(strings = {"UPLOADED", "stored", "UNKNOWN"})
	void 공통_사전에_없는_저장_상태는_거절한다(String status) {
		assertThatThrownBy(() -> insert(status, "application/pdf", 1L))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("d_file_storage_status");
	}

	@ParameterizedTest
	@ValueSource(strings = {"content_hash = ' '", "hash_algorithm = ''", "retention_class = ' '", "byte_size = -1"})
	void 공백_해시_알고리즘_보존_등급과_음수_크기는_거절한다(String assignment) {
		UUID id = insert("STORED", "application/pdf", 1L);

		assertThatThrownBy(() -> jdbcTemplate.update(
			"UPDATE stored_object SET " + assignment + " WHERE id = ?", id))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void 수정하면_updated_at이_갱신된다() {
		Instant yesterday = Instant.now().minus(1, ChronoUnit.DAYS);
		UUID id = insert("STORED", "application/pdf", 1L);
		jdbcTemplate.update("UPDATE stored_object SET updated_at = ? WHERE id = ?",
			Timestamp.from(yesterday), id);

		jdbcTemplate.update("UPDATE stored_object SET storage_status = 'DELETE_PENDING' WHERE id = ?", id);

		assertThat(jdbcTemplate.queryForObject(
			"SELECT updated_at FROM stored_object WHERE id = ?", Instant.class, id)).isAfter(yesterday);
	}

	@Test
	void file_format과_폐기한_mime_type_사전은_아직_만들지_않는다() {
		assertThat(jdbcTemplate.queryForObject("""
				SELECT count(*) FROM information_schema.columns
				WHERE table_schema = 'public' AND table_name = 'stored_object' AND column_name = 'file_format'
				""", Integer.class)).isZero();
		assertThat(jdbcTemplate.queryForObject(
			"SELECT count(*) FROM pg_type WHERE typname = 'd_stored_object_mime_type'", Integer.class)).isZero();
		assertThat(jdbcTemplate.queryForObject("""
				SELECT count(*) FROM pg_constraint WHERE conrelid = 'stored_object'::regclass AND contype = 'f'
				""", Integer.class)).isZero();
	}

	private String domainOf(String column) {
		return jdbcTemplate.queryForObject("""
				SELECT domain_name FROM information_schema.columns
				WHERE table_schema = 'public' AND table_name = 'stored_object' AND column_name = ?
				""", String.class, column);
	}

	private UUID insert(String storageStatus, String mimeType, long byteSize) {
		UUID id = UUID.randomUUID();
		jdbcTemplate.update("""
				INSERT INTO stored_object (id, storage_uri, content_hash, hash_algorithm, byte_size, mime_type,
				                           storage_status, retention_class)
				VALUES (?, 's3://bucket/notice/file', 'abc123', 'SHA-256', ?, ?, ?, 'NOTICE_SOURCE')
				""", id, byteSize, mimeType, storageStatus);
		return id;
	}
}

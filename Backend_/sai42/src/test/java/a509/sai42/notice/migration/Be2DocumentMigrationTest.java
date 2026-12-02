package a509.sai42.notice.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.support.IntegrationTest;

/**
 * 006 document(V202610291904_02 DOMAIN, V202610291905_02 테이블, V202610291906_02 FK)를 검증한다.
 * DOMAIN 값은 BE2 구현 시작값이며 ERD 반영 전이다.
 */
@IntegrationTest
class Be2DocumentMigrationTest {

	private static final String INSERT_DOCUMENT = """
			INSERT INTO document (id, opportunity_revision_id, stored_object_id, previous_document_id,
			                      source_document_key, document_role, original_name, source_refs_json,
			                      download_status, extraction_status, document_status, deleted_at)
			VALUES (?, ?, ?, ?, ?, 'SPECIFICATION_ATTACHMENT', '제안요청서.hwp', '[]'::jsonb, ?, ?, ?, ?)
			""";

	@Autowired
	JdbcTemplate jdbcTemplate;

	@ParameterizedTest
	@CsvSource({
		"d_document_document_role, STANDARD_NOTICE",
		"d_document_document_role, SPECIFICATION_ATTACHMENT",
		"d_document_download_status, PENDING",
		"d_document_download_status, DOWNLOADED",
		"d_document_download_status, URL_INVALID",
		"d_document_download_status, FAILED",
		"d_document_extraction_status, NOT_STARTED",
		"d_document_extraction_status, RUNNING",
		"d_document_extraction_status, SUCCEEDED",
		"d_document_extraction_status, PARTIAL",
		"d_document_extraction_status, FAILED",
		"d_document_extraction_status, UNSUPPORTED_FORMAT",
		"d_document_document_status, ACTIVE",
		"d_document_document_status, DELETED"})
	void BE2_구현_시작값은_DOMAIN을_통과한다(String domain, String value) {
		assertThat(castsTo(domain, value)).isTrue();
	}

	@ParameterizedTest
	@CsvSource({
		// 133 v1이 분석 통과로 보는 값이라 006에는 두지 않는다.
		"d_document_extraction_status, NOT_APPLICABLE",
		"d_document_extraction_status, QUEUED",
		"d_document_extraction_status, succeeded",
		"d_document_document_role, DETAIL_PAGE",
		"d_document_download_status, SIGNED_URL_EXPIRED",
		"d_document_document_status, SUPERSEDED"})
	void 사전에_없는_값은_거절된다(String domain, String value) {
		assertThat(castsTo(domain, value)).isFalse();
	}

	@ParameterizedTest
	@CsvSource({
		"document_role, d_document_document_role",
		"download_status, d_document_download_status",
		"extraction_status, d_document_extraction_status",
		"document_status, d_document_document_status"})
	void 상태_컬럼은_006_전용_DOMAIN을_쓴다(String column, String domain) {
		assertThat(jdbcTemplate.queryForObject("""
				SELECT domain_name FROM information_schema.columns
				WHERE table_schema = 'public' AND table_name = 'document' AND column_name = ?
				""", String.class, column)).isEqualTo(domain);
	}

	@Test
	void UNSUPPORTED_FORMAT은_003_품질_상태로_그대로_복사할_수_없다() {
		String quality = """
				{"collection_status":"SUCCEEDED","extraction_status":"%s",
				 "normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}""";

		assertThat(checksQuality(quality.formatted("RUNNING"))).isTrue();
		assertThat(checksQuality(quality.formatted("UNSUPPORTED_FORMAT"))).isFalse();
	}

	@Test
	void 같은_공고_버전에서_원천_문서_키는_한_번만_쓴다() {
		UUID revisionId = MigrationTestRows.insertRevision(jdbcTemplate);
		insert(revisionId, null, null, "ntceSpecDocUrl1");

		assertThatThrownBy(() -> insert(revisionId, null, null, "ntceSpecDocUrl1"))
			.isInstanceOf(DataIntegrityViolationException.class);
		insert(revisionId, null, null, "ntceSpecDocUrl2");
		insert(MigrationTestRows.insertRevision(jdbcTemplate), null, null, "ntceSpecDocUrl1");
	}

	@Test
	void DELETED는_삭제_시각이_있어야_한다() {
		UUID revisionId = MigrationTestRows.insertRevision(jdbcTemplate);

		assertThatThrownBy(() -> jdbcTemplate.update(INSERT_DOCUMENT, UUID.randomUUID(), revisionId, null, null,
			"key-1", "PENDING", "NOT_STARTED", "DELETED", null))
			.isInstanceOf(DataIntegrityViolationException.class);
		jdbcTemplate.update("""
				INSERT INTO document (id, opportunity_revision_id, source_document_key, document_role, original_name,
				                      source_refs_json, download_status, extraction_status, document_status, deleted_at)
				VALUES (?, ?, 'key-2', 'STANDARD_NOTICE', '공고서.pdf', '[]'::jsonb, 'DOWNLOADED', 'SUCCEEDED',
				        'DELETED', now())
				""", UUID.randomUUID(), revisionId);
	}

	@ParameterizedTest
	@ValueSource(strings = {"source_document_key = ' '", "original_name = ''", "source_refs_json = '{}'::jsonb"})
	void 공백_키_이름과_배열이_아닌_원천_참조는_거절한다(String assignment) {
		UUID id = insert(MigrationTestRows.insertRevision(jdbcTemplate), null, null, "key-1");

		assertThatThrownBy(() -> jdbcTemplate.update("UPDATE document SET " + assignment + " WHERE id = ?", id))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void 원본_파일과_이전_문서는_있는_행만_참조하고_참조된_행은_삭제할_수_없다() {
		UUID revisionId = MigrationTestRows.insertRevision(jdbcTemplate);
		UUID storedObjectId = insertStoredObject();
		UUID previousId = insert(revisionId, storedObjectId, null, "key-1");
		insert(MigrationTestRows.insertRevision(jdbcTemplate), storedObjectId, previousId, "key-1");

		assertThatThrownBy(() -> insert(revisionId, UUID.randomUUID(), null, "key-2"))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("fk_document_stored_object");
		assertThatThrownBy(() -> insert(revisionId, null, UUID.randomUUID(), "key-3"))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("fk_document_previous_document");
		assertThatThrownBy(() -> jdbcTemplate.update("DELETE FROM stored_object WHERE id = ?", storedObjectId))
			.isInstanceOf(DataIntegrityViolationException.class);
		assertThatThrownBy(() -> jdbcTemplate.update("DELETE FROM document WHERE id = ?", previousId))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void 없는_공고_버전의_문서는_거절한다() {
		assertThatThrownBy(() -> insert(UUID.randomUUID(), null, null, "key-1"))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("fk_document_revision");
	}

	@Test
	void ERD_인덱스와_FK가_등록된다() {
		assertThat(jdbcTemplate.queryForList(
			"SELECT indexname FROM pg_indexes WHERE tablename = 'document'", String.class))
			.contains("ix_document_revision_role", "ix_document_stored_object", "ix_document_previous_document");
		assertThat(jdbcTemplate.queryForList("""
				SELECT conname FROM pg_constraint WHERE conrelid = 'document'::regclass AND contype = 'f'
				""", String.class))
			.containsExactlyInAnyOrder("fk_document_revision", "fk_document_stored_object",
				"fk_document_previous_document");
		// 015 복합 FK 대상
		assertThat(jdbcTemplate.queryForObject("""
				SELECT count(*) FROM pg_constraint
				WHERE conrelid = 'document'::regclass AND contype = 'u'
				  AND pg_get_constraintdef(oid) = 'UNIQUE (id, opportunity_revision_id)'
				""", Integer.class)).isEqualTo(1);
	}

	private UUID insert(UUID revisionId, UUID storedObjectId, UUID previousDocumentId, String sourceDocumentKey) {
		UUID id = UUID.randomUUID();
		jdbcTemplate.update(INSERT_DOCUMENT, id, revisionId, storedObjectId, previousDocumentId, sourceDocumentKey,
			storedObjectId == null ? "PENDING" : "DOWNLOADED", "NOT_STARTED", "ACTIVE", null);
		return id;
	}

	private UUID insertStoredObject() {
		UUID id = UUID.randomUUID();
		jdbcTemplate.update("""
				INSERT INTO stored_object (id, content_hash, hash_algorithm, byte_size, storage_status, retention_class)
				VALUES (?, 'abc123', 'SHA-256', 10, 'STORED', 'NOTICE_SOURCE')
				""", id);
		return id;
	}

	private boolean castsTo(String domain, String value) {
		return Boolean.TRUE.equals(jdbcTemplate.queryForObject(
			"SELECT pg_input_is_valid(?, ?)", Boolean.class, value, domain));
	}

	private boolean checksQuality(String json) {
		return Boolean.TRUE.equals(jdbcTemplate.queryForObject(
			"SELECT fn_check_quality_state_json(?::jsonb)", Boolean.class, json));
	}
}

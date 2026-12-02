package a509.sai42.notice.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.support.IntegrationTest;

/**
 * 022 pre_spec_documents(V202610291909_02 테이블, V202610291910_02 FK, V202610301000_02 추출 상태 DOMAIN,
 * V202611051800_02 추출 상태·본문 CHECK)를 검증한다.
 * download_status·document_status는 006 DOMAIN을 재사용하고, extraction_status는 PARTIAL 없는 022 전용 DOMAIN이다.
 * mime_type은 원천 값을 보존하는 text다. SUCCEEDED일 때만 본문이 있고, 본문은 공백 문자만으로 이루어질 수 없다.
 */
@IntegrationTest
class Be2PreSpecDocumentsMigrationTest {

	@Autowired
	JdbcTemplate jdbcTemplate;

	@ParameterizedTest
	@CsvSource({
		"download_status, d_document_download_status",
		"document_status, d_document_document_status"})
	void 다운로드와_문서_상태는_006_DOMAIN을_재사용한다(String column, String domain) {
		assertThat(domainOf(column)).isEqualTo(domain);
	}

	@Test
	void 추출_상태는_022_전용_DOMAIN을_쓴다() {
		assertThat(domainOf("extraction_status")).isEqualTo("d_pre_spec_documents_extraction_status");
	}

	@Test
	void mime_type은_DOMAIN이_없는_text이고_022_전용_사전은_추출_상태_하나뿐이다() {
		assertThat(domainOf("mime_type")).isNull();
		assertThat(jdbcTemplate.queryForList("""
				SELECT typname FROM pg_type WHERE typtype = 'd' AND typname LIKE 'd\\_pre\\_spec\\_documents\\_%'
				""", String.class)).containsExactly("d_pre_spec_documents_extraction_status");
	}

	@ParameterizedTest
	@ValueSource(strings = {"NOT_STARTED", "RUNNING", "SUCCEEDED", "FAILED", "UNSUPPORTED_FORMAT"})
	void 추출_상태는_합의한_5개_값을_허용한다(String extraction) {
		String text = "SUCCEEDED".equals(extraction) ? "본문" : null;
		UUID id = insertExtracted(insertAttachment(), extraction, text);

		assertThat(jdbcTemplate.queryForObject(
			"SELECT extraction_status FROM pre_spec_documents WHERE id = ?", String.class, id)).isEqualTo(extraction);
	}

	@ParameterizedTest
	@ValueSource(strings = {"PARTIAL", "NOT_APPLICABLE", "succeeded"})
	void 추출_상태는_일부_추출과_비적용_값을_거절한다(String extraction) {
		assertThatThrownBy(() -> insert(insertAttachment(), null, null, "DOWNLOADED", extraction, "ACTIVE"))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void 공고_문서_추출_상태_DOMAIN은_PARTIAL을_유지한다() {
		assertThat(jdbcTemplate.queryForObject("SELECT 'PARTIAL'::d_document_extraction_status::text", String.class))
			.isEqualTo("PARTIAL");
	}

	@ParameterizedTest
	@ValueSource(strings = {"application/haansofthwp", "application/octet-stream; charset=binary"})
	void 원천_mime_type은_표기와_무관하게_그대로_보존한다(String mimeType) {
		UUID id = insert(insertAttachment(), null, mimeType, "PENDING", "NOT_STARTED", "ACTIVE");

		assertThat(jdbcTemplate.queryForObject(
			"SELECT mime_type FROM pre_spec_documents WHERE id = ?", String.class, id)).isEqualTo(mimeType);
	}

	@ParameterizedTest
	@CsvSource({
		"PENDING, NOT_APPLICABLE, ACTIVE",
		"SIGNED_URL_EXPIRED, NOT_STARTED, ACTIVE",
		"PENDING, NOT_STARTED, SUPERSEDED",
		"DOWNLOADED, PARTIAL, ACTIVE"})
	void 문서_사전에_없는_상태는_거절한다(String download, String extraction, String document) {
		assertThatThrownBy(() -> insert(insertAttachment(), null, null, download, extraction, document))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void deleted_at이_없으므로_DELETED도_삭제_시각_없이_저장한다() {
		insert(insertAttachment(), null, null, "DOWNLOADED", "NOT_STARTED", "DELETED");

		assertThat(jdbcTemplate.queryForObject("""
				SELECT count(*) FROM information_schema.columns
				WHERE table_schema = 'public' AND table_name = 'pre_spec_documents' AND column_name = 'deleted_at'
				""", Integer.class)).isZero();
	}

	@Test
	void 추출_결과는_본문과_객체_메타데이터로_저장한다() {
		UUID id = insert(insertAttachment(), null, null, "DOWNLOADED", "NOT_STARTED", "ACTIVE");

		jdbcTemplate.update("""
				UPDATE pre_spec_documents
				SET extraction_status = 'SUCCEEDED', extracted_text = '본문', extraction_metadata_json = '{"pages": 3}'::jsonb
				WHERE id = ?
				""", id);
		assertThatThrownBy(() -> jdbcTemplate.update(
			"UPDATE pre_spec_documents SET extraction_metadata_json = '[]'::jsonb WHERE id = ?", id))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void 성공_상태인데_본문이_없으면_거절한다() {
		assertThatThrownBy(() -> insertExtracted(insertAttachment(), "SUCCEEDED", null))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("ck_pre_spec_documents_succeeded_text");

		UUID id = insertExtracted(insertAttachment(), "SUCCEEDED", "본문");
		assertThatThrownBy(() -> jdbcTemplate.update(
			"UPDATE pre_spec_documents SET extracted_text = NULL WHERE id = ?", id))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("ck_pre_spec_documents_succeeded_text");
	}

	@ParameterizedTest
	@ValueSource(strings = {"NOT_STARTED", "RUNNING", "FAILED", "UNSUPPORTED_FORMAT"})
	void 성공이_아닌_상태에_본문이_있으면_거절한다(String extraction) {
		assertThatThrownBy(() -> insertExtracted(insertAttachment(), extraction, "본문"))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("ck_pre_spec_documents_succeeded_text");
	}

	@Test
	void 성공에서_다른_상태로_바꿀_때_본문을_남기면_거절하고_함께_지우면_허용한다() {
		UUID id = insertExtracted(insertAttachment(), "SUCCEEDED", "본문");

		assertThatThrownBy(() -> jdbcTemplate.update(
			"UPDATE pre_spec_documents SET extraction_status = 'FAILED' WHERE id = ?", id))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("ck_pre_spec_documents_succeeded_text");
		jdbcTemplate.update(
			"UPDATE pre_spec_documents SET extraction_status = 'FAILED', extracted_text = NULL WHERE id = ?", id);
		assertThat(jdbcTemplate.queryForObject(
			"SELECT extraction_status FROM pre_spec_documents WHERE id = ?", String.class, id)).isEqualTo("FAILED");
	}

	@ParameterizedTest
	@MethodSource("blankTexts")
	void 빈_문자열과_공백_문자만_있는_본문은_거절한다(String text) {
		assertThatThrownBy(() -> insertExtracted(insertAttachment(), "SUCCEEDED", text))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("ck_pre_spec_documents_extracted_text_not_blank");
	}

	static Stream<String> blankTexts() {
		return Stream.of("", " ", "   ", "\t", "\n", "\r\n", " \t\n\r", "\f", "\u000B");
	}

	@ParameterizedTest
	@MethodSource("nonBlankTexts")
	void 공백이_아닌_문자가_하나라도_있으면_본문을_허용한다(String text) {
		UUID id = insertExtracted(insertAttachment(), "SUCCEEDED", text);

		assertThat(jdbcTemplate.queryForObject(
			"SELECT extracted_text FROM pre_spec_documents WHERE id = ?", String.class, id)).isEqualTo(text);
	}

	static Stream<String> nonBlankTexts() {
		return Stream.of("본문", " a ", "\t본문\n", ".", "0");
	}

	@Test
	void 추출_상태와_본문_CHECK가_등록된다() {
		assertThat(jdbcTemplate.queryForList("""
				SELECT conname FROM pg_constraint WHERE conrelid = 'pre_spec_documents'::regclass AND contype = 'c'
				""", String.class))
			.contains("ck_pre_spec_documents_succeeded_text", "ck_pre_spec_documents_extracted_text_not_blank");
	}

	@Test
	void 첨부_한_건당_문서는_한_행이다() {
		UUID attachmentId = insertAttachment();
		insert(attachmentId, null, null, "PENDING", "NOT_STARTED", "ACTIVE");

		assertThatThrownBy(() -> insert(attachmentId, null, null, "PENDING", "NOT_STARTED", "ACTIVE"))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void 공백_원본_이름은_거절한다() {
		UUID id = insert(insertAttachment(), null, null, "PENDING", "NOT_STARTED", "ACTIVE");

		assertThatThrownBy(() -> jdbcTemplate.update(
			"UPDATE pre_spec_documents SET original_name = ' ' WHERE id = ?", id))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void 첨부와_원본_파일은_있는_행만_참조하고_참조된_행은_삭제할_수_없다() {
		UUID attachmentId = insertAttachment();
		UUID storedObjectId = insertStoredObject();
		insert(attachmentId, storedObjectId, "application/pdf", "DOWNLOADED", "NOT_STARTED", "ACTIVE");

		assertThatThrownBy(() -> insert(UUID.randomUUID(), null, null, "PENDING", "NOT_STARTED", "ACTIVE"))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("fk_pre_spec_documents_attachment");
		assertThatThrownBy(() -> insert(insertAttachment(), UUID.randomUUID(), null, "DOWNLOADED", "NOT_STARTED",
			"ACTIVE"))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("fk_pre_spec_documents_stored_object");
		assertThatThrownBy(() -> jdbcTemplate.update("DELETE FROM stored_object WHERE id = ?", storedObjectId))
			.isInstanceOf(DataIntegrityViolationException.class);
		assertThatThrownBy(() -> jdbcTemplate.update("DELETE FROM pre_spec_attachment WHERE id = ?", attachmentId))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void ERD_인덱스와_FK가_등록된다() {
		assertThat(jdbcTemplate.queryForList(
			"SELECT indexname FROM pg_indexes WHERE tablename = 'pre_spec_documents'", String.class))
			.contains("ix_pre_spec_documents_stored_object");
		assertThat(jdbcTemplate.queryForList("""
				SELECT conname FROM pg_constraint WHERE conrelid = 'pre_spec_documents'::regclass AND contype = 'f'
				""", String.class))
			.containsExactlyInAnyOrder("fk_pre_spec_documents_attachment", "fk_pre_spec_documents_stored_object");
	}

	private String domainOf(String column) {
		return jdbcTemplate.queryForObject("""
				SELECT domain_name FROM information_schema.columns
				WHERE table_schema = 'public' AND table_name = 'pre_spec_documents' AND column_name = ?
				""", String.class, column);
	}

	private UUID insert(UUID attachmentId, UUID storedObjectId, String mimeType, String downloadStatus,
		String extractionStatus, String documentStatus) {
		UUID id = UUID.randomUUID();
		jdbcTemplate.update("""
				INSERT INTO pre_spec_documents (id, pre_spec_attachment_id, stored_object_id, original_name, mime_type,
				                                download_status, extraction_status, document_status)
				VALUES (?, ?, ?, '사전규격서.hwp', ?, ?, ?, ?)
				""", id, attachmentId, storedObjectId, mimeType, downloadStatus, extractionStatus, documentStatus);
		return id;
	}

	private UUID insertExtracted(UUID attachmentId, String extractionStatus, String extractedText) {
		UUID id = UUID.randomUUID();
		jdbcTemplate.update("""
				INSERT INTO pre_spec_documents (id, pre_spec_attachment_id, original_name, download_status,
				                                extraction_status, extracted_text, document_status)
				VALUES (?, ?, '사전규격서.hwp', 'DOWNLOADED', ?, ?, 'ACTIVE')
				""", id, attachmentId, extractionStatus, extractedText);
		return id;
	}

	private UUID insertAttachment() {
		UUID preSpecId = UUID.randomUUID();
		jdbcTemplate.update("""
				INSERT INTO pre_spec (id, source_system, registration_no, observation_version, source_refs_json)
				VALUES (?, 'G2B', ?, 1, '[]'::jsonb)
				""", preSpecId, preSpecId.toString());
		UUID id = UUID.randomUUID();
		jdbcTemplate.update("""
				INSERT INTO pre_spec_attachment (id, pre_spec_id, attachment_seq, observation_version, source_url,
				                                 source_refs_json, observed_at)
				VALUES (?, ?, 1, 1, 'https://www.g2b.go.kr/file', '[]'::jsonb, now())
				""", id, preSpecId);
		return id;
	}

	private UUID insertStoredObject() {
		UUID id = UUID.randomUUID();
		jdbcTemplate.update("""
				INSERT INTO stored_object (id, content_hash, hash_algorithm, byte_size, storage_status, retention_class)
				VALUES (?, 'abc123', 'SHA-256', 10, 'STORED', 'PRE_SPEC_SOURCE')
				""", id);
		return id;
	}
}

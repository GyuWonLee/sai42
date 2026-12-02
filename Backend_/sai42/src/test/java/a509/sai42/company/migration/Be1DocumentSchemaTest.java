package a509.sai42.company.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.support.IntegrationTest;

/**
 * 기업 문서 테이블(075~080·157)의 DB 제약을 확인한다.
 * 업로드 권한·삭제 원자성·최신 시도 검사·검수 추가 전용은 서비스 규칙이고(docs/backend/service-rules.md),
 * 여기서는 틀리기 쉬운 DB 제약만 본다.
 */
@IntegrationTest
class Be1DocumentSchemaTest {

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void 문서_테이블이_모두_생성된다() {
		List<String> tables = jdbc.queryForList("""
				SELECT table_name FROM information_schema.tables
				WHERE table_schema = current_schema() AND table_name IN
				      ('company_documents', 'company_file_objects', 'company_document_extraction_runs',
				       'company_document_extracted_values', 'company_document_value_reviews',
				       'company_document_evidence_links', 'company_document_previews')
				""", String.class);

		assertThat(tables).hasSize(7);
	}

	// 075·076

	@Test
	void 삭제한_문서는_삭제_시각과_사유를_남긴다() {
		UUID document = insertDocument(insertCompany(), insertUser(), insertFileObject("STORED", "PDF"));

		assertRejected(() -> jdbc.update("UPDATE company_documents SET document_status = 'DELETED' WHERE id = ?",
			document), "ck_documents_deleted");
		jdbc.update("""
				UPDATE company_documents SET document_status = 'DELETED', deleted_at = now(), deletion_reason = '사용자 삭제'
				WHERE id = ?
				""", document);
	}

	@Test
	void 업로드_예약은_판정한_형식과_함께_저장하고_정리_작업용_인덱스가_있다() {
		insertFileObject("UPLOAD_PENDING", "PDF");
		assertThat(jdbc.queryForObject("""
			SELECT indexdef FROM pg_indexes WHERE indexname = 'ix_company_file_objects_cleanup'
			""", String.class)).contains("UPLOAD_PENDING", "DELETE_PENDING", "DELETE_FAILED");
	}

	@Test
	void 저장된_파일은_서버가_판정한_형식이_있어야_한다() {
		insertFileObject("DELETED", null);
		assertRejected(() -> insertFileObject("STORED", null), "ck_file_objects_stored_has_format");
		assertRejected(() -> insertFileObject("STORED", "ZIP"), "d_company_file_objects_file_format");
	}

	// 077

	@Test
	void 추출_실행은_문서마다_시도_번호와_추출_버전이_유일하고_AI_작업_ID도_유일하다() {
		UUID document = insertDocument(insertCompany(), insertUser(), insertFileObject("STORED", "PDF"));
		String aiJob = "ai-" + UUID.randomUUID();
		insertRun(document, 1, 1, aiJob);

		assertRejected(() -> insertRun(document, 1, 2, null), "uq_extraction_runs_attempt");
		assertRejected(() -> insertRun(document, 2, 1, null), "uq_extraction_runs_version");
		assertRejected(() -> insertRun(document, 2, 2, aiJob), "uqx_extraction_ai_job");
		insertRun(document, 2, 2, null);
	}

	@Test
	void 추출_실행의_점유_토큰과_만료_시각은_함께_있거나_함께_없다() {
		UUID run = insertRun(insertDocument(insertCompany(), insertUser(), insertFileObject("STORED", "PDF")), 1, 1, null);

		assertRejected(() -> jdbc.update(
			"UPDATE company_document_extraction_runs SET lease_token = ? WHERE id = ?", UUID.randomUUID(), run),
			"ck_extraction_runs_lease");
	}

	@Test
	void 처리_결과는_파싱_결과를_함께_저장하고_성공한_시도는_후보_수가_있어야_한다() {
		UUID run = insertRun(insertDocument(insertCompany(), insertUser(), insertFileObject("STORED", "PDF")), 1, 1, null);

		assertRejected(() -> jdbc.update(
			"UPDATE company_document_extraction_runs SET parse_result_id = 'prs-1' WHERE id = ?", run),
			"ck_extraction_runs_parse_result");
		assertRejected(() -> jdbc.update(
			"UPDATE company_document_extraction_runs SET parse_document_status = 'DONE' WHERE id = ?", run),
			"ck_extraction_runs_parse_document_status");
		assertRejected(() -> jdbc.update(
			"UPDATE company_document_extraction_runs SET extraction_status = 'DONE' WHERE id = ?", run),
			"ck_extraction_runs_extraction_status");
		assertRejected(() -> jdbc.update(
			"UPDATE company_document_extraction_runs SET item_count = -1 WHERE id = ?", run),
			"ck_extraction_runs_item_count");
		assertRejected(() -> jdbc.update(
			"UPDATE company_document_extraction_runs SET run_status = 'SUCCEEDED' WHERE id = ?", run),
			"ck_extraction_runs_succeeded_count");

		jdbc.update("""
			UPDATE company_document_extraction_runs
			SET run_status = 'SUCCEEDED', parse_result_id = 'prs-1', parse_result_sha256 = 'sha',
			    parse_document_status = 'PARSED', parse_result_json = '{}'::jsonb, extraction_status = 'COMPLETE',
			    model_attempt_count = 1, item_count = 0
			WHERE id = ?
			""", run);
	}

	// 079

	@Test
	void 승인과_수정_승인은_최종값이_있어야_하고_거절은_없어도_된다() {
		UUID user = insertUser();
		UUID run = insertRun(insertDocument(insertCompany(), user, insertFileObject("STORED", "PDF")), 1, 1, null);
		UUID value = insertExtractedValue(run);

		assertRejected(() -> insertReview(value, user, "ACCEPT", null), "ck_value_reviews_accept_has_value");
		assertRejected(() -> insertReview(value, user, null, null), "ck_value_reviews_result");
		insertReview(value, user, "REJECT", null);
		insertReview(value, user, "CORRECT", "15");
	}

	// 157

	@Test
	void 변환_완료는_변환본_파일이_있어야_하고_변환본_파일은_완료일_때만_있다() {
		UUID document = insertDocument(insertCompany(), insertUser(), insertFileObject("STORED", "HWPX"));
		insertPreview(document);
		UUID pdf = insertFileObject("STORED", "PDF");

		assertRejected(() -> jdbc.update(
			"UPDATE company_document_previews SET preview_status = 'READY' WHERE company_document_id = ?", document),
			"ck_document_previews_ready_file");
		assertRejected(() -> jdbc.update(
			"UPDATE company_document_previews SET company_file_object_id = ? WHERE company_document_id = ?", pdf,
			document), "ck_document_previews_ready_file");
		jdbc.update("""
			UPDATE company_document_previews SET preview_status = 'READY', company_file_object_id = ?
			WHERE company_document_id = ?
			""", pdf, document);
	}

	@Test
	void 변환_상태는_정해진_값만_받고_선점_토큰과_만료_시각은_함께_있다() {
		UUID document = insertDocument(insertCompany(), insertUser(), insertFileObject("STORED", "DOCX"));
		insertPreview(document);

		assertRejected(() -> jdbc.update(
			"UPDATE company_document_previews SET preview_status = 'NOT_SUPPORTED' WHERE company_document_id = ?",
			document), "ck_document_previews_status");
		assertRejected(() -> jdbc.update(
			"UPDATE company_document_previews SET lease_token = ? WHERE company_document_id = ?", UUID.randomUUID(),
			document), "ck_document_previews_lease");
		assertRejected(() -> jdbc.update(
			"UPDATE company_document_previews SET attempt_count = -1 WHERE company_document_id = ?", document),
			"ck_document_previews_attempts");
		assertRejected(() -> insertPreview(document), "pk_company_document_previews");
	}

	@Test
	void 변환_대기_채우기는_저장된_HWPX_DOCX만_넣고_PDF와_삭제한_문서는_뺀다() throws Exception {
		UUID company = insertCompany();
		UUID user = insertUser();
		UUID hwpx = insertDocument(company, user, insertFileObject("STORED", "HWPX"));
		UUID docx = insertDocument(company, user, insertFileObject("STORED", "DOCX"));
		UUID pdf = insertDocument(company, user, insertFileObject("STORED", "PDF"));
		UUID deleted = insertDocument(company, user, insertFileObject("STORED", "HWPX"));
		jdbc.update("""
			UPDATE company_documents SET document_status = 'DELETED', deleted_at = now(), deletion_reason = '사용자 삭제'
			WHERE id = ?
			""", deleted);
		UUID notStored = insertDocument(company, user, insertFileObject("UPLOAD_PENDING", "DOCX"));

		String migration = new String(getClass().getResourceAsStream(
			"/db/migration/V202611071401_01__create_be1_document_previews.sql").readAllBytes(),
			StandardCharsets.UTF_8);
		jdbc.execute(migration.substring(migration.indexOf("-- backfill")));

		assertThat(jdbc.queryForList("""
				SELECT company_document_id FROM company_document_previews
				WHERE company_document_id IN (?, ?, ?, ?, ?) AND preview_status = 'PENDING' AND attempt_count = 0
				""", UUID.class, hwpx, docx, pdf, deleted, notStored))
			.containsExactlyInAnyOrder(hwpx, docx);
	}

	private void insertPreview(UUID document) {
		jdbc.update("INSERT INTO company_document_previews (company_document_id, preview_status) VALUES (?, 'PENDING')",
			document);
	}

	private UUID insertCompany() {
		UUID id = IdGenerator.newId();
		String brn = String.format("%010d", Math.floorMod(UUID.randomUUID().getMostSignificantBits(), 10_000_000_000L));
		jdbc.update("INSERT INTO companies (id, business_registration_no, company_status) VALUES (?, ?, 'ACTIVE')",
			id, brn);
		return id;
	}

	private UUID insertUser() {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO users (id, email_normalized, email_domain, display_name, password_hash, service_role,
				                   account_status, email_verified_at)
				VALUES (?, ?, 'sai42.kr', '테스트', '{bcrypt}hash', 'USER', 'ACTIVE', now())
				""", id, "user-" + id + "@sai42.kr");
		return id;
	}

	private UUID insertFileObject(String storageStatus, String fileFormat) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO company_file_objects (id, content_hash, hash_algorithm, byte_size, storage_status,
				                                  retention_policy_version, file_format)
				VALUES (?, 'hash', 'SHA-256', 1024, ?, 'v1', ?)
				""", id, storageStatus, fileFormat);
		return id;
	}

	private UUID insertDocument(UUID company, UUID user, UUID fileObject) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO company_documents (id, company_id, uploaded_by_user_id, company_file_object_id, document_type,
				                               original_name, uploaded_at, document_status)
				VALUES (?, ?, ?, ?, 'CERTIFICATE', '인증서.pdf', now(), 'UPLOADED')
				""", id, company, user, fileObject);
		return id;
	}

	private UUID insertRun(UUID document, int attemptNo, int extractionVersion, String aiJobId) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO company_document_extraction_runs (id, company_document_id, run_status, ai_job_id, attempt_no,
				                                              content_version, file_hash, extraction_version)
				VALUES (?, ?, 'QUEUED', ?, ?, 1, 'hash', ?)
				""", id, document, aiJobId, attemptNo, extractionVersion);
		return id;
	}

	private UUID insertExtractedValue(UUID run) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO company_document_extracted_values (id, company_document_extraction_run_id, field_code,
				                                               item_order, proposed_value_json, proposal_status,
				                                               candidate_id)
				VALUES (?, ?, 'EMPLOYEE_COUNT', 0, '12'::jsonb, 'PROPOSED', 'cand-1')
				""", id, run);
		return id;
	}

	private void insertReview(UUID value, UUID reviewer, String result, String finalValue) {
		jdbc.update("""
				INSERT INTO company_document_value_reviews (id, company_document_extracted_value_id, reviewer_user_id,
				                                            review_result, final_value_json, reviewed_at)
				VALUES (?, ?, ?, ?, ?::jsonb, now())
				""", IdGenerator.newId(), value, reviewer, result, finalValue);
	}

	private static void assertRejected(Runnable statement, String constraintName) {
		assertThatThrownBy(statement::run)
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining(constraintName);
	}
}

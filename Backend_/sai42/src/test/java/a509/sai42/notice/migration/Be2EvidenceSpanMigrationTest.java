package a509.sai42.notice.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.support.IntegrationTest;

/**
 * 009 evidence_span(V202610281912_02), 123 → 009 FK(V202610281913_02), 009 → 006 FK(V202610291906_02)를 검증한다.
 * 008 FK는 보류 상태이므로 document_section_id는 아무 UUID나 넣을 수 있어야 한다.
 */
@IntegrationTest
class Be2EvidenceSpanMigrationTest {

	private static final String VALID_QUALITY_STATE = """
		{"collection_status":"SUCCEEDED","extraction_status":"RUNNING",
		 "normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}""";

	@Autowired
	JdbcTemplate jdbcTemplate;

	@Test
	void 근거_구간이_저장되고_상태는_공통이_아닌_009_DOMAIN을_쓴다() {
		UUID id = insertSpan(document(), "span-1", "AVAILABLE");

		assertThat(jdbcTemplate.queryForObject(
			"SELECT availability_status FROM evidence_span WHERE id = ?", String.class, id)).isEqualTo("AVAILABLE");
		assertThat(jdbcTemplate.queryForObject("""
				SELECT domain_name FROM information_schema.columns
				WHERE table_schema = 'public' AND table_name = 'evidence_span' AND column_name = 'availability_status'
				""", String.class)).isEqualTo("d_evidence_span_availability_status");
	}

	@Test
	void 문서는_있는_006만_참조하고_구획_FK는_보류라_없는_구획도_참조할_수_있다() {
		String insert = """
				INSERT INTO evidence_span (id, document_id, document_section_id, span_key, quote_text, location_json,
				                           content_hash, availability_status)
				VALUES (?, ?, ?, 'span-1', '인용문', '{}'::jsonb, encode(sha256(convert_to('인용문', 'UTF8')), 'hex'), 'AVAILABLE')
				""";
		jdbcTemplate.update(insert, UUID.randomUUID(), document(), UUID.randomUUID());

		assertThatThrownBy(() -> jdbcTemplate.update(insert, UUID.randomUUID(), UUID.randomUUID(), null))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("fk_evidence_span_document");
		assertThat(jdbcTemplate.queryForList("""
				SELECT conname FROM pg_constraint WHERE conrelid = 'evidence_span'::regclass AND contype = 'f'
				""", String.class)).containsExactly("fk_evidence_span_document");
	}

	@Test
	void 근거가_참조하는_문서는_삭제할_수_없다() {
		UUID documentId = document();
		insertSpan(documentId, "span-1", "AVAILABLE");

		assertThatThrownBy(() -> jdbcTemplate.update("DELETE FROM document WHERE id = ?", documentId))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	@ParameterizedTest
	@ValueSource(strings = {"BLOCKED", "DELETED", "available"})
	void 사전에_없는_사용_상태는_거절된다(String status) {
		assertThatThrownBy(() -> insertSpan(document(), "span-1", status))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("d_evidence_span_availability_status");
	}

	@Test
	void 같은_문서의_span_key는_한_번만_쓴다() {
		UUID documentId = document();
		insertSpan(documentId, "span-1", "AVAILABLE");

		assertThatThrownBy(() -> insertSpan(documentId, "span-1", "SOURCE_DELETED"))
			.isInstanceOf(DataIntegrityViolationException.class);
		insertSpan(document(), "span-1", "AVAILABLE");
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"' ' | 인용문 | {\"page\": 1} | null | null", "span-1 |  | {\"page\": 1} | null | null",
		"span-1 | 인용문 | [] | null | null", "span-1 | 인용문 | {\"page\": 1} | 10 | 9"})
	void 공백_문자열_객체가_아닌_위치_역전된_구간은_거절된다(String row) {
		String[] v = row.split("\\|");
		String spanKey = v[0].strip().replace("'", "");
		String quote = v[1].strip();
		Integer start = "null".equals(v[3].strip()) ? null : Integer.valueOf(v[3].strip());
		Integer end = "null".equals(v[4].strip()) ? null : Integer.valueOf(v[4].strip());

		assertThatThrownBy(() -> insertSpan(document(), spanKey.isEmpty() ? " " : spanKey, quote, v[2].strip(), start, end))
			.isInstanceOf(org.springframework.dao.DataAccessException.class);
	}

	@Test
	void 내용_해시가_인용문_SHA256과_다르면_거절된다() {
		assertThatThrownBy(() -> jdbcTemplate.update("""
				INSERT INTO evidence_span (id, document_id, span_key, quote_text, location_json, content_hash,
				                           availability_status)
				VALUES (?, ?, 'span-x', '인용문', '{}'::jsonb, 'hash', 'AVAILABLE')
				""", UUID.randomUUID(), document()))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void 시작과_끝이_같은_구간과_위치_없는_구간은_허용된다() {
		insertSpan(document(), "span-1", "인용문", "{\"page\": 1}", 3, 3);
		insertSpan(document(), "span-2", "인용문", "{\"page\": 1}", 3, null);
	}

	@Test
	void 근거는_가용성_AVAILABLE에서_SOURCE_DELETED로만_바꿀_수_있다() {
		UUID id = insertSpan(document(), "span-1", "AVAILABLE");

		assertThatThrownBy(() -> jdbcTemplate.update("UPDATE evidence_span SET page_no = 2 WHERE id = ?", id))
			.isInstanceOf(DataIntegrityViolationException.class);
		jdbcTemplate.update("UPDATE evidence_span SET availability_status = 'SOURCE_DELETED' WHERE id = ?", id);
		assertThatThrownBy(() -> jdbcTemplate.update(
			"UPDATE evidence_span SET availability_status = 'AVAILABLE' WHERE id = ?", id))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void 공고_일정은_있는_근거만_참조할_수_있다() {
		UUID revisionId = insertRevision(insertOpportunity());
		UUID spanId = insertSpan(document(), "span-1", "AVAILABLE");

		insertDeadline(revisionId, "schedule-1", spanId);
		insertDeadline(revisionId, "schedule-2", null);
		assertThatThrownBy(() -> insertDeadline(revisionId, "schedule-3", UUID.randomUUID()))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("fk_opportunity_deadlines_evidence_span");
	}

	@Test
	void 일정이_참조하는_근거는_삭제할_수_없다() {
		UUID spanId = insertSpan(document(), "span-1", "AVAILABLE");
		insertDeadline(insertRevision(insertOpportunity()), "schedule-1", spanId);

		assertThatThrownBy(() -> jdbcTemplate.update("DELETE FROM evidence_span WHERE id = ?", spanId))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	private UUID document() {
		return MigrationTestRows.insertDocument(jdbcTemplate);
	}

	private UUID insertSpan(UUID documentId, String spanKey, String availabilityStatus) {
		UUID id = UUID.randomUUID();
		jdbcTemplate.update("""
				INSERT INTO evidence_span (id, document_id, span_key, quote_text, location_json, content_hash,
				                           availability_status)
				VALUES (?, ?, ?, '인용문', '{"page": 1}'::jsonb, encode(sha256(convert_to('인용문', 'UTF8')), 'hex'), ?)
				""", id, documentId, spanKey, availabilityStatus);
		return id;
	}

	/** 009 규칙(M3): content_hash는 인용문 SHA-256으로 맞춘다. */
	private UUID insertSpan(UUID documentId, String spanKey, String quote, String locationJson, Integer start,
		Integer end) {
		UUID id = UUID.randomUUID();
		jdbcTemplate.update("""
				INSERT INTO evidence_span (id, document_id, span_key, quote_text, location_json, start_offset, end_offset,
				                           content_hash, availability_status)
				VALUES (?, ?, ?, ?, CAST(? AS jsonb), ?, ?, encode(sha256(convert_to(?, 'UTF8')), 'hex'), 'AVAILABLE')
				""", id, documentId, spanKey, quote, locationJson, start, end, quote);
		return id;
	}

	private void insertDeadline(UUID revisionId, String sourceScheduleKey, UUID evidenceSpanId) {
		jdbcTemplate.update("""
				INSERT INTO opportunity_deadlines (id, opportunity_revision_id, evidence_span_id, item_id,
				                                   source_schedule_key, schedule_type, timezone_name, schedule_raw,
				                                   interpretation_status)
				VALUES (?, ?, ?, ?, ?, 'REGISTRATION', 'Asia/Seoul', '2026-11-05 10:00', 'NOT_COLLECTED')
				""", UUID.randomUUID(), revisionId, evidenceSpanId, sourceScheduleKey, sourceScheduleKey);
	}

	private UUID insertOpportunity() {
		UUID id = UUID.randomUUID();
		jdbcTemplate.update("""
				INSERT INTO opportunity (id, source_system, first_seen_at, last_seen_at, record_status, opportunity_kind,
				                         unit_type, source_record_key, source_unit_key)
				VALUES (?, 'G2B', now(), now(), 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
				""", id, UUID.randomUUID().toString());
		return id;
	}

	private UUID insertRevision(UUID opportunityId) {
		UUID id = UUID.randomUUID();
		jdbcTemplate.update("""
				INSERT INTO opportunity_revision (id, opportunity_id, revision_no, notice_title, schema_version,
				                                  structure_version, input_hash, canonical_hash, canonical_payload,
				                                  input_source_refs_json, input_components_json, quality_state_json, overall_status,
				                                  current_transition_seq, history_completeness, revision_status)
				VALUES (?, ?, 1, '테스트 공고', '1', 'v1', ?, 'canonical', '{}'::jsonb, '[]'::jsonb, '{"schema":"1","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb, ?::jsonb,
				        'NOT_READY', 1, 'COMPLETE', 'DRAFT')
				""", id, opportunityId, UUID.randomUUID().toString(), VALID_QUALITY_STATE);
		return id;
	}
}

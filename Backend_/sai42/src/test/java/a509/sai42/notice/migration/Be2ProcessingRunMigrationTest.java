package a509.sai42.notice.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.support.IntegrationTest;

/**
 * 015 processing_run(V202611032100_02 DOMAIN, V202611032101_02 테이블, V202611032102_02 FK)을 검증한다.
 * 1차 범위(BE3 수용 2026-11-03): run_type DOCUMENT_PIPELINE 1값, run_status 5값, QUALITY_TRANSITION은 run_type·run_status NULL.
 * 002·003·006 행은 제약만 만족하는 테스트 전용 값이다.
 */
@IntegrationTest
class Be2ProcessingRunMigrationTest {

	private static final Instant T = Instant.parse("2026-11-03T18:00:00Z");
	private static final String QUALITY = "{\"collection_status\":\"RUNNING\",\"extraction_status\":\"NOT_STARTED\","
		+ "\"normalization_status\":\"NOT_STARTED\",\"review_status\":\"UNREVIEWED\"}";
	private static final String ENVELOPE = "{\"overall_status\":\"NOT_READY\",\"quality_state_json\":" + QUALITY + "}";
	private static final String INSERT_TRANSITION = """
		INSERT INTO processing_run (id, opportunity_revision_id, event_type, policy_version, transition_seq, idempotency_key,
		    previous_quality_json, next_quality_json, actor_type, actor_ref, occurred_at, reason_code, reason_text,
		    run_type, run_status)
		VALUES (?, ?, 'QUALITY_TRANSITION', 'test', ?, ?, ?::jsonb, ?::jsonb, 'SYSTEM', 'test', ?, 'TEST', 'test', ?, ?)
		""";
	private static final String INSERT_PROCESSING = """
		INSERT INTO processing_run (id, opportunity_revision_id, document_id, event_type, run_type, run_status,
		    policy_version, attempt_no, content_version, file_hash, transition_seq)
		VALUES (?, ?, ?, 'PROCESSING', ?, ?, 'test', ?, ?, ?, ?)
		""";

	@Autowired
	JdbcTemplate jdbc;

	UUID revisionId;
	UUID otherRevisionId;
	UUID documentId;

	@BeforeEach
	void setUp() {
		revisionId = revision();
		otherRevisionId = revision();
		documentId = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO document (id, opportunity_revision_id, source_document_key, document_role, original_name,
			                      source_refs_json, download_status, extraction_status, document_status)
			VALUES (?, ?, ?, 'SPECIFICATION_ATTACHMENT', '제안요청서.hwp', '[]'::jsonb, 'DOWNLOADED', 'NOT_STARTED', 'ACTIVE')
			""", documentId, revisionId, "key-" + documentId);
	}

	@ParameterizedTest
	@CsvSource({
		"d_processing_run_run_type, DOCUMENT_PIPELINE, true",
		"d_processing_run_run_type, NOTICE_POSTPROCESS, false",
		"d_processing_run_run_type, document_pipeline, false",
		"d_processing_run_run_status, QUEUED, true",
		"d_processing_run_run_status, PROCESSING, true",
		"d_processing_run_run_status, SUCCEEDED, true",
		"d_processing_run_run_status, FAILED, true",
		"d_processing_run_run_status, CANCELLED, true",
		"d_processing_run_run_status, RUNNING, false",
		"d_processing_run_run_status, PARTIAL, false"})
	void 사전_값(String domain, String value, boolean accepted) {
		assertThat(castsTo(domain, value)).isEqualTo(accepted);
	}

	@Test
	void 품질_전이는_초기_봉투_seq1과_필수_컬럼으로_들어가고_run_type_run_status는_NULL이어야_한다() {
		insertTransition(revisionId, 1, "k1", "{\"initial\": true}", null, null);

		// 초기 봉투는 seq=1에서만
		assertThatThrownBy(() -> insertTransition(revisionId, 2, "k2", "{\"initial\": true}", null, null))
			.isInstanceOf(DataIntegrityViolationException.class);
		// 일반 봉투는 구조 검사
		assertThatThrownBy(() -> insertTransition(revisionId, 2, "k2", "{\"overall_status\":\"READY\"}", null, null))
			.isInstanceOf(DataIntegrityViolationException.class);
		// QT 행의 run_type/run_status 금지
		assertThatThrownBy(() -> insertTransition(revisionId, 2, "k2", ENVELOPE, "DOCUMENT_PIPELINE", "QUEUED"))
			.isInstanceOf(DataIntegrityViolationException.class);
		// 같은 seq·같은 멱등 키 거절
		insertTransition(revisionId, 2, "k2", ENVELOPE, null, null);
		assertThatThrownBy(() -> insertTransition(revisionId, 2, "k3", ENVELOPE, null, null))
			.isInstanceOf(DataIntegrityViolationException.class);
		assertThatThrownBy(() -> insertTransition(revisionId, 3, "k2", ENVELOPE, null, null))
			.isInstanceOf(DataIntegrityViolationException.class);
		// 다른 버전은 seq가 겹쳐도 된다
		insertTransition(otherRevisionId, 1, "k1", "{\"initial\": true}", null, null);
	}

	@Test
	void 문서_PROCESSING은_DOCUMENT_PIPELINE과_시도_정보가_필수이고_전이_컬럼은_금지다() {
		insertProcessing(revisionId, documentId, "DOCUMENT_PIPELINE", "QUEUED", 1, 1L, "sha", null);

		// run_type·run_status 필수
		assertThatThrownBy(() -> insertProcessing(revisionId, documentId, null, "QUEUED", 2, 1L, "sha", null))
			.isInstanceOf(DataIntegrityViolationException.class);
		// 문서 행은 attempt·content_version·file_hash 필수
		assertThatThrownBy(() -> insertProcessing(revisionId, documentId, "DOCUMENT_PIPELINE", "QUEUED", null, 1L, "sha", null))
			.isInstanceOf(DataIntegrityViolationException.class);
		assertThatThrownBy(() -> insertProcessing(revisionId, documentId, "DOCUMENT_PIPELINE", "QUEUED", 2, 1L, " ", null))
			.isInstanceOf(DataIntegrityViolationException.class);
		// 같은 문서·같은 attempt 거절
		assertThatThrownBy(() -> insertProcessing(revisionId, documentId, "DOCUMENT_PIPELINE", "QUEUED", 1, 1L, "sha", null))
			.isInstanceOf(DataIntegrityViolationException.class);
		// PROCESSING에 전이 컬럼 금지
		assertThatThrownBy(() -> insertProcessing(revisionId, documentId, "DOCUMENT_PIPELINE", "QUEUED", 2, 1L, "sha", 7L))
			.isInstanceOf(DataIntegrityViolationException.class);
		// 문서는 같은 공고 버전 소속이어야 한다(복합 FK)
		assertThatThrownBy(() -> insertProcessing(otherRevisionId, documentId, "DOCUMENT_PIPELINE", "QUEUED", 2, 1L, "sha", null))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void 공고_수준_PROCESSING은_run_type_값이_등록되기_전이라_기록할_수_없다() {
		// document_id NULL인 PROCESSING 행에 쓸 run_type 값이 DOMAIN에 없다(1차 범위 밖, 후속 마이그레이션에서 추가)
		assertThat(castsTo("d_processing_run_run_type", "NOTICE_LEVEL")).isFalse();
	}

	private void insertTransition(UUID revision, long seq, String key, String previous, String runType, String runStatus) {
		jdbc.update(INSERT_TRANSITION, IdGenerator.newId(), revision, seq, key, previous, ENVELOPE, Timestamp.from(T),
			runType, runStatus);
	}

	private void insertProcessing(UUID revision, UUID document, String runType, String runStatus, Integer attemptNo,
		Long contentVersion, String fileHash, Long transitionSeq) {
		jdbc.update(INSERT_PROCESSING, IdGenerator.newId(), revision, document, runType, runStatus, attemptNo,
			contentVersion, fileHash, transitionSeq);
	}

	private boolean castsTo(String domain, String value) {
		try {
			jdbc.queryForObject("SELECT CAST(? AS " + domain + ")", String.class, value);
			return true;
		} catch (DataIntegrityViolationException e) {
			return false;
		}
	}

	private UUID revision() {
		UUID opportunityId = IdGenerator.newId();
		String noticeNo = "R26PRN" + UUID.randomUUID().toString().substring(0, 8);
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", opportunityId, noticeNo, Timestamp.from(T), Timestamp.from(T), noticeNo);
		UUID revision = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, notice_title, schema_version, structure_version,
			    input_hash, canonical_hash, canonical_payload, input_source_refs_json, input_components_json, quality_state_json, overall_status,
			    current_transition_seq, history_completeness, revision_status)
			VALUES (?, ?, 1, '테스트', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb, '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb, ?::jsonb, 'NOT_READY', 1, 'UNKNOWN', 'DRAFT')
			""", revision, opportunityId, "in-" + revision, "cn-" + revision, QUALITY);
		return revision;
	}
}

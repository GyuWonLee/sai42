package a509.sai42.notice.quality;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.notice.quality.DocumentProcessingRunRecorder.Started;
import a509.sai42.notice.quality.DocumentProcessingRunRecorder.Terminal;
import a509.sai42.support.IntegrationTest;

/**
 * 015 문서 PROCESSING 행(DOCUMENT_PIPELINE) 시작·진행·종료 기록. 002·003·006 값은 테스트 전용이다.
 */
@IntegrationTest
class DocumentProcessingRunRecorderTest {

	private static final Instant T = Instant.parse("2026-11-03T18:00:00Z");

	@Autowired
	DocumentProcessingRunRecorder recorder;

	@Autowired
	JdbcTemplate jdbc;

	UUID revisionId;
	UUID documentId;

	@BeforeEach
	void setUp() {
		revisionId = revision();
		documentId = document(revisionId);
	}

	@Test
	void 시작은_문서_전체_시도_번호를_MAX_1로_발급하고_QUEUED_DOCUMENT_PIPELINE_행을_만든다() {
		Started first = recorder.start(revisionId, documentId, 1, "sha-1", "doc-policy/v1", T);
		Started second = recorder.start(revisionId, documentId, 1, "sha-1", "doc-policy/v1", T.plusSeconds(1));

		assertThat(first.attemptNo()).isEqualTo(1);
		assertThat(second.attemptNo()).isEqualTo(2);
		Map<String, Object> row = run(first.runId());
		assertThat(row.get("event_type")).isEqualTo("PROCESSING");
		assertThat(row.get("run_type")).isEqualTo("DOCUMENT_PIPELINE");
		assertThat(row.get("run_status")).isEqualTo("QUEUED");
		assertThat(row.get("document_id")).isEqualTo(documentId);
		assertThat(row.get("content_version")).isEqualTo(1L);
		assertThat(row.get("file_hash")).isEqualTo("sha-1");
		assertThat(row.get("transition_seq")).isNull();
		// 다른 문서는 1부터
		UUID another = document(revisionId);
		assertThat(recorder.start(revisionId, another, 1, "sha-2", "doc-policy/v1", T).attemptNo()).isEqualTo(1);
	}

	@Test
	void 다른_공고_버전_소속으로는_시작할_수_없다() {
		UUID otherRevision = revision();

		assertThatThrownBy(() -> recorder.start(otherRevision, documentId, 1, "sha", "p", T))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 진행과_종료는_상태_순서대로만_반영되고_종료_뒤에는_바꾸지_못한다() {
		Started started = recorder.start(revisionId, documentId, 1, "sha-1", "p", T);

		assertThat(recorder.finish(started.runId(), Terminal.SUCCEEDED, T.plusSeconds(5), null, null)).isTrue();
		assertThat(recorder.markProcessing(started.runId(), "ai-job-1", T, T.plusSeconds(10))).isFalse();
		assertThat(recorder.finish(started.runId(), Terminal.FAILED, T.plusSeconds(6), "X", "x")).isFalse();
		Map<String, Object> done = run(started.runId());
		assertThat(done.get("run_status")).isEqualTo("SUCCEEDED");
		assertThat(done.get("completed_at")).isEqualTo(Timestamp.from(T.plusSeconds(5)));
		assertThat(done.get("started_at")).isEqualTo(Timestamp.from(T.plusSeconds(5)));

		Started retry = recorder.start(revisionId, documentId, 1, "sha-1", "p", T.plusSeconds(7));
		assertThat(retry.attemptNo()).isEqualTo(2);
		assertThat(recorder.markProcessing(retry.runId(), "ai-job-2", T.plusSeconds(8), T.plusSeconds(20))).isTrue();
		Map<String, Object> processing = run(retry.runId());
		assertThat(processing.get("run_status")).isEqualTo("PROCESSING");
		assertThat(processing.get("ai_job_id")).isEqualTo("ai-job-2");
		assertThat(processing.get("next_poll_at")).isEqualTo(Timestamp.from(T.plusSeconds(20)));
		assertThat(recorder.finish(retry.runId(), Terminal.FAILED, T.plusSeconds(30), "PARSE_FAILED", "손상")).isTrue();
		Map<String, Object> failed = run(retry.runId());
		assertThat(failed.get("run_status")).isEqualTo("FAILED");
		assertThat(failed.get("error_code")).isEqualTo("PARSE_FAILED");
		assertThat(failed.get("next_poll_at")).isNull();
		assertThat(failed.get("started_at")).isEqualTo(Timestamp.from(T.plusSeconds(8)));
	}

	private Map<String, Object> run(UUID id) {
		return jdbc.queryForMap("SELECT * FROM processing_run WHERE id = ?", id);
	}

	private UUID document(UUID revision) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO document (id, opportunity_revision_id, source_document_key, document_role, original_name,
			                      source_refs_json, download_status, extraction_status, document_status)
			VALUES (?, ?, ?, 'SPECIFICATION_ATTACHMENT', '제안요청서.hwp', '[]'::jsonb, 'DOWNLOADED', 'NOT_STARTED', 'ACTIVE')
			""", id, revision, "key-" + id);
		return id;
	}

	private UUID revision() {
		UUID opportunityId = IdGenerator.newId();
		String noticeNo = "R26DPR" + UUID.randomUUID().toString().substring(0, 8);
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
			VALUES (?, ?, 1, '테스트', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb, '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"RUNNING","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', 'DRAFT')
			""", revision, opportunityId, "in-" + revision, "cn-" + revision);
		return revision;
	}
}

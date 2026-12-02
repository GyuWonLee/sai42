package a509.sai42.notice.quality;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.integration.ai.parse.DocumentProcessContract.FileFormat;
import a509.sai42.integration.ai.parse.DocumentProcessContract.FileRef;
import a509.sai42.integration.ai.parse.DocumentProcessContract.Request;
import a509.sai42.integration.ai.parse.DocumentProcessContract.Status;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.Violation;
import a509.sai42.notice.quality.DocumentProcessingRunRecorder.Started;
import a509.sai42.notice.quality.DocumentProcessingRunRecorder.Terminal;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.json.JsonMapper;

/**
 * AI 재접수와 BE2 015 시도 기록의 연결을 실제 DB로 확인한다(ERD 015 현행 기준: 행 id = serviceJobId, 재시도 = 새 행 + 문서 내
 * attempt_no 증가). AI 호출은 하지 않는다. 시도 번호 정책·재시도 횟수·URL 유효기간은 정하지 않는다.
 */
@IntegrationTest
class DocumentParseAttemptLinkTest {

	private static final Instant T = Instant.parse("2026-11-04T09:00:00Z");
	private static final String SHA = "21b8bf56e4bb082b749bc4400c8d54b7d27bf41968aba5e8f31546f6b37bed91";

	@Autowired
	DocumentProcessingRunRecorder recorder;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	JsonMapper jsonMapper;

	@Test
	void 실패한_시도_뒤_재접수는_새_015_행_새_serviceJobId_더_큰_attemptNo이고_aiJobId는_문자열로_남는다() {
		UUID[] ids = revisionWithDocument();
		UUID revisionId = ids[0];
		UUID documentId = ids[1];

		Started first = recorder.start(revisionId, documentId, 1, SHA, "notice-parse/test", T);
		assertThat(recorder.markProcessing(first.runId(), "apj-8262594ff6674cdd", T, T.plusSeconds(30))).isTrue();
		assertThat(recorder.finish(first.runId(), Terminal.FAILED, T.plusSeconds(60), "SIGNED_URL_EXPIRED", "expired"))
			.isTrue();
		Started second = recorder.start(revisionId, documentId, 1, SHA, "notice-parse/test", T.plusSeconds(120));

		assertThat(first.attemptNo()).isEqualTo(1);
		assertThat(second.attemptNo()).isEqualTo(2);
		assertThat(second.runId()).isNotEqualTo(first.runId());
		Map<String, Object> row = jdbc.queryForMap(
			"SELECT ai_job_id, run_status, error_code FROM processing_run WHERE id = ?", first.runId());
		assertThat(row).containsEntry("ai_job_id", "apj-8262594ff6674cdd").containsEntry("run_status", "FAILED")
			.containsEntry("error_code", "SIGNED_URL_EXPIRED");

		// 015 행 id가 serviceJobId, attempt_no가 attemptNo가 된다
		Request retry = Request.notice(second.runId().toString(), second.attemptNo(), documentId.toString(), 1,
			revisionId.toString(), file());
		assertThat(retry.serviceJobId()).isEqualTo(second.runId().toString());
		assertThat(retry.attemptNo()).isEqualTo(2);
	}

	@Test
	void 이전_시도의_결과는_새_시도의_요청과_맞지_않아_받지_않는다() throws Exception {
		String serviceJobId = "7febabb8-ba3e-481a-8325-e7e3c38a4798";
		Request retry = Request.notice(UUID.randomUUID().toString(), 2, "de1e9dc3-a575-43c2-9be5-a7b68d6296c1", 1,
			"07ccb023-e935-4e7e-b39b-c2d90a2557d0", file());
		Status oldStatus;
		byte[] oldResult;
		try (var status = getClass().getResourceAsStream("/ai/parse/03-status.json");
			 var result = getClass().getResourceAsStream("/ai/parse/04-result.json")) {
			oldStatus = jsonMapper.readValue(status.readAllBytes(), Status.class);
			oldResult = result.readAllBytes();
		}

		assertThat(oldStatus.serviceJobId()).isEqualTo(serviceJobId);
		assertThatThrownBy(() -> DocumentProcessVerifier.verifyResult(retry, oldStatus, oldResult, jsonMapper))
			.isInstanceOf(Violation.class);
	}

	private static FileRef file() {
		return new FileRef("https://storage.example.com/example.pdf?signature=EXAMPLE_ONLY",
			Instant.parse("2099-01-01T00:00:00Z"), FileFormat.PDF, "example.pdf", 2494, SHA);
	}

	private UUID[] revisionWithDocument() {
		UUID opportunityId = IdGenerator.newId();
		String noticeNo = "R26PRS" + UUID.randomUUID().toString().substring(0, 8);
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", opportunityId, noticeNo, Timestamp.from(T), Timestamp.from(T), noticeNo);
		UUID revisionId = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, notice_title, schema_version,
			    structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
			    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status)
			VALUES (?, ?, 1, '테스트', 'test', 'test', ?, 'cn', '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"RUNNING","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', 'DRAFT')
			""", revisionId, opportunityId, "in-" + revisionId);
		UUID documentId = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO document (id, opportunity_revision_id, source_document_key, document_role, original_name, source_url,
			                      source_refs_json, download_status, extraction_status, document_status)
			VALUES (?, ?, 'ntceSpecDocUrl1', 'SPECIFICATION_ATTACHMENT', 'example.pdf', 'https://www.g2b.go.kr/x',
			        '[]'::jsonb, 'DOWNLOADED', 'NOT_STARTED', 'ACTIVE')
			""", documentId, revisionId);
		return new UUID[] {revisionId, documentId};
	}
}

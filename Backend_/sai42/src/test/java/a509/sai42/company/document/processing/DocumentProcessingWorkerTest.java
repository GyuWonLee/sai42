package a509.sai42.company.document.processing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.idempotency.RequestHasher;
import a509.sai42.integration.ai.parse.DocumentParseApiClient;
import a509.sai42.integration.ai.parse.DocumentParseApiException;
import a509.sai42.integration.ai.parse.DocumentProcessContract.Accepted;
import a509.sai42.integration.ai.parse.DocumentProcessContract.DocumentDomain;
import a509.sai42.integration.ai.parse.DocumentProcessContract.DocumentStatus;
import a509.sai42.integration.ai.parse.DocumentProcessContract.JobError;
import a509.sai42.integration.ai.parse.DocumentProcessContract.JobStatus;
import a509.sai42.integration.ai.parse.DocumentProcessContract.Request;
import a509.sai42.integration.ai.parse.DocumentProcessContract.Status;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.Correlation;
import a509.sai42.integration.ai.parse.JsonCanonicalization;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.StorageArea;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.json.JsonMapper;

/**
 * 업로드된 기업 문서의 AI 파싱 작업. 실제 DB·로컬 파일 저장소를 쓰고 AI 클라이언트만 가짜로 둔다.
 */
@IntegrationTest
class DocumentProcessingWorkerTest {

	// AI 작업 ID는 DB에서 유일해야 해서 테스트마다 새로 만든다
	private final String aiJob = "apj-" + UUID.randomUUID();
	private static final String PARSE_RESULT = "prs-" + "0".repeat(32);

	@MockitoBean
	DocumentParseApiClient client;

	@Autowired
	DocumentProcessingWorker worker;

	@Autowired
	FileStorage fileStorage;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	JsonMapper jsonMapper;

	private UUID companyId;
	private UUID documentId;
	private String fileHash;

	@BeforeEach
	void setUp() {
		// 다른 테스트가 남긴 업로드 문서는 이 테스트 대상이 아니다
		jdbc.update("UPDATE company_documents SET document_status = 'PROCESSED' WHERE document_status = 'UPLOADED'");
		// 다른 테스트가 남긴 진행 중 시도도 이 테스트 대상이 아니다
		jdbc.update("UPDATE company_document_extraction_runs SET run_status = 'CANCELLED' WHERE run_status IN ('QUEUED', 'PROCESSING')");
		companyId = insertCompany();
		documentId = insertDocument("PROJECT_EVIDENCE");
	}

	@Test
	void 업로드된_문서는_시작해_기업_문서로_접수하고_끝나면_파싱_결과를_저장한다() {
		when(client.submit(any())).thenReturn(accepted());
		worker.runOnce();

		ArgumentCaptor<Request> submitted = ArgumentCaptor.forClass(Request.class);
		verify(client).submit(submitted.capture());
		Request request = submitted.getValue();
		UUID runId = UUID.fromString(request.serviceJobId());
		assertThat(request.documentDomain()).isEqualTo(DocumentDomain.COMPANY);
		assertThat(request.accessScope().companyId()).isEqualTo(companyId.toString());
		assertThat(request.documentId()).isEqualTo(documentId.toString());
		assertThat(request.file().sha256()).isEqualTo(fileHash);
		assertThat(request.attemptNo()).isEqualTo(1);
		assertThat(run(runId)).containsEntry("run_status", "PROCESSING").containsEntry("ai_job_id", aiJob);
		assertThat(documentStatus()).isEqualTo("PROCESSING");

		// 아직 진행 중이면 다음 확인을 예약한다
		when(client.status(any(Correlation.class), eq(aiJob))).thenReturn(status(runId, JobStatus.PROCESSING, null));
		due(runId);
		worker.runOnce();
		assertThat(run(runId)).containsEntry("parse_result_id", null);

		when(client.status(any(Correlation.class), eq(aiJob))).thenReturn(status(runId, JobStatus.SUCCEEDED, null));
		when(client.resultBytes(aiJob)).thenReturn(envelope(runId));
		due(runId);
		worker.runOnce();

		assertThat(run(runId)).containsEntry("parse_result_id", PARSE_RESULT)
			.containsEntry("parse_document_status", "PARSED").containsEntry("run_status", "PROCESSING");
		assertThat(jdbc.queryForObject("SELECT parse_result_json->'parsedDocument'->>'documentId' "
			+ "FROM company_document_extraction_runs WHERE id = ?", String.class, runId)).isEqualTo(documentId.toString());
		// 색인은 기본으로 꺼져 있어 등록 대기로만 표시한다(켜면 이어서 등록)
		assertThat(jdbc.queryForObject("SELECT index_status FROM company_documents WHERE id = ?", String.class,
			documentId)).isEqualTo("QUEUED");
	}

	@Test
	void 다시_할_만한_실패는_새_시도로_세_번까지_하고_그래도_안_되면_처리_실패로_둔다() {
		when(client.submit(any())).thenThrow(
			new DocumentParseApiException(503, "AI_SERVICE_UNAVAILABLE", true, "QUEUE", "AI 일시 장애"));

		for (int attempt = 1; attempt <= 3; attempt++) {
			jdbc.update("UPDATE company_document_extraction_runs SET next_poll_at = now() - interval '1 second' "
				+ "WHERE company_document_id = ? AND run_status = 'QUEUED'", documentId);
			worker.runOnce();
		}

		assertThat(jdbc.queryForList("""
			SELECT attempt_no || ':' || run_status || ':' || error_code FROM company_document_extraction_runs
			WHERE company_document_id = ? ORDER BY attempt_no
			""", String.class, documentId)).containsExactly("1:FAILED:AI_SERVICE_UNAVAILABLE",
			"2:FAILED:AI_SERVICE_UNAVAILABLE", "3:FAILED:AI_SERVICE_UNAVAILABLE");
		assertThat(documentStatus()).isEqualTo("PROCESSING_FAILED");
	}

	@Test
	void 다시_해도_안_되는_실패는_바로_처리_실패로_둔다() {
		when(client.submit(any())).thenReturn(accepted());
		worker.runOnce();
		UUID runId = latestRun();
		when(client.status(any(Correlation.class), eq(aiJob))).thenReturn(status(runId, JobStatus.FAILED,
			new JobError("UNSUPPORTED_FILE", "지원하지 않는 파일", "PARSING", false, Map.of())));
		due(runId);
		worker.runOnce();

		assertThat(run(runId)).containsEntry("run_status", "FAILED").containsEntry("error_code", "UNSUPPORTED_FILE");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM company_document_extraction_runs WHERE company_document_id = ?",
			Integer.class, documentId)).isOne();
		assertThat(documentStatus()).isEqualTo("PROCESSING_FAILED");
	}

	@Test
	void 처리_중에_문서가_바뀌었으면_결과를_버리고_그_시도만_닫는다() {
		when(client.submit(any())).thenReturn(accepted());
		worker.runOnce();
		UUID runId = latestRun();
		jdbc.update("UPDATE company_documents SET content_version = 2 WHERE id = ?", documentId);
		when(client.status(any(Correlation.class), eq(aiJob))).thenReturn(status(runId, JobStatus.SUCCEEDED, null));
		when(client.resultBytes(aiJob)).thenReturn(envelope(runId));
		due(runId);
		worker.runOnce();

		assertThat(run(runId)).containsEntry("run_status", "CANCELLED")
			.containsEntry("error_code", "STALE_PROCESSING_ATTEMPT").containsEntry("parse_result_id", null);
	}

	@Test
	void AI_번호는_접수_직전에_문서별_칸에서_받아_시도에_남긴다() {
		when(client.submit(any())).thenReturn(accepted());
		worker.runOnce();

		UUID runId = latestRun();
		assertThat(numbers(runId)).containsEntry("attempt_no", 1).containsEntry("ai_attempt_no", 1);
		assertThat(documentSeq()).isEqualTo(1);
	}

	@Test
	void 색인_재파싱이_번호를_먼저_가져갔으면_더_큰_번호로_보내고_재시도_횟수는_그대로_센다() {
		when(client.submit(any())).thenThrow(
			new DocumentParseApiException(503, "AI_SERVICE_UNAVAILABLE", true, "QUEUE", "AI 일시 장애"));
		worker.runOnce();
		// 그사이 색인 전용 재파싱이 2~5번을 썼다
		jdbc.update("UPDATE company_documents SET ai_attempt_seq = 5 WHERE id = ?", documentId);
		org.mockito.Mockito.reset(client);
		when(client.submit(any())).thenReturn(accepted(6));
		jdbc.update("UPDATE company_document_extraction_runs SET next_poll_at = now() - interval '1 second' "
			+ "WHERE company_document_id = ? AND run_status = 'QUEUED'", documentId);
		worker.runOnce();

		ArgumentCaptor<Request> submitted = ArgumentCaptor.forClass(Request.class);
		verify(client).submit(submitted.capture());
		assertThat(submitted.getValue().attemptNo()).isEqualTo(6);
		UUID runId = latestRun();
		assertThat(numbers(runId)).containsEntry("attempt_no", 2).containsEntry("ai_attempt_no", 6);
		assertThat(documentSeq()).isEqualTo(6);

		// 결과 확인·결과 저장도 AI에 보낸 번호(6)로 대조한다
		when(client.status(any(Correlation.class), eq(aiJob))).thenReturn(status(runId, JobStatus.SUCCEEDED, null, 6));
		when(client.resultBytes(aiJob)).thenReturn(envelope(runId, 6));
		due(runId);
		worker.runOnce();
		assertThat(run(runId)).containsEntry("parse_result_id", PARSE_RESULT).containsEntry("run_status", "PROCESSING");
	}

	@Test
	void 번호를_받은_뒤_접수_전에_멈췄다가_다시_잡으면_같은_번호로_보내고_새로_받지_않는다() {
		// 시도를 만들고 번호만 받은 상태(접수 결과는 남지 않음)
		when(client.submit(any())).thenThrow(new IllegalStateException("접수 중 종료"));
		worker.runOnce();
		UUID runId = jdbc.queryForObject("SELECT id FROM company_document_extraction_runs WHERE company_document_id = ? AND attempt_no = 1",
			UUID.class, documentId);
		jdbc.update("""
			UPDATE company_document_extraction_runs SET run_status = 'QUEUED', error_code = NULL, completed_at = NULL,
			    next_poll_at = now() - interval '1 second', lease_token = NULL, lease_expires_at = NULL
			WHERE id = ?
			""", runId);
		jdbc.update("DELETE FROM company_document_extraction_runs WHERE company_document_id = ? AND id <> ?", documentId, runId);
		assertThat(numbers(runId)).containsEntry("ai_attempt_no", 1);
		org.mockito.Mockito.reset(client);
		when(client.submit(any())).thenReturn(accepted());

		worker.runOnce();

		ArgumentCaptor<Request> submitted = ArgumentCaptor.forClass(Request.class);
		verify(client).submit(submitted.capture());
		assertThat(submitted.getValue().attemptNo()).isEqualTo(1);
		assertThat(submitted.getValue().serviceJobId()).isEqualTo(runId.toString());
		assertThat(documentSeq()).isEqualTo(1);
	}

	@Test
	void 아직_처리하지_않은_시도가_없으면_AI를_부르지_않는다() {
		jdbc.update("UPDATE company_documents SET document_status = 'PROCESSED' WHERE id = ?", documentId);
		worker.runOnce();
		verify(client, never()).submit(any());
	}

	private Accepted accepted() {
		return accepted(1);
	}

	private Accepted accepted(int aiAttemptNo) {
		return new Accepted(null, aiJob, aiAttemptNo, documentId.toString(), 1L, null, fileHash, JobStatus.QUEUED, null, null,
			"p1");
	}

	private Status status(UUID runId, JobStatus jobStatus, JobError error) {
		return status(runId, jobStatus, error, 1);
	}

	private Status status(UUID runId, JobStatus jobStatus, JobError error, int aiAttemptNo) {
		boolean done = jobStatus == JobStatus.SUCCEEDED;
		return new Status(runId.toString(), aiJob, aiAttemptNo, DocumentDomain.COMPANY, documentId.toString(), 1L, null,
			jobStatus, null, null, done, done ? PARSE_RESULT : null, done ? hash(runId, aiAttemptNo) : null,
			done ? DocumentStatus.PARSED : null, null, false, aiAttemptNo, false, error, "p1", null);
	}

	private byte[] envelope(UUID runId) {
		return envelope(runId, 1);
	}

	private byte[] envelope(UUID runId, int aiAttemptNo) {
		Map<String, Object> body = body(runId, aiAttemptNo);
		body.put("resultContentSha256", JsonCanonicalization.sha256Hex(body(runId, aiAttemptNo)));
		return jsonMapper.writeValueAsBytes(body);
	}

	private String hash(UUID runId, int aiAttemptNo) {
		return JsonCanonicalization.sha256Hex(body(runId, aiAttemptNo));
	}

	private Map<String, Object> body(UUID runId, int aiAttemptNo) {
		Map<String, Object> parsed = new LinkedHashMap<>();
		parsed.put("parseSchemaVersion", "parse-local-0.1");
		parsed.put("parseResultId", PARSE_RESULT);
		parsed.put("documentId", documentId.toString());
		parsed.put("fileSha256", fileHash);
		parsed.put("documentStatus", "PARSED");
		parsed.put("coverage", Map.of("state", "COMPLETE"));
		parsed.put("versions", Map.of("pipelineVersion", "p1"));
		parsed.put("blocks", List.of());
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("resultEnvelopeVersion", "parse-api-result-0.1");
		body.put("serviceJobId", runId.toString());
		body.put("attemptNo", aiAttemptNo);
		body.put("aiJobId", aiJob);
		body.put("documentDomain", "COMPANY");
		body.put("documentId", documentId.toString());
		body.put("contentVersion", 1);
		body.put("noticeVersionId", null);
		body.put("file", Map.of("sha256", fileHash));
		body.put("parsedDocument", parsed);
		return body;
	}

	private void due(UUID runId) {
		jdbc.update("UPDATE company_document_extraction_runs SET next_poll_at = now() - interval '1 second' WHERE id = ?",
			runId);
	}

	private Map<String, Object> run(UUID runId) {
		return jdbc.queryForMap("""
			SELECT run_status, ai_job_id, error_code, parse_result_id, parse_document_status
			FROM company_document_extraction_runs WHERE id = ?
			""", runId);
	}

	private Map<String, Object> numbers(UUID runId) {
		return jdbc.queryForMap("SELECT attempt_no, ai_attempt_no FROM company_document_extraction_runs WHERE id = ?", runId);
	}

	private int documentSeq() {
		return jdbc.queryForObject("SELECT ai_attempt_seq FROM company_documents WHERE id = ?", Integer.class, documentId);
	}

	private UUID latestRun() {
		return jdbc.queryForObject("SELECT id FROM company_document_extraction_runs WHERE company_document_id = ? "
			+ "ORDER BY attempt_no DESC LIMIT 1", UUID.class, documentId);
	}

	private String documentStatus() {
		return jdbc.queryForObject("SELECT document_status FROM company_documents WHERE id = ?", String.class, documentId);
	}

	private UUID insertCompany() {
		UUID id = IdGenerator.newId();
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		jdbc.update("INSERT INTO companies (id, business_registration_no, company_status) VALUES (?, ?, 'ACTIVE')", id,
			brn);
		return id;
	}

	private UUID insertDocument(String documentType) {
		UUID user = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO users (id, email_normalized, email_domain, display_name, password_hash, service_role,
			                   account_status, email_verified_at)
			VALUES (?, ?, 'sai42.kr', '테스트', '{bcrypt}hash', 'USER', 'ACTIVE', now())
			""", user, "user-" + user + "@sai42.kr");
		byte[] content = ("%PDF-1.4 " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
		fileHash = RequestHasher.sha256(content);
		String key = companyId + "/" + UUID.randomUUID() + ".pdf";
		fileStorage.store(StorageArea.COMPANY_DOCUMENTS, key, new ByteArrayInputStream(content), "application/pdf");
		UUID file = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_file_objects (id, storage_uri, content_hash, hash_algorithm, byte_size, storage_status,
			                                  retention_policy_version, file_format)
			VALUES (?, ?, ?, 'SHA-256', ?, 'STORED', 'v1', 'PDF')
			""", file, StorageArea.COMPANY_DOCUMENTS.prefix() + "/" + key, fileHash, content.length);
		UUID document = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_documents (id, company_id, uploaded_by_user_id, company_file_object_id, document_type,
			                               original_name, uploaded_at, document_status)
			VALUES (?, ?, ?, ?, ?, '실적.pdf', now(), 'UPLOADED')
			""", document, companyId, user, file, documentType);
		return document;
	}
}

package a509.sai42.company.document.processing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.integration.ai.index.DocumentIndexApiClient;
import a509.sai42.integration.ai.index.DocumentIndexApiClient.IndexRequest;
import a509.sai42.integration.ai.index.DocumentIndexApiClient.IndexResult;
import a509.sai42.integration.ai.index.DocumentIndexApiException;
import a509.sai42.integration.ai.parse.DocumentParseApiClient;
import a509.sai42.integration.ai.parse.DocumentParseApiException;
import a509.sai42.integration.ai.parse.DocumentProcessContract.Accepted;
import a509.sai42.integration.ai.parse.DocumentProcessContract.DocumentDomain;
import a509.sai42.integration.ai.parse.DocumentProcessContract.DocumentStatus;
import a509.sai42.integration.ai.parse.DocumentProcessContract.JobStatus;
import a509.sai42.integration.ai.parse.DocumentProcessContract.Request;
import a509.sai42.integration.ai.parse.DocumentProcessContract.RequestDisposition;
import a509.sai42.integration.ai.parse.DocumentProcessContract.Status;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.Correlation;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.support.IntegrationTest;

/**
 * 기업 문서 AI 색인 등록·만료 전 재등록 단계. 실제 DB를 쓰고, 색인을 켠 설정과 가짜 색인·파싱 클라이언트로 단계를 직접 만든다
 * (기본 설정은 꺼져 있어 처리 작업에서는 돌지 않는다).
 */
@IntegrationTest
class DocumentIndexStepTest {

	private static final String SHA = "d".repeat(64);
	private static final Instant FAR = Instant.now().plus(7, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);

	@Autowired
	DocumentProcessingRepository runs;

	@Autowired
	DocumentIndexRefreshRepository refreshes;

	@Autowired
	FileStorage fileStorage;

	@Autowired
	TransactionTemplate transactions;

	@Autowired
	ProcessingWrites writes;

	@Autowired
	DocumentProcessingProperties defaults;

	@Autowired
	JdbcTemplate jdbc;

	private final DocumentIndexApiClient client = mock(DocumentIndexApiClient.class);
	private final DocumentParseApiClient parse = mock(DocumentParseApiClient.class);
	private DocumentIndexStep step;
	private UUID companyId;

	@BeforeEach
	void setUp() {
		// 다른 테스트가 남긴 등록·재파싱 대상은 이 테스트 대상이 아니다
		jdbc.update("""
			UPDATE company_documents SET index_status = 'NOT_REQUESTED', index_next_retry_at = NULL,
			    index_refresh_service_job_id = NULL, index_refresh_attempt_no = NULL, index_refresh_ai_job_id = NULL,
			    index_refresh_started_at = NULL
			WHERE index_status IN ('QUEUED', 'FAILED', 'PROCESSING', 'READY', 'REFRESHING')
			""");
		jdbc.update("""
			UPDATE company_documents SET index_status = 'DELETED', index_next_retry_at = NULL
			WHERE index_status = 'DELETE_PENDING'
			""");
		DocumentProcessingProperties enabled = new DocumentProcessingProperties(defaults.pollInterval(),
			defaults.signedUrlTtl(), defaults.lease(), defaults.maxAttempts(), defaults.maxModelCalls(),
			defaults.retryBackoff(), defaults.processingTimeout(), defaults.batchSize(), true,
			defaults.indexRetryBackoff(), defaults.indexRefreshBefore(), defaults.extractionEnabled());
		StaticListableBeanFactory beans = new StaticListableBeanFactory(Map.of("indexClient", client, "parseClient", parse));
		step = new DocumentIndexStep(beans.getBeanProvider(DocumentIndexApiClient.class),
			beans.getBeanProvider(DocumentParseApiClient.class), runs, refreshes, fileStorage, transactions, writes, enabled);
		companyId = insertCompany();
	}

	@Test
	void 기본_설정에서는_색인이_꺼져_있고_만료_하루_전에_갱신한다() {
		assertThat(defaults.indexEnabled()).isFalse();
		assertThat(defaults.indexRefreshBefore()).hasDays(1);
	}

	@Test
	void 색인_대상_파싱_작업으로_등록하고_색인_버전과_만료_시각을_남긴다() {
		UUID document = insertDocument();
		String oldJob = "apj-old-" + UUID.randomUUID(), latestJob = "apj-new-" + UUID.randomUUID();
		queue(document, oldJob, 1);
		queue(document, latestJob, 2);
		// 옛 번호의 결과는 새 색인 대상을 덮지 않는다
		queue(document, oldJob, 1);
		when(client.register(anyString(), any())).thenReturn(new IndexResult("idx-1", FAR));

		assertThat(step.runOnce()).isEqualTo(1);

		ArgumentCaptor<IndexRequest> request = ArgumentCaptor.forClass(IndexRequest.class);
		verify(client).register(eq(document.toString()), request.capture());
		assertThat(request.getValue()).isEqualTo(IndexRequest.company(latestJob, 1, companyId.toString()));
		assertThat(index(document)).containsEntry("index_status", "READY").containsEntry("index_version", "idx-1")
			.containsEntry("index_next_retry_at", null).containsEntry("index_last_error", null)
			.containsEntry("index_expires_at", Timestamp.from(FAR));
	}

	@Test
	void 실패하면_오류_코드를_남기고_재시도_시각까지_다시_하지_않는다() {
		UUID document = insertDocument();
		queue(document, "apj-" + UUID.randomUUID(), 1);
		when(client.register(anyString(), any())).thenThrow(
			new DocumentIndexApiException("AI_SERVICE_UNAVAILABLE", "AI 일시 장애"));

		step.runOnce();

		Map<String, Object> index = index(document);
		assertThat(index).containsEntry("index_status", "FAILED")
			.containsEntry("index_last_error", "AI_SERVICE_UNAVAILABLE");
		assertThat(((Timestamp) index.get("index_next_retry_at")).toInstant())
			.isCloseTo(Instant.now().plus(defaults.indexRetryBackoff()), within(1, ChronoUnit.MINUTES));
		assertThat(step.runOnce()).isZero();
	}

	@Test
	void 등록하는_사이에_새_파싱_결과로_다시_대기가_되면_이전_등록_결과는_버린다() {
		UUID document = insertDocument();
		queue(document, "apj-" + UUID.randomUUID(), 1);
		when(client.register(anyString(), any())).thenAnswer(invocation -> {
			runs.queueIndex(document, "apj-" + UUID.randomUUID(), 2, Instant.now());
			return new IndexResult("idx-old", FAR);
		});

		step.runOnce();

		assertThat(index(document)).containsEntry("index_status", "QUEUED").containsEntry("index_version", null);
	}

	@Test
	void 등록이_만료나_옛_작업으로_거절되면_같은_작업으로_다시_하지_않고_새_번호로_재파싱한다() {
		UUID expired = insertDocument(), stale = insertDocument();
		String expiredJob = "apj-" + UUID.randomUUID();
		queue(expired, expiredJob, 1);
		queue(stale, "apj-" + UUID.randomUUID(), 1);
		jdbc.update("UPDATE company_documents SET ai_attempt_seq = 1 WHERE id IN (?, ?)", expired, stale);
		when(client.register(eq(expired.toString()), any())).thenThrow(
			new DocumentIndexApiException(410, "RESULT_EXPIRED", "만료"));
		when(client.register(eq(stale.toString()), any())).thenThrow(
			new DocumentIndexApiException(409, "AI_INDEX_STALE_ATTEMPT", "옛 작업"));
		// 재파싱 접수는 이번 확인에서 보지 않는다
		when(parse.submit(any())).thenThrow(new DocumentParseApiException(null, DocumentParseApiException.TRANSPORT_ERROR,
			null, null, "연결 실패"));

		step.runOnce();

		assertThat(refresh(expired)).containsEntry("index_status", "REFRESHING").containsEntry("ai_attempt_seq", 2)
			.containsEntry("index_refresh_attempt_no", 2).containsEntry("index_refresh_failures", 1)
			.containsEntry("index_last_error", "RESULT_EXPIRED").containsEntry("index_source_ai_job_id", expiredJob);
		assertThat(refresh(stale)).containsEntry("index_status", "REFRESHING")
			.containsEntry("index_last_error", "AI_INDEX_STALE_ATTEMPT");
		verify(client, times(1)).register(eq(expired.toString()), any());
	}

	@Test
	void 만료가_다가온_색인은_새_번호로_다시_파싱해_새_작업으로_다시_등록하고_처리_상태는_그대로다() {
		UUID document = insertDocument();
		insertRun(document);
		ready(document, "apj-old-" + UUID.randomUUID(), 1, Instant.now().plus(2, ChronoUnit.HOURS));
		jdbc.update("UPDATE company_documents SET ai_attempt_seq = 3 WHERE id = ?", document);
		String refreshJob = "apj-refresh-" + UUID.randomUUID();
		when(parse.submit(any())).thenAnswer(invocation -> accepted(invocation.getArgument(0), refreshJob));

		// 1) 재파싱 접수: 새 serviceJobId, 문서별 번호 4
		step.runOnce();
		ArgumentCaptor<Request> submitted = ArgumentCaptor.forClass(Request.class);
		verify(parse).submit(submitted.capture());
		Request request = submitted.getValue();
		assertThat(request.attemptNo()).isEqualTo(4);
		assertThat(request.documentId()).isEqualTo(document.toString());
		assertThat(request.file().sha256()).isEqualTo(SHA);
		assertThat(request.serviceJobId()).isEqualTo(refresh(document).get("index_refresh_service_job_id").toString());
		assertThat(refresh(document)).containsEntry("index_status", "REFRESHING")
			.containsEntry("index_refresh_ai_job_id", refreshJob);

		// 2) 끝났는지 확인: 결과 본문은 받지 않고 색인 대상을 새 작업으로 바꾼다
		when(parse.status(any(Correlation.class), eq(refreshJob))).thenReturn(status(request, refreshJob, JobStatus.SUCCEEDED));
		due(document);
		step.runOnce();
		assertThat(refresh(document)).containsEntry("index_status", "QUEUED").containsEntry("index_source_ai_job_id", refreshJob)
			.containsEntry("index_source_attempt_no", 4).containsEntry("index_refresh_service_job_id", null);
		verify(parse, never()).resultBytes(anyString());

		// 3) 새 작업으로 다시 등록: 새 만료 시각
		when(client.register(anyString(), any())).thenReturn(new IndexResult("idx-1", FAR));
		step.runOnce();
		ArgumentCaptor<IndexRequest> registered = ArgumentCaptor.forClass(IndexRequest.class);
		verify(client).register(eq(document.toString()), registered.capture());
		assertThat(registered.getValue().aiJobId()).isEqualTo(refreshJob);
		assertThat(index(document)).containsEntry("index_status", "READY").containsEntry("index_expires_at", Timestamp.from(FAR));

		// 077 시도·문서 처리 상태는 그대로
		assertThat(jdbc.queryForObject("SELECT count(*) FROM company_document_extraction_runs WHERE company_document_id = ?",
			Integer.class, document)).isOne();
		assertThat(jdbc.queryForObject("SELECT document_status FROM company_documents WHERE id = ?", String.class, document))
			.isEqualTo("PROCESSING");
	}

	@Test
	void 만료가_먼_색인은_재파싱하지_않는다() {
		UUID document = insertDocument();
		ready(document, "apj-" + UUID.randomUUID(), 1, FAR);

		assertThat(step.runOnce()).isZero();
		verify(parse, never()).submit(any());
	}

	@Test
	void 재파싱하는_사이에_새_파싱_결과가_생기면_재파싱_결과는_버린다() {
		UUID document = insertDocument();
		ready(document, "apj-" + UUID.randomUUID(), 1, Instant.now().plus(1, ChronoUnit.HOURS));
		String refreshJob = "apj-refresh-" + UUID.randomUUID();
		when(parse.submit(any())).thenAnswer(invocation -> accepted(invocation.getArgument(0), refreshJob));
		step.runOnce();
		Request request = submittedRequest();
		// 다시 처리로 더 큰 번호의 파싱 결과가 저장됨
		String reprocessed = "apj-reprocessed-" + UUID.randomUUID();
		runs.queueIndex(document, reprocessed, request.attemptNo() + 1, Instant.now().plus(1, ChronoUnit.HOURS));
		when(parse.status(any(Correlation.class), eq(refreshJob))).thenReturn(status(request, refreshJob, JobStatus.SUCCEEDED));
		jdbc.update("UPDATE company_documents SET index_next_retry_at = now() - interval '1 second' WHERE id = ?", document);

		step.runOnce();

		assertThat(refresh(document)).containsEntry("index_source_ai_job_id", reprocessed)
			.containsEntry("index_refresh_service_job_id", null);
		verify(parse, never()).status(any(Correlation.class), eq(refreshJob));
	}

	@Test
	void 재파싱이_연속_세_번_실패하면_멈추고_새_파싱_결과가_생기면_다시_시작한다() {
		UUID document = insertDocument();
		ready(document, "apj-" + UUID.randomUUID(), 1, Instant.now().plus(1, ChronoUnit.HOURS));
		when(parse.submit(any())).thenThrow(new DocumentParseApiException(422, "UNSUPPORTED_FILE", false, null, "읽을 수 없음"));

		for (int i = 1; i <= 3; i++) {
			due(document);
			step.runOnce();
			assertThat(refresh(document)).containsEntry("index_refresh_failures", i)
				.containsEntry("index_last_error", "UNSUPPORTED_FILE");
		}

		assertThat(refresh(document)).containsEntry("index_status", "FAILED").containsEntry("index_next_retry_at", null);
		assertThat(step.runOnce()).isZero();
		verify(parse, times(3)).submit(any());

		runs.queueIndex(document, "apj-new-" + UUID.randomUUID(), 10, Instant.now());
		assertThat(refresh(document)).containsEntry("index_status", "QUEUED").containsEntry("index_refresh_failures", 0);
	}

	@Test
	void 재파싱_확인_중_연결이_안_되면_실패로_세지_않고_다시_확인한다() {
		UUID document = insertDocument();
		ready(document, "apj-" + UUID.randomUUID(), 1, Instant.now().plus(1, ChronoUnit.HOURS));
		String refreshJob = "apj-refresh-" + UUID.randomUUID();
		when(parse.submit(any())).thenAnswer(invocation -> accepted(invocation.getArgument(0), refreshJob));
		step.runOnce();
		when(parse.status(any(Correlation.class), eq(refreshJob))).thenThrow(new DocumentParseApiException(null,
			DocumentParseApiException.TRANSPORT_ERROR, null, null, "연결 실패"));
		due(document);

		step.runOnce();

		assertThat(refresh(document)).containsEntry("index_status", "REFRESHING").containsEntry("index_refresh_failures", 0)
			.containsEntry("index_refresh_ai_job_id", refreshJob);
	}

	@Test
	void 지운_문서는_등록보다_먼저_색인에서_빼고_AI가_이미_없다고_해도_삭제됨이다() {
		UUID removed = insertDeletePending();
		UUID missing = insertDeletePending();
		UUID registered = insertDocument();
		queue(registered, "apj-" + UUID.randomUUID(), 1);
		when(client.delete(missing.toString())).thenThrow(
			new DocumentIndexApiException(404, "INDEX_NOT_FOUND", "없는 색인"));
		when(client.register(anyString(), any())).thenReturn(new IndexResult("idx-1", FAR));

		assertThat(step.runOnce()).isEqualTo(3);

		verify(client).delete(removed.toString());
		assertThat(index(removed)).containsEntry("index_status", "DELETED").containsEntry("index_next_retry_at", null);
		assertThat(index(missing)).containsEntry("index_status", "DELETED");
		assertThat(index(registered)).containsEntry("index_status", "READY");
	}

	@Test
	void 색인_제거가_실패하면_삭제_대기로_두고_재시도_시각까지_다시_하지_않는다() {
		UUID document = insertDeletePending();
		when(client.delete(document.toString())).thenThrow(
			new DocumentIndexApiException(503, "AI_SERVICE_UNAVAILABLE", "AI 일시 장애"));

		step.runOnce();

		Map<String, Object> index = index(document);
		assertThat(index).containsEntry("index_status", "DELETE_PENDING")
			.containsEntry("index_last_error", "AI_SERVICE_UNAVAILABLE");
		assertThat(((Timestamp) index.get("index_next_retry_at")).toInstant())
			.isCloseTo(Instant.now().plus(defaults.indexRetryBackoff()), within(1, ChronoUnit.MINUTES));
		assertThat(step.runOnce()).isZero();
	}

	private Accepted accepted(Request request, String aiJobId) {
		return new Accepted(request.serviceJobId(), aiJobId, request.attemptNo(), request.documentId(), request.contentVersion(),
			null, request.file().sha256(), JobStatus.QUEUED, RequestDisposition.CREATED, null, "p1");
	}

	private Status status(Request request, String aiJobId, JobStatus jobStatus) {
		boolean done = jobStatus == JobStatus.SUCCEEDED;
		return new Status(request.serviceJobId(), aiJobId, request.attemptNo(), DocumentDomain.COMPANY, request.documentId(),
			request.contentVersion(), null, jobStatus, null, null, done, done ? "prs-" + "0".repeat(32) : null,
			done ? "e".repeat(64) : null, done ? DocumentStatus.PARSED : null, null, false, request.attemptNo(), false, null,
			"p1", null);
	}

	private Request submittedRequest() {
		ArgumentCaptor<Request> submitted = ArgumentCaptor.forClass(Request.class);
		verify(parse).submit(submitted.capture());
		return submitted.getValue();
	}

	private void queue(UUID document, String aiJobId, int aiAttemptNo) {
		runs.queueIndex(document, aiJobId, aiAttemptNo, Instant.now().minusSeconds(1));
	}

	// 등록을 마친 색인(만료 시각 expiresAt)
	private void ready(UUID document, String aiJobId, int aiAttemptNo, Instant expiresAt) {
		jdbc.update("""
			UPDATE company_documents SET index_status = 'READY', index_version = 'idx-0', index_source_ai_job_id = ?,
			    index_source_attempt_no = ?, index_expires_at = ?, ai_attempt_seq = ?
			WHERE id = ?
			""", aiJobId, aiAttemptNo, Timestamp.from(expiresAt), aiAttemptNo, document);
	}

	private void due(UUID document) {
		jdbc.update("""
			UPDATE company_documents SET index_next_retry_at = now() - interval '1 second'
			WHERE id = ? AND index_next_retry_at IS NOT NULL
			""", document);
	}

	// 문서 삭제(6.12B) 뒤 색인 삭제 대기인 문서
	private UUID insertDeletePending() {
		UUID document = insertDocument();
		jdbc.update("""
			UPDATE company_documents
			SET document_status = 'DELETED', deleted_at = now(), deletion_reason = 'USER_DELETED',
			    index_status = 'DELETE_PENDING', index_version = 'idx-0', index_next_retry_at = now() - interval '1 second'
			WHERE id = ?
			""", document);
		return document;
	}

	private Map<String, Object> index(UUID document) {
		return jdbc.queryForMap("""
			SELECT index_status, index_version, index_next_retry_at, index_last_error, index_expires_at
			FROM company_documents WHERE id = ?
			""", document);
	}

	private Map<String, Object> refresh(UUID document) {
		return jdbc.queryForMap("""
			SELECT index_status, ai_attempt_seq, index_source_ai_job_id, index_source_attempt_no, index_refresh_service_job_id,
			       index_refresh_attempt_no, index_refresh_ai_job_id, index_refresh_failures, index_last_error, index_next_retry_at
			FROM company_documents WHERE id = ?
			""", document);
	}

	private void insertRun(UUID document) {
		jdbc.update("""
			INSERT INTO company_document_extraction_runs (id, company_document_id, run_status, ai_job_id, attempt_no,
			    content_version, file_hash, extraction_version, started_at, parse_result_id, parse_result_sha256,
			    parse_document_status, parse_result_json, ai_attempt_no)
			VALUES (?, ?, 'PROCESSING', ?, 1, 1, ?, 1, now(), 'prs-1', ?, 'PARSED', '{}'::jsonb, 1)
			""", IdGenerator.newId(), document, "apj-" + UUID.randomUUID(), SHA, SHA);
	}

	private UUID insertDocument() {
		UUID user = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO users (id, email_normalized, email_domain, display_name, password_hash, service_role,
			                   account_status, email_verified_at)
			VALUES (?, ?, 'sai42.kr', '테스트', '{bcrypt}hash', 'USER', 'ACTIVE', now())
			""", user, "user-" + user + "@sai42.kr");
		UUID file = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_file_objects (id, storage_uri, content_hash, hash_algorithm, byte_size, storage_status,
			                                  retention_policy_version, file_format)
			VALUES (?, 'company-documents/x', ?, 'SHA-256', 10, 'STORED', 'v1', 'PDF')
			""", file, SHA);
		UUID document = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_documents (id, company_id, uploaded_by_user_id, company_file_object_id, document_type,
			                               original_name, uploaded_at, document_status)
			VALUES (?, ?, ?, ?, 'PORTFOLIO', '자료', now(), 'PROCESSING')
			""", document, companyId, user, file);
		return document;
	}

	private UUID insertCompany() {
		UUID id = IdGenerator.newId();
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		jdbc.update("INSERT INTO companies (id, business_registration_no, company_status) VALUES (?, ?, 'ACTIVE')", id,
			brn);
		return id;
	}
}

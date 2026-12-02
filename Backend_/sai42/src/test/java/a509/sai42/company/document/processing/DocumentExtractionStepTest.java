package a509.sai42.company.document.processing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.integration.ai.extraction.CompanyExtractionApiClient;
import a509.sai42.integration.ai.extraction.CompanyExtractionApiClient.Prepared;
import a509.sai42.integration.ai.extraction.CompanyExtractionApiException;
import a509.sai42.integration.ai.gms.GmsResponsesClient;
import a509.sai42.integration.ai.gms.GmsResponsesClient.Failure;
import a509.sai42.integration.ai.gms.GmsResponsesClient.Outcome;
import a509.sai42.integration.ai.parse.DocumentParseApiClient;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 파싱이 끝난 기업 문서의 값 후보 추출 단계. 실제 DB를 쓰고 AI·GMS 클라이언트만 가짜로 둔다.
 */
@IntegrationTest
class DocumentExtractionStepTest {

	private static final String SHA = "b".repeat(64);

	@MockitoBean
	DocumentParseApiClient parseClient;

	@MockitoBean
	CompanyExtractionApiClient extractionClient;

	@MockitoBean
	GmsResponsesClient gms;

	@MockitoSpyBean
	GmsBudget budget;

	@Autowired
	DocumentProcessingWorker worker;

	@Autowired
	DocumentExtractionStep extraction;

	@Autowired
	DocumentProcessingProperties properties;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	JsonMapper jsonMapper;

	private UUID companyId;
	// 문서 → 파일 내용 해시(기본 SHA). 같은 기업의 같은 해시는 GMS 호출 수·비용을 함께 센다
	private final Map<UUID, String> fileHashes = new java.util.HashMap<>();

	@BeforeEach
	void setUp() {
		// 다른 테스트가 남긴 대상은 건드리지 않게 이미 처리된 것으로 둔다
		jdbc.update("UPDATE company_documents SET document_status = 'PROCESSED' WHERE document_status = 'UPLOADED'");
		jdbc.update("""
			UPDATE company_document_extraction_runs SET run_status = 'CANCELLED'
			WHERE run_status IN ('QUEUED', 'PROCESSING')
			""");
		companyId = insertCompany();
	}

	@Test
	void 실적_문서는_GMS_응답을_보관하고_필드마다_후보를_저장한_뒤_처리를_마친다() {
		UUID document = insertDocument("PROJECT_EVIDENCE", "PDF");
		UUID run = insertParsedRun(document, "PARSED");
		when(extractionClient.prepare(any())).thenReturn(prepared());
		when(gms.callProtected(any())).thenReturn(responded());
		when(extractionClient.postprocess(any(), any())).thenReturn(result(1, """
			[{"candidateId":"cand-1","type":"PROJECT","status":"AI_DRAFT","proposalStatus":"PROPOSED",
			  "fields":{
			    "title":{"fieldCandidateId":"cand-1.title","status":"EXTRACTED","value":"스마트시티 구축",
			             "sourceText":"사업명: 스마트시티 구축","evidence":{"spanKey":"b-1","blockId":"b-1"},
			             "reviewReasons":[],"rejectedReason":null},
			    "totalAmount":{"fieldCandidateId":"cand-1.totalAmount","status":"UNRESOLVED","value":null,
			                   "sourceText":null,"evidence":null,"reviewReasons":["AMOUNT_UNIT_SCALE_IN_CONTEXT"],
			                   "rejectedReason":null}}}]
			"""));

		worker.runOnce();

		assertThat(run(run)).containsEntry("run_status", "SUCCEEDED").containsEntry("extraction_status", "COMPLETE")
			.containsEntry("item_count", 1).containsEntry("model_attempt_count", 1)
			.containsEntry("model_version", "gpt-6.1-sol").containsEntry("prompt_version", "company-extract-ko-0.1")
			.containsEntry("has_response", true);
		assertThat(jdbc.queryForList("""
			SELECT field_code || '|' || candidate_id || '|' || item_order || '|' || proposal_status || '|'
			       || COALESCE(raw_text, '-') || '|' || (proposed_value_json->>'fieldStatus') || '|' || location_json::text
			FROM company_document_extracted_values WHERE company_document_extraction_run_id = ? ORDER BY field_code
			""", String.class, run)).containsExactly(
			"PROJECT.title|cand-1.title|0|PROPOSED|사업명: 스마트시티 구축|EXTRACTED|{\"blockId\": \"b-1\", \"spanKey\": \"b-1\"}",
			"PROJECT.totalAmount|cand-1.totalAmount|0|PROPOSED|-|UNRESOLVED|{}");
		assertThat(documentStatus(document)).isEqualTo("PROCESSED");
	}

	@Test
	void 후보가_없어도_정상_완료다() {
		UUID document = insertDocument("CERTIFICATE", "PDF");
		UUID run = insertParsedRun(document, "PARSED");
		when(extractionClient.prepare(any())).thenReturn(prepared());
		when(gms.callProtected(any())).thenReturn(responded());
		when(extractionClient.postprocess(any(), any())).thenReturn(result(0, "[]"));

		worker.runOnce();

		assertThat(run(run)).containsEntry("run_status", "SUCCEEDED").containsEntry("item_count", 0);
		assertThat(documentStatus(document)).isEqualTo("PROCESSED");
	}

	@Test
	void 자동_추출_미지원_종류와_읽을_수_없는_문서는_AI를_부르지_않고_사유를_남긴다() {
		UUID portfolio = insertParsedRun(insertDocument("PORTFOLIO", "PDF"), "PARSED");
		UUID image = insertParsedRun(insertDocument("CERTIFICATE", "PNG"), "UNSUPPORTED_FORMAT");
		UUID scanned = insertParsedRun(insertDocument("PROJECT_EVIDENCE", "PDF"), "NO_TEXT");

		worker.runOnce();

		assertThat(run(portfolio)).containsEntry("run_status", "FAILED")
			.containsEntry("error_code", "DOCUMENT_TYPE_UNSUPPORTED").containsEntry("extraction_status", "NOT_EXECUTED");
		assertThat(run(image)).containsEntry("error_code", "OCR_UNAVAILABLE");
		assertThat(run(scanned)).containsEntry("error_code", "NO_READABLE_TEXT");
		verify(extractionClient, never()).prepare(any());
		verify(gms, never()).callProtected(any());
		assertThat(jdbc.queryForList("""
			SELECT DISTINCT d.document_status FROM company_documents d
			JOIN company_document_extraction_runs r ON r.company_document_id = d.id WHERE r.id IN (?, ?, ?)
			""", String.class, portfolio, image, scanned)).containsExactly("PROCESSED");
	}

	@Test
	void 연결_실패는_세_번까지_다시_부르고_횟수를_다_쓰면_직접_입력_안내로_닫는다() {
		UUID document = insertDocument("PROJECT_EVIDENCE", "PDF");
		UUID run = insertParsedRun(document, "PARSED");
		when(extractionClient.prepare(any())).thenReturn(prepared());
		when(gms.callProtected(any())).thenReturn(new Outcome(null, Failure.CALL_FAILED, null, true, null));

		for (int call = 1; call <= 4; call++) {
			due(run);
			worker.runOnce();
		}

		verify(gms, times(3)).callProtected(any());
		assertThat(run(run)).containsEntry("run_status", "FAILED")
			.containsEntry("error_code", "MODEL_CALL_LIMIT_REACHED").containsEntry("extraction_status", "NOT_EXECUTED")
			.containsEntry("model_attempt_count", 3).containsEntry("has_response", false);
		assertThat(documentStatus(document)).isEqualTo("PROCESSED");
	}

	@Test
	void 읽기_시간_초과는_다시_부르지_않고_처리_실패다() {
		UUID document = insertDocument("PROJECT_EVIDENCE", "PDF");
		UUID run = insertParsedRun(document, "PARSED");
		when(extractionClient.prepare(any())).thenReturn(prepared());
		when(gms.callProtected(any())).thenReturn(new Outcome(null, Failure.TIMEOUT, null, false, null));

		worker.runOnce();
		due(run);
		worker.runOnce();

		verify(gms, times(1)).callProtected(any());
		assertThat(run(run)).containsEntry("run_status", "FAILED").containsEntry("error_code", "EXTRACTION_FAILED")
			.containsEntry("model_attempt_count", 1);
		assertThat(documentStatus(document)).isEqualTo("PROCESSING_FAILED");
	}

	@Test
	void 횟수는_같은_파일의_이전_시도와_합산하고_다른_파일은_따로_센다() {
		UUID used = insertDocument("PROJECT_EVIDENCE", "PDF");
		insertClosedRun(used, 1, 3);
		UUID usedRun = insertParsedRun(used, 2, "PARSED");
		UUID partly = insertDocument("CERTIFICATE", "PDF", "c".repeat(64));
		insertClosedRun(partly, 1, 2);
		UUID partlyRun = insertParsedRun(partly, 2, "PARSED");
		when(extractionClient.prepare(any())).thenReturn(prepared());
		when(gms.callProtected(any())).thenReturn(new Outcome(null, Failure.CALL_FAILED, null, true, null));

		worker.runOnce();

		// 이미 3번 쓴 문서는 AI·GMS를 부르지 않고, 2번 쓴 문서는 1번만 부른다
		verify(extractionClient, times(1)).prepare(any());
		verify(gms, times(1)).callProtected(any());
		assertThat(run(usedRun)).containsEntry("error_code", "MODEL_CALL_LIMIT_REACHED")
			.containsEntry("model_attempt_count", 0);
		assertThat(run(partlyRun)).containsEntry("error_code", "MODEL_CALL_LIMIT_REACHED")
			.containsEntry("model_attempt_count", 1);
		assertThat(documentStatus(used)).isEqualTo("PROCESSED");
	}

	@Test
	void 호출_전에_횟수를_먼저_세서_결과를_모르는_호출도_남는다() {
		UUID document = insertDocument("PROJECT_EVIDENCE", "PDF");
		UUID run = insertParsedRun(document, "PARSED");
		when(extractionClient.prepare(any())).thenReturn(prepared());
		// 호출 중 횟수는 이미 1이고, 응답 기록 전에 점유를 잃으면(기록 실패) 횟수만 남는다
		when(gms.callProtected(any())).thenAnswer(invocation -> {
			assertThat(run(run)).containsEntry("model_attempt_count", 1);
			jdbc.update("""
				UPDATE company_document_extraction_runs SET lease_token = NULL, lease_expires_at = NULL WHERE id = ?
				""", run);
			return responded();
		});

		worker.runOnce();

		assertThat(run(run)).containsEntry("run_status", "PROCESSING").containsEntry("model_attempt_count", 1)
			.containsEntry("has_response", false);
	}

	@Test
	void 다시_부르기까지_대기는_누적_호출_수로_늘린다() {
		UUID document = insertDocument("PROJECT_EVIDENCE", "PDF");
		insertClosedRun(document, 1, 1);
		UUID run = insertParsedRun(document, 2, "PARSED");
		when(extractionClient.prepare(any())).thenReturn(prepared());
		when(gms.callProtected(any())).thenReturn(new Outcome(null, Failure.CALL_FAILED, null, true, null));

		worker.runOnce();

		// 누적 2번째 호출 실패: 30초 × 2
		assertThat(jdbc.queryForObject("""
			SELECT next_poll_at BETWEEN now() + interval '50 seconds' AND now() + interval '70 seconds'
			FROM company_document_extraction_runs WHERE id = ?
			""", Boolean.class, run)).isTrue();
	}

	@Test
	void 요청_제한_429는_Retry_After만큼_기다린다() {
		UUID document = insertDocument("PROJECT_EVIDENCE", "PDF");
		UUID run = insertParsedRun(document, "PARSED");
		when(extractionClient.prepare(any())).thenReturn(prepared());
		when(gms.callProtected(any())).thenReturn(new Outcome(null, Failure.HTTP_ERROR, 429, true, Duration.ofMinutes(10)));

		worker.runOnce();

		assertThat(run(run)).containsEntry("run_status", "PROCESSING").containsEntry("model_attempt_count", 1);
		assertThat(jdbc.queryForObject("""
			SELECT next_poll_at > now() + interval '9 minutes' FROM company_document_extraction_runs WHERE id = ?
			""", Boolean.class, run)).isTrue();
	}

	@Test
	void 추출_스위치가_꺼져_있으면_추출하지_않는다() {
		StaticListableBeanFactory beans = new StaticListableBeanFactory(Map.of("extraction", extractionClient,
			"gms", gms));
		DocumentProcessingProperties off = new DocumentProcessingProperties(properties.pollInterval(),
			properties.signedUrlTtl(), properties.lease(), properties.maxAttempts(), properties.maxModelCalls(),
			properties.retryBackoff(), properties.processingTimeout(), properties.batchSize(), properties.indexEnabled(),
			properties.indexRetryBackoff(), properties.indexRefreshBefore(), false);

		DocumentExtractionStep step = new DocumentExtractionStep(
			beans.getBeanProvider(CompanyExtractionApiClient.class), beans.getBeanProvider(GmsResponsesClient.class),
			null, jsonMapper, null, off, null);

		assertThat(step.available()).isFalse();
		assertThat(extraction.available()).isTrue();
	}

	@Test
	void GMS_응답을_받은_뒤_후처리만_실패하면_GMS를_다시_부르지_않고_후처리만_다시_한다() {
		UUID document = insertDocument("PROJECT_EVIDENCE", "PDF");
		UUID run = insertParsedRun(document, "PARSED");
		when(extractionClient.prepare(any())).thenReturn(prepared());
		when(gms.callProtected(any())).thenReturn(responded());
		when(extractionClient.postprocess(any(), any()))
			.thenThrow(new CompanyExtractionApiException(503, "AI_SERVICE_UNAVAILABLE", true, "일시 장애"))
			.thenReturn(result(0, "[]"));

		worker.runOnce();
		assertThat(run(run)).containsEntry("run_status", "PROCESSING").containsEntry("has_response", true);
		due(run);
		worker.runOnce();

		verify(gms, times(1)).callProtected(any());
		verify(extractionClient, times(1)).prepare(any());
		assertThat(run(run)).containsEntry("run_status", "SUCCEEDED").containsEntry("item_count", 0);
	}

	@Test
	void 응답을_받은_뒤_정산이_실패하면_GMS를_다시_부르지_않고_정산만_이어서_한다() {
		UUID document = insertDocument("PROJECT_EVIDENCE", "PDF");
		UUID run = insertParsedRun(document, "PARSED");
		when(extractionClient.prepare(any())).thenReturn(prepared());
		when(gms.callProtected(any())).thenReturn(responded());
		when(extractionClient.postprocess(any(), any())).thenReturn(result(0, "[]"));
		doThrow(new DataAccessResourceFailureException("정산 중 DB 장애")).doCallRealMethod().when(budget).settle(any(), any());

		assertThatThrownBy(() -> worker.runOnce()).isInstanceOf(DataAccessResourceFailureException.class);
		assertThat(run(run)).containsEntry("run_status", "PROCESSING").containsEntry("has_response", true);
		assertThat(usageEvents(run)).containsExactly("RESERVED");
		// 점유가 끝나 다른 작업이 다시 잡는다
		jdbc.update("""
			UPDATE company_document_extraction_runs SET lease_token = NULL, lease_expires_at = NULL,
			    next_poll_at = now() - interval '1 second' WHERE id = ?
			""", run);
		worker.runOnce();

		verify(gms, times(1)).callProtected(any());
		assertThat(run(run)).containsEntry("run_status", "SUCCEEDED").containsEntry("model_attempt_count", 1);
		assertThat(usageEvents(run)).containsExactly("RESERVED", "SETTLED");
	}

	@Test
	void 단가가_없는_모델이면_GMS를_부르지_않고_대기_사유를_남겨_호출_수를_쓰지_않는다() {
		UUID document = insertDocument("PROJECT_EVIDENCE", "PDF");
		UUID run = insertParsedRun(document, "PARSED");
		when(extractionClient.prepare(any())).thenReturn(new Prepared("READY", null,
			json("{\"model\":\"gpt-unknown\",\"input\":\"문서\",\"max_output_tokens\":4000}"), SHA, null, null,
			"company-structured-ko-1.0", "company-model-request-v1"));

		worker.runOnce();

		verify(gms, never()).callProtected(any());
		assertThat(run(run)).containsEntry("run_status", "PROCESSING").containsEntry("model_attempt_count", 0);
		assertThat(jdbc.queryForMap("""
			SELECT wait_reason, next_poll_at > now() AS later, lease_token IS NULL AS released
			FROM company_document_extraction_runs WHERE id = ?
			""", run)).containsEntry("wait_reason", "GMS_PRICE_NOT_SET").containsEntry("later", true)
			.containsEntry("released", true);
		assertThat(documentStatus(document)).isEqualTo("PROCESSING");

		// 단가가 생겨 다시 처리하면 대기 사유를 지우고 부른다
		when(extractionClient.prepare(any())).thenReturn(prepared());
		when(gms.callProtected(any())).thenReturn(responded());
		when(extractionClient.postprocess(any(), any())).thenReturn(result(0, "[]"));
		due(run);
		worker.runOnce();

		assertThat(run(run)).containsEntry("run_status", "SUCCEEDED").containsEntry("model_attempt_count", 1);
		assertThat(jdbc.queryForObject("SELECT wait_reason FROM company_document_extraction_runs WHERE id = ?",
			String.class, run)).isNull();
	}

	@Test
	void 문서를_지우고_같은_파일을_다시_올려도_호출_수와_비용을_이어서_센다() {
		UUID first = insertDocument("PROJECT_EVIDENCE", "PDF");
		insertClosedRun(first, 1, 3);
		jdbc.update("""
			UPDATE company_documents SET document_status = 'DELETED', deleted_at = now(), deletion_reason = '사용자 삭제'
			WHERE id = ?
			""", first);
		UUID again = insertDocument("PROJECT_EVIDENCE", "PDF");
		UUID run = insertParsedRun(again, "PARSED");
		when(extractionClient.prepare(any())).thenReturn(prepared());

		worker.runOnce();

		verify(gms, never()).callProtected(any());
		assertThat(run(run)).containsEntry("error_code", "MODEL_CALL_LIMIT_REACHED")
			.containsEntry("model_attempt_count", 0);
	}

	private java.util.List<String> usageEvents(UUID run) {
		return jdbc.queryForList("""
			SELECT event_type FROM be1_gms_usage_events WHERE extraction_run_id = ?
			ORDER BY CASE event_type WHEN 'RESERVED' THEN 0 ELSE 1 END
			""", String.class, run);
	}

	private Prepared prepared() {
		return new Prepared("READY", null, json("{\"model\":\"gpt-6.1-sol\",\"input\":\"문서\",\"max_output_tokens\":4000}"), SHA, null, null, "company-structured-ko-1.0", "company-model-request-v1");
	}

	private Outcome responded() {
		return new Outcome(json("{\"id\":\"resp-1\",\"status\":\"completed\",\"usage\":{\"input_tokens\":120,\"output_tokens\":300}}"), null, null, false, null);
	}

	private JsonNode result(int count, String candidates) {
		return json("""
			{"overallStatus":"COMPLETE","resultContentSha256":"%s",
			 "versions":{"model":"gpt-6.1-sol","promptVersion":"company-extract-ko-0.1"},
			 "typeStatuses":{"PROJECT":{"status":"SUCCEEDED","candidateCount":%d}},
			 "candidates":%s}
			""".formatted("c".repeat(64), count, candidates));
	}

	private JsonNode json(String text) {
		return jsonMapper.readTree(text);
	}

	private void due(UUID run) {
		jdbc.update("UPDATE company_document_extraction_runs SET next_poll_at = now() - interval '1 second' WHERE id = ?",
			run);
	}

	private Map<String, Object> run(UUID run) {
		return jdbc.queryForMap("""
			SELECT run_status, error_code, extraction_status, item_count, model_attempt_count, model_version,
			       prompt_version, model_response_json IS NOT NULL AS has_response
			FROM company_document_extraction_runs WHERE id = ?
			""", run);
	}

	private String documentStatus(UUID document) {
		return jdbc.queryForObject("SELECT document_status FROM company_documents WHERE id = ?", String.class, document);
	}

	private UUID insertParsedRun(UUID document, String parseStatus) {
		return insertParsedRun(document, 1, parseStatus);
	}

	private UUID insertParsedRun(UUID document, int attemptNo, String parseStatus) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_document_extraction_runs (id, company_document_id, run_status, ai_job_id, attempt_no,
			    content_version, file_hash, extraction_version, started_at, next_poll_at, parse_result_id,
			    parse_result_sha256, parse_document_status, parse_result_json)
			VALUES (?, ?, 'PROCESSING', ?, ?, 1, ?, ?, now() - interval '1 minute', now() - interval '1 second', 'prs-1', ?, ?,
			        '{"parsedDocument":{"parseResultId":"prs-1","blocks":[]}}'::jsonb)
			""", id, document, "apj-" + UUID.randomUUID(), attemptNo, hash(document), attemptNo, SHA, parseStatus);
		return id;
	}

	// 같은 문서·내용 버전의 이전 시도(GMS를 modelCalls번 부르고 실패로 끝남)
	private void insertClosedRun(UUID document, int attemptNo, int modelCalls) {
		jdbc.update("""
			INSERT INTO company_document_extraction_runs (id, company_document_id, run_status, ai_job_id, attempt_no,
			    content_version, file_hash, extraction_version, started_at, completed_at, error_code, model_attempt_count)
			VALUES (?, ?, 'FAILED', ?, ?, 1, ?, ?, now() - interval '2 minutes', now() - interval '90 seconds',
			        'EXTRACTION_FAILED', ?)
			""", IdGenerator.newId(), document, "apj-" + UUID.randomUUID(), attemptNo, hash(document), attemptNo, modelCalls);
	}

	private String hash(UUID document) {
		return fileHashes.getOrDefault(document, SHA);
	}

	private UUID insertDocument(String documentType, String fileFormat, String fileHash) {
		UUID document = insertDocument(documentType, fileFormat);
		fileHashes.put(document, fileHash);
		return document;
	}

	private UUID insertDocument(String documentType, String fileFormat) {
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
			VALUES (?, 'company-documents/x', ?, 'SHA-256', 10, 'STORED', 'v1', ?)
			""", file, SHA, fileFormat);
		UUID document = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_documents (id, company_id, uploaded_by_user_id, company_file_object_id, document_type,
			                               original_name, uploaded_at, document_status)
			VALUES (?, ?, ?, ?, ?, '자료', now(), 'PROCESSING')
			""", document, companyId, user, file, documentType);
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

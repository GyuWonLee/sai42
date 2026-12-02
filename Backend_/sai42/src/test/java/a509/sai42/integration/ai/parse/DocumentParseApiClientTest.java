package a509.sai42.integration.ai.parse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.springframework.test.web.client.ExpectedCount.times;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import a509.sai42.integration.ai.parse.DocumentProcessContract.Accepted;
import a509.sai42.integration.ai.parse.DocumentProcessContract.DocumentStatus;
import a509.sai42.integration.ai.parse.DocumentProcessContract.FileFormat;
import a509.sai42.integration.ai.parse.DocumentProcessContract.FileRef;
import a509.sai42.integration.ai.parse.DocumentProcessContract.JobStatus;
import a509.sai42.integration.ai.parse.DocumentProcessContract.Request;
import a509.sai42.integration.ai.parse.DocumentProcessContract.Status;
import a509.sai42.integration.ai.parse.DocumentProcessProgress.Action;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.VerifiedResult;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.Violation;
import tools.jackson.databind.json.JsonMapper;

/**
 * AI 문서 파싱 접수·polling·결과·실패·만료·재접수를 Mock HTTP로 검증한다. 고정 자료는 AI 전달 패키지
 * {@code BE2_parse_contract_20261104/examples}(합성 PDF로 만든 연결 예시, 실제 호출 기록 아님)를 바이트 그대로 쓴다.
 * 실제 AI 주소·S3·자동 실행 없음.
 */
class DocumentParseApiClientTest {

	private static final String BASE = "https://ai.example.test";
	private static final String TOKEN = "test-internal-token";

	private final JsonMapper jsonMapper = JsonMapper.builder().build();
	private MockRestServiceServer server;
	private DocumentParseApiClient client;
	private Request request;

	@BeforeEach
	void setUp() throws IOException {
		RestClient.Builder builder = RestClient.builder().baseUrl(BASE);
		server = MockRestServiceServer.bindTo(builder).build();
		client = new DocumentParseApiClient(builder.build(), TOKEN, jsonMapper);
		request = fixtureRequest("https://storage.example.com/example.pdf?signature=EXAMPLE_ONLY");
	}

	@Test
	void 요청_본문은_전달_자료의_요청_예시와_같고_접수_202_CREATED는_새_실행이다() throws IOException {
		assertThat(jsonMapper.readValue(jsonMapper.writeValueAsBytes(request), Map.class))
			.isEqualTo(jsonMapper.readValue(fixture("01-request.json"), Map.class));
		server.expect(requestTo(BASE + "/internal/v1/document-processes")).andExpect(method(HttpMethod.POST))
			.andExpect(header("Authorization", "Bearer " + TOKEN))
			.andExpect(jsonPath("$.serviceJobId").value(request.serviceJobId()))
			.andExpect(jsonPath("$.attemptNo").value(1))
			.andRespond(withStatus(HttpStatus.ACCEPTED).contentType(MediaType.APPLICATION_JSON)
				.body(fixture("02-accepted.json")));

		Accepted accepted = client.submit(request);

		server.verify();
		assertThat(accepted.aiJobId()).isEqualTo("apj-8262594ff6674cdd");
		assertThat(accepted.status()).isEqualTo(JobStatus.QUEUED);
		assertThat(DocumentProcessProgress.isNewExecution(accepted)).isTrue();
	}

	@Test
	void 같은_키에_URL만_바꿔_보내면_EXISTING_JOB이고_새_실행으로_취급하지_않는다() throws IOException {
		Request renewedUrl = fixtureRequest("https://storage.example.com/example.pdf?signature=RENEWED_ONLY");
		Map<String, Object> existing = json("02-accepted.json");
		existing.put("requestDisposition", "EXISTING_JOB");
		existing.put("status", "PROCESSING");
		server.expect(requestTo(BASE + "/internal/v1/document-processes"))
			.andExpect(jsonPath("$.file.downloadUrl").value("https://storage.example.com/example.pdf?signature=RENEWED_ONLY"))
			.andRespond(withStatus(HttpStatus.ACCEPTED).contentType(MediaType.APPLICATION_JSON)
				.body(jsonMapper.writeValueAsBytes(existing)));

		Accepted accepted = client.submit(renewedUrl);

		assertThat(accepted.aiJobId()).isEqualTo("apj-8262594ff6674cdd");
		assertThat(DocumentProcessProgress.isNewExecution(accepted)).isFalse();
	}

	@Test
	void 대기_처리중은_같은_aiJobId로_다시_조회하고_완료되면_결과를_받아_원응답_바이트와_지문을_검증한다() throws IOException {
		String aiJobId = "apj-8262594ff6674cdd";
		expectStatus(aiJobId, inProgress("QUEUED"));
		expectStatus(aiJobId, inProgress("PROCESSING"));
		expectStatus(aiJobId, fixture("03-status.json"));
		server.expect(requestTo(BASE + "/internal/v1/document-processes/" + aiJobId + "/result"))
			.andRespond(withSuccess(fixture("04-result.json"), MediaType.APPLICATION_JSON));

		assertThat(DocumentProcessProgress.decide(client.status(request, aiJobId)).action()).isEqualTo(Action.POLL);
		assertThat(DocumentProcessProgress.decide(client.status(request, aiJobId)).action()).isEqualTo(Action.POLL);
		Status done = client.status(request, aiJobId);
		DocumentProcessProgress.Decision decision = DocumentProcessProgress.decide(done);
		assertThat(decision.action()).isEqualTo(Action.FETCH_RESULT);
		assertThat(decision.terminal()).isEqualTo("SUCCEEDED");
		byte[] raw = client.resultBytes(aiJobId);
		VerifiedResult result = DocumentProcessVerifier.verifyResult(request, done, raw, jsonMapper);

		server.verify();
		assertThat(result.rawBody()).isEqualTo(fixture("04-result.json"));
		assertThat(result.resultContentSha256())
			.isEqualTo("a2e2dc1bb922f9ec9716502834537cff6b597910bd06f8955cbf82c6b2ee7c11");
		assertThat(result.parseResultId()).isEqualTo("prs-d11838d63ecc408184ec2a849044d863");
		assertThat(result.documentStatus()).isEqualTo(DocumentStatus.PARSED);
		assertThat(result.coverageState()).isEqualTo("COMPLETE");
		assertThat(result.pipelineVersion()).isEqualTo("integrated-parse-0.1.0");
	}

	@Test
	void 결과_봉투가_한_글자라도_바뀌거나_다른_작업_결과면_받지_않는다() throws IOException {
		Status done = jsonMapper.readValue(fixture("03-status.json"), Status.class);
		String original = new String(fixture("04-result.json"), StandardCharsets.UTF_8);
		byte[] tampered = original.replace("합성 예시", "합성 예사").getBytes(StandardCharsets.UTF_8);

		assertThatThrownBy(() -> DocumentProcessVerifier.verifyResult(request, done, tampered, jsonMapper))
			.isInstanceOf(Violation.class).hasMessageContaining("resultContentSha256");
		Request otherAttempt = new Request(request.serviceJobId(), 2, request.documentDomain(), request.documentId(),
			request.contentVersion(), request.noticeVersionId(), request.accessScope(), request.file(),
			request.requestedOutputs(), 0, "POLLING");
		assertThatThrownBy(() -> DocumentProcessVerifier.verifyResult(otherAttempt, done, fixture("04-result.json"),
			jsonMapper)).isInstanceOf(Violation.class).hasMessageContaining("attemptNo");
	}

	@Test
	void 작업_SUCCEEDED와_문서_PARTIAL은_따로_남긴다() throws IOException {
		Map<String, Object> status = json("03-status.json");
		status.put("documentStatus", "PARTIAL");

		Status partial = client(status);
		DocumentProcessProgress.Decision decision = DocumentProcessProgress.decide(partial);

		assertThat(decision.terminal()).isEqualTo("SUCCEEDED");
		assertThat(decision.action()).isEqualTo(Action.FETCH_RESULT);
		assertThat(partial.documentStatus()).isEqualTo(DocumentStatus.PARTIAL);
	}

	@Test
	void 실패는_015_FAILED로_끝내고_retryable은_힌트로만_남긴다() throws IOException {
		Map<String, Object> failed = json("03-status.json");
		failed.putAll(nullResult());
		failed.put("status", "FAILED");
		failed.put("stage", "DOWNLOADING");
		failed.put("error", Map.of("code", "SIGNED_URL_EXPIRED", "message", "expired", "stage", "DOWNLOADING",
			"retryable", true, "details", Map.of()));

		DocumentProcessProgress.Decision decision = DocumentProcessProgress.decide(client(failed));

		assertThat(decision.action()).isEqualTo(Action.FINISH_FAILED);
		assertThat(decision.terminal()).isEqualTo("FAILED");
		assertThat(decision.errorCode()).isEqualTo("SIGNED_URL_EXPIRED");
		assertThat(decision.retryableHint()).isTrue();
	}

	@Test
	void 결과_보관_만료와_미완료_결과_조회는_오류_코드로_구분한다() throws IOException {
		String aiJobId = "apj-8262594ff6674cdd";
		server.expect(requestTo(BASE + "/internal/v1/document-processes/" + aiJobId + "/result"))
			.andRespond(withStatus(HttpStatus.CONFLICT).contentType(MediaType.APPLICATION_JSON)
				.body(error("AI_JOB_NOT_COMPLETED", false)));
		server.expect(requestTo(BASE + "/internal/v1/document-processes/" + aiJobId + "/result"))
			.andRespond(withStatus(HttpStatus.GONE).contentType(MediaType.APPLICATION_JSON)
				.body(error("RESULT_EXPIRED", false)));

		DocumentParseApiException notCompleted = catchThrowableOfType(DocumentParseApiException.class,
			() -> client.resultBytes(aiJobId));
		DocumentParseApiException expired = catchThrowableOfType(DocumentParseApiException.class,
			() -> client.resultBytes(aiJobId));

		assertThat(notCompleted.httpStatus()).isEqualTo(409);
		assertThat(notCompleted.code()).isEqualTo("AI_JOB_NOT_COMPLETED");
		assertThat(expired.httpStatus()).isEqualTo(410);
		assertThat(expired.code()).isEqualTo("RESULT_EXPIRED");
		Map<String, Object> status = json("03-status.json");
		status.put("resultAvailable", false);
		status.put("resultExpired", true);
		assertThat(DocumentProcessProgress.decide(client(status)).action()).isEqualTo(Action.RESULT_EXPIRED);
	}

	@Test
	void 재접수는_새_serviceJobId와_더_큰_attemptNo로만_새_작업이_되고_같은_키_다른_시도는_거절된다() throws IOException {
		Request sameKeyNextAttempt = new Request(request.serviceJobId(), 2, request.documentDomain(),
			request.documentId(), request.contentVersion(), request.noticeVersionId(), request.accessScope(),
			renewedFile(), request.requestedOutputs(), 0, "POLLING");
		String newServiceJobId = UUID.randomUUID().toString();
		Request newAttempt = new Request(newServiceJobId, 2, request.documentDomain(), request.documentId(),
			request.contentVersion(), request.noticeVersionId(), request.accessScope(), renewedFile(),
			request.requestedOutputs(), 0, "POLLING");
		server.expect(requestTo(BASE + "/internal/v1/document-processes"))
			.andExpect(jsonPath("$.serviceJobId").value(request.serviceJobId()))
			.andRespond(withStatus(HttpStatus.CONFLICT).contentType(MediaType.APPLICATION_JSON)
				.body(error("IDEMPOTENCY_KEY_REUSED", false)));
		Map<String, Object> created = json("02-accepted.json");
		created.put("serviceJobId", newServiceJobId);
		created.put("attemptNo", 2);
		created.put("aiJobId", "apj-0000000000000002");
		server.expect(requestTo(BASE + "/internal/v1/document-processes"))
			.andExpect(jsonPath("$.serviceJobId").value(newServiceJobId)).andExpect(jsonPath("$.attemptNo").value(2))
			.andRespond(withStatus(HttpStatus.ACCEPTED).contentType(MediaType.APPLICATION_JSON)
				.body(jsonMapper.writeValueAsBytes(created)));

		DocumentParseApiException reused = catchThrowableOfType(DocumentParseApiException.class,
			() -> client.submit(sameKeyNextAttempt));
		Accepted accepted = client.submit(newAttempt);

		server.verify();
		assertThat(reused.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
		assertThat(accepted.aiJobId()).isEqualTo("apj-0000000000000002");
		assertThat(DocumentProcessProgress.isNewExecution(accepted)).isTrue();
	}

	@Test
	void 접수_응답의_상관_필드가_요청과_다르면_받지_않는다() throws IOException {
		Map<String, Object> wrong = json("02-accepted.json");
		wrong.put("fileHash", "0".repeat(64));
		server.expect(requestTo(BASE + "/internal/v1/document-processes"))
			.andRespond(withStatus(HttpStatus.ACCEPTED).contentType(MediaType.APPLICATION_JSON)
				.body(jsonMapper.writeValueAsBytes(wrong)));

		assertThatThrownBy(() -> client.submit(request)).isInstanceOf(Violation.class).hasMessageContaining("fileHash");
	}

	@Test
	void 변환된_HWPX는_원문_SHA_ZIP_머리_HWPX_SHA가_모두_맞을_때만_받는다() {
		String source = "a".repeat(64);
		byte[] hwpx = {0x50, 0x4B, 0x03, 0x04, 1, 2, 3};
		String derived = a509.sai42.common.idempotency.RequestHasher.sha256(hwpx);
		server.expect(requestTo(BASE + "/internal/v1/document-processes/apj-1/derived-hwpx")).andExpect(method(HttpMethod.GET))
			.andExpect(header("Authorization", "Bearer " + TOKEN))
			.andRespond(withStatus(HttpStatus.OK).contentType(MediaType.parseMediaType("application/hwp+zip"))
				.header("X-Source-Sha256", source).header("X-Derived-Sha256", derived).body(hwpx));
		assertThat(client.derivedHwpxBytes("apj-1", source)).isEqualTo(hwpx);
		server.verify();
		server.reset();

		// 원문 SHA가 다르면 받지 않는다
		server.expect(requestTo(BASE + "/internal/v1/document-processes/apj-1/derived-hwpx"))
			.andRespond(withStatus(HttpStatus.OK).header("X-Source-Sha256", "b".repeat(64))
				.header("X-Derived-Sha256", derived).body(hwpx));
		assertThat(catchThrowableOfType(DocumentParseApiException.class, () -> client.derivedHwpxBytes("apj-1", source)).code())
			.isEqualTo("HWPX_SOURCE_MISMATCH");
		server.verify();
		server.reset();

		// HWPX SHA가 다르거나 ZIP이 아니면 받은 응답 오류(AI의 보관 파일 무결성 오류 HWPX_INTEGRITY_FAILED와 구분)
		byte[] notZip = "%PDF-1.4".getBytes(StandardCharsets.US_ASCII);
		server.expect(requestTo(BASE + "/internal/v1/document-processes/apj-1/derived-hwpx"))
			.andRespond(withStatus(HttpStatus.OK).header("X-Source-Sha256", source).header("X-Derived-Sha256", "c".repeat(64))
				.body(hwpx));
		server.expect(requestTo(BASE + "/internal/v1/document-processes/apj-1/derived-hwpx"))
			.andRespond(withStatus(HttpStatus.OK).header("X-Source-Sha256", source)
				.header("X-Derived-Sha256", a509.sai42.common.idempotency.RequestHasher.sha256(notZip)).body(notZip));
		for (int i = 0; i < 2; i++) {
			assertThat(catchThrowableOfType(DocumentParseApiException.class, () -> client.derivedHwpxBytes("apj-1", source)).code())
				.isEqualTo("HWPX_RESPONSE_INVALID");
		}
		server.verify();
	}

	@Test
	void 변환된_HWPX_AI_오류는_코드_그대로_올린다() {
		for (String code : List.of("AI_JOB_NOT_COMPLETED", "HWPX_NOT_AVAILABLE", "HWP_OSS_CONVERT_FAILED",
			"HWPX_INTEGRITY_FAILED")) {
			server.expect(requestTo(BASE + "/internal/v1/document-processes/apj-2/derived-hwpx"))
				.andRespond(withStatus(HttpStatus.CONFLICT).contentType(MediaType.APPLICATION_JSON).body(error(code, false)));
			DocumentParseApiException e = catchThrowableOfType(DocumentParseApiException.class,
				() -> client.derivedHwpxBytes("apj-2", "a".repeat(64)));
			assertThat(e.httpStatus()).isEqualTo(409);
			assertThat(e.code()).isEqualTo(code);
			server.verify();
			server.reset();
		}
		server.expect(requestTo(BASE + "/internal/v1/document-processes/apj-2/derived-hwpx"))
			.andRespond(withStatus(HttpStatus.GONE).contentType(MediaType.APPLICATION_JSON).body(error("RESULT_EXPIRED", false)));
		assertThat(catchThrowableOfType(DocumentParseApiException.class, () -> client.derivedHwpxBytes("apj-2", "a".repeat(64)))
			.httpStatus()).isEqualTo(410);
		server.verify();
	}

	@Test
	void HWPX_준비_상태는_derivedHwpx를_보고_SDK_준비와_따로_판단하며_기능이_없으면_false다() {
		String capability = BASE + "/internal/v1/document-processes/preview-capability";
		server.expect(requestTo(capability)).andRespond(withSuccess(
			"{\"nativePreview\":true,\"workerReady\":false,\"derivedHwpx\":true,\"derivedHwpxReason\":null}",
			MediaType.APPLICATION_JSON));
		assertThat(client.hwpxPreviewReady()).isTrue();
		server.verify();
		server.reset();
		server.expect(requestTo(capability)).andRespond(withSuccess(
			"{\"nativePreview\":true,\"workerReady\":true,\"derivedHwpx\":false,\"derivedHwpxReason\":\"HWP_OSS_NOT_INSTALLED\"}",
			MediaType.APPLICATION_JSON));
		assertThat(client.hwpxPreviewReady()).isFalse();
		server.verify();
		server.reset();
		server.expect(requestTo(capability)).andRespond(withStatus(HttpStatus.NOT_FOUND).contentType(MediaType.APPLICATION_JSON)
			.body(error("NOT_FOUND", false)));
		assertThat(client.hwpxPreviewReady()).isFalse();
		server.verify();
	}

	@Test
	void 미리보기_준비_상태를_한_번_읽어_SDK와_HWPX를_함께_알려_주고_기능이_없으면_둘_다_false다() {
		String capability = BASE + "/internal/v1/document-processes/preview-capability";
		server.expect(times(1), requestTo(capability)).andRespond(withSuccess(
			"{\"nativePreview\":true,\"workerReady\":false,\"derivedHwpx\":true,\"derivedHwpxReason\":null}",
			MediaType.APPLICATION_JSON));
		assertThat(client.previewCapability()).isEqualTo(new DocumentParseApiClient.PreviewCapability(false, true));
		server.verify();
		server.reset();
		server.expect(requestTo(capability)).andRespond(withSuccess(
			"{\"nativePreview\":true,\"workerReady\":true,\"derivedHwpx\":false}", MediaType.APPLICATION_JSON));
		assertThat(client.previewCapability()).isEqualTo(new DocumentParseApiClient.PreviewCapability(true, false));
		server.verify();
		server.reset();
		server.expect(requestTo(capability)).andRespond(withStatus(HttpStatus.NOT_FOUND).contentType(MediaType.APPLICATION_JSON)
			.body(error("NOT_FOUND", false)));
		assertThat(client.previewCapability()).isEqualTo(new DocumentParseApiClient.PreviewCapability(false, false));
		server.verify();
	}

	@Test
	void 오류_응답에_downloadUrl을_남기지_않는다() {
		server.expect(requestTo(BASE + "/internal/v1/document-processes"))
			.andRespond(withStatus(HttpStatus.UNPROCESSABLE_ENTITY).contentType(MediaType.APPLICATION_JSON)
				.body(error("PARSE_SCHEMA_UNSUPPORTED", false)));

		DocumentParseApiException e = catchThrowableOfType(DocumentParseApiException.class, () -> client.submit(request));

		assertThat(e.code()).isEqualTo("PARSE_SCHEMA_UNSUPPORTED");
		assertThat(e.getMessage()).doesNotContain("signature").doesNotContain("storage.example.com");
		assertThat(request.file().toString()).doesNotContain("signature");
	}

	@Test
	void 공고_요청은_noticeVersionId와_접근_범위가_같아야_하고_BLOCKS가_필요하다() {
		String id = UUID.randomUUID().toString();
		assertThatThrownBy(() -> new Request(id, 1, DocumentProcessContract.DocumentDomain.NOTICE, id, 1, id,
			new DocumentProcessContract.AccessScope(null, UUID.randomUUID().toString()), request.file(),
			List.of("BLOCKS"), 0, "POLLING")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new Request(id, 1, DocumentProcessContract.DocumentDomain.NOTICE, id, 1, id,
			new DocumentProcessContract.AccessScope(null, id), request.file(), List.of("UNITS"), 0, "POLLING"))
			.isInstanceOf(IllegalArgumentException.class);
	}

	// --- 도우미 ---

	private Request fixtureRequest(String url) throws IOException {
		Map<String, Object> source = json("01-request.json");
		@SuppressWarnings("unchecked")
		Map<String, Object> file = (Map<String, Object>) source.get("file");
		return Request.notice((String) source.get("serviceJobId"), 1, (String) source.get("documentId"), 1,
			(String) source.get("noticeVersionId"), new FileRef(url, Instant.parse((String) file.get("expiresAt")),
				FileFormat.valueOf((String) file.get("fileFormat")), (String) file.get("fileName"),
				((Number) file.get("sizeBytes")).longValue(), (String) file.get("sha256")));
	}

	private FileRef renewedFile() {
		FileRef file = request.file();
		return new FileRef("https://storage.example.com/example.pdf?signature=RENEWED_ONLY", file.expiresAt(),
			file.fileFormat(), file.fileName(), file.sizeBytes(), file.sha256());
	}

	private void expectStatus(String aiJobId, byte[] body) {
		server.expect(requestTo(BASE + "/internal/v1/document-processes/" + aiJobId)).andExpect(method(HttpMethod.GET))
			.andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
	}

	private byte[] inProgress(String status) throws IOException {
		Map<String, Object> body = json("03-status.json");
		body.putAll(nullResult());
		body.put("status", status);
		body.put("stage", "PROCESSING".equals(status) ? "PARSING" : null);
		return jsonMapper.writeValueAsBytes(body);
	}

	private static Map<String, Object> nullResult() {
		Map<String, Object> values = new LinkedHashMap<>();
		values.put("resultAvailable", false);
		values.put("parseResultId", null);
		values.put("resultContentSha256", null);
		values.put("documentStatus", null);
		values.put("resultExpiresAt", null);
		return values;
	}

	private Status client(Map<String, Object> status) {
		return DocumentProcessVerifier.verifyStatus(request, (String) status.get("aiJobId"),
			jsonMapper.readValue(jsonMapper.writeValueAsBytes(status), Status.class));
	}

	private byte[] error(String code, boolean retryable) {
		return jsonMapper.writeValueAsBytes(Map.of("success", false, "error", Map.of("code", code, "message", code,
			"stage", "VALIDATING", "retryable", retryable, "details", Map.of()), "meta", Map.of()));
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> json(String name) throws IOException {
		return new LinkedHashMap<>(jsonMapper.readValue(fixture(name), Map.class));
	}

	private static byte[] fixture(String name) throws IOException {
		try (InputStream in = DocumentParseApiClientTest.class.getResourceAsStream("/ai/parse/" + name)) {
			return in.readAllBytes();
		}
	}
}

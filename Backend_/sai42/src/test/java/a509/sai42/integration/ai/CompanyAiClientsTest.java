package a509.sai42.integration.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.io.IOException;
import java.net.ConnectException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import a509.sai42.integration.ai.extraction.CompanyExtractionApiClient;
import a509.sai42.integration.ai.extraction.CompanyExtractionApiClient.ExtractionRequest;
import a509.sai42.integration.ai.extraction.CompanyExtractionApiClient.Options;
import a509.sai42.integration.ai.extraction.CompanyExtractionApiClient.Prepared;
import a509.sai42.integration.ai.extraction.CompanyExtractionApiClient.Stage;
import a509.sai42.integration.ai.extraction.CompanyExtractionApiClient.Target;
import a509.sai42.integration.ai.extraction.CompanyExtractionApiException;
import a509.sai42.integration.ai.gms.GmsResponsesClient;
import a509.sai42.integration.ai.gms.GmsResponsesClient.Failure;
import a509.sai42.integration.ai.gms.GmsResponsesClient.Outcome;
import a509.sai42.integration.ai.index.DocumentIndexApiClient;
import a509.sai42.integration.ai.index.DocumentIndexApiClient.IndexRequest;
import a509.sai42.integration.ai.index.DocumentIndexApiException;
import a509.sai42.integration.ai.parse.DocumentProcessContract.DocumentDomain;
import a509.sai42.integration.ai.parse.DocumentProcessContract.FileFormat;
import a509.sai42.integration.ai.parse.DocumentProcessContract.FileRef;
import a509.sai42.integration.ai.parse.DocumentProcessContract.Request;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
	* 기업 문서용 AI 요청(파싱 접수·값 후보 추출·검색 색인)과 GMS 호출기를 Mock HTTP로 확인한다. 실제 AI·GMS 주소 없음.
	*/
class CompanyAiClientsTest {

	private static final String AI = "https://ai.example.test";
	private static final String GMS = "https://gms.example.test/v1";
	private static final String SHA = "a".repeat(64);

	private final JsonMapper jsonMapper = JsonMapper.builder().build();

	@Test
	void 기업_문서_파싱_요청은_공고_버전_없이_기업_ID를_접근_범위로_보낸다() {
		String companyId = UUID.randomUUID().toString();
		Request request = Request.company(UUID.randomUUID().toString(), 1, UUID.randomUUID().toString(), 1, companyId,
			new FileRef("https://storage.example.test/doc?sig=x", Instant.now(), FileFormat.PDF, "실적.pdf", 10, SHA));

		JsonNode json = jsonMapper.valueToTree(request);
		assertThat(request.documentDomain()).isEqualTo(DocumentDomain.COMPANY);
		assertThat(json.path("noticeVersionId").isNull()).isTrue();
		assertThat(json.path("accessScope").path("companyId").asString()).isEqualTo(companyId);
		assertThat(json.path("accessScope").has("noticeVersionId")).isFalse();
		assertThat(json.path("requestedOutputs").toString()).isEqualTo("[\"BLOCKS\",\"UNITS\"]");
		assertThatThrownBy(() -> Request.company(UUID.randomUUID().toString(), 1, UUID.randomUUID().toString(), 1,
			null, request.file())).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 추출_prepare는_고정_버전과_토큰으로_보내고_GMS_요청_본문을_꺼낸다() {
		RestClient.Builder builder = RestClient.builder().baseUrl(AI);
		MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
		CompanyExtractionApiClient client = new CompanyExtractionApiClient(builder.build(), "token", jsonMapper);
		server.expect(requestTo(AI + "/internal/v1/company-extractions/prepare"))
			.andExpect(method(HttpMethod.POST))
			.andExpect(header("Authorization", "Bearer token"))
			.andExpect(jsonPath("$.extractionSchemaMajor").value(1))
			.andExpect(jsonPath("$.versions.fieldSetVersion").value("company-fields-local-0.1"))
			.andExpect(jsonPath("$.versions.promptVersion").value("company-extract-ko-0.3-secure-structured1"))
			.andExpect(jsonPath("$.versions.profileFieldsVersion").value("2026-11-05.v6"))
			.andExpect(jsonPath("$.target.documentType").value("PROJECT_EVIDENCE"))
			.andExpect(jsonPath("$.requestedCandidateTypes[0]").value("PROJECT"))
			.andExpect(jsonPath("$.parsedDocument.parseResultId").value("prs-1"))
			.andExpect(jsonPath("$.options.onOverflow").value("TRUNCATE_AT_BLOCK"))
			.andExpect(jsonPath("$.options.maxInputChars").doesNotExist())
			.andExpect(jsonPath("$.stage").doesNotExist())
			.andRespond(withSuccess(securePrepared(), MediaType.APPLICATION_JSON));

		Prepared prepared = client.prepare(request());

		server.verify();
		assertThat(prepared.ready()).isTrue();
		assertThat(prepared.modelRequest().path("model").asString()).isEqualTo("gpt-6.1-sol");
		assertThat(prepared.requestSha256()).hasSize(64);
	}

	@Test
	void 추출_postprocess는_같은_입력에_GMS_결과를_stage로_더하고_AI_오류는_코드로_옮긴다() {
		RestClient.Builder builder = RestClient.builder().baseUrl(AI);
		MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
		CompanyExtractionApiClient client = new CompanyExtractionApiClient(builder.build(), null, jsonMapper);
		JsonNode response = jsonMapper.readTree("{\"id\":\"resp-1\",\"output\":[]}");
		server.expect(requestTo(AI + "/internal/v1/company-extractions/postprocess"))
			.andExpect(headerDoesNotExist("Authorization"))
			.andExpect(jsonPath("$.target.parseResultId").value("prs-1"))
			.andExpect(jsonPath("$.stage.status").value("RESPONDED"))
			.andExpect(jsonPath("$.stage.requestSha256").value(SHA))
			.andExpect(jsonPath("$.stage.response.id").value("resp-1"))
			.andExpect(jsonPath("$.stage.reason").doesNotExist())
			.andRespond(withSuccess("{\"extractionSchemaVersion\":\"company-extraction/v1\",\"versions\":{\"transmissionPolicyVersion\":\"company-structured-ko-1.0\",\"modelContractVersion\":\"company-model-request-v1\"},\"overallStatus\":\"COMPLETE\",\"candidates\":[]}", MediaType.APPLICATION_JSON));
		server.expect(requestTo(AI + "/internal/v1/company-extractions/prepare"))
			.andRespond(withStatus(HttpStatus.UNPROCESSABLE_CONTENT).contentType(MediaType.APPLICATION_JSON)
				.body("{\"success\":false,\"error\":{\"code\":\"DOCUMENT_TYPE_UNSUPPORTED\",\"retryable\":false}}"));

		JsonNode result = client.postprocess(request(), new Stage("RESPONDED", null, SHA, response));
		assertThat(result.path("overallStatus").asString()).isEqualTo("COMPLETE");
		assertThatThrownBy(() -> client.prepare(request()))
			.isInstanceOfSatisfying(CompanyExtractionApiException.class, e -> {
				assertThat(e.httpStatus()).isEqualTo(422);
				assertThat(e.code()).isEqualTo("DOCUMENT_TYPE_UNSUPPORTED");
				assertThat(e.retryable()).isFalse();
			});
		server.verify();
	}

	@Test
	void GMS는_요청_본문을_그대로_보내고_원응답을_돌려주며_실패는_다시_보낼지_구분한다() {
		RestClient.Builder builder = RestClient.builder().baseUrl(GMS);
		MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
		GmsResponsesClient client = new GmsResponsesClient(builder.build(), "gms-key", jsonMapper);
		JsonNode request = jsonMapper.readTree("{\"model\":\"gpt-6.1-sol\",\"input\":\"문서\",\"store\":false}");
		server.expect(requestTo(GMS + "/responses"))
			.andExpect(header("Authorization", "Bearer gms-key"))
			.andExpect(content().json("{\"model\":\"gpt-6.1-sol\",\"input\":\"문서\",\"store\":false}", true))
			.andRespond(withSuccess("{\"id\":\"resp-1\",\"status\":\"completed\"}", MediaType.APPLICATION_JSON));
		server.expect(requestTo(GMS + "/responses"))
			.andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).header("Retry-After", "7"));
		server.expect(requestTo(GMS + "/responses")).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
		server.expect(requestTo(GMS + "/responses")).andRespond(withStatus(HttpStatus.BAD_GATEWAY));
		server.expect(requestTo(GMS + "/responses")).andRespond(withStatus(HttpStatus.BAD_REQUEST));

		Outcome ok = client.call(request);
		assertThat(ok.responded()).isTrue();
		assertThat(ok.response().path("id").asString()).isEqualTo("resp-1");
		assertThat(client.call(request)).extracting(Outcome::failure, Outcome::httpStatus, Outcome::retryable,
			Outcome::retryAfter).containsExactly(Failure.HTTP_ERROR, 429, true, Duration.ofSeconds(7));
		assertThat(client.call(request)).extracting(Outcome::retryable, Outcome::retryAfter).containsExactly(true, null);
		// 5xx는 GMS가 처리했을 수 있어 다시 보내지 않는다
		assertThat(client.call(request)).extracting(Outcome::failure, Outcome::httpStatus, Outcome::retryable)
			.containsExactly(Failure.HTTP_ERROR, 502, false);
		assertThat(client.call(request)).extracting(Outcome::failure, Outcome::retryable)
			.containsExactly(Failure.HTTP_ERROR, false);
		server.verify();
	}

	@Test
	void GMS_연결_실패는_다시_보내고_읽기_시간_초과는_다시_보내지_않는다() {
		RestClient.Builder builder = RestClient.builder().baseUrl(GMS);
		MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
		GmsResponsesClient client = new GmsResponsesClient(builder.build(), "gms-key", jsonMapper);
		JsonNode request = jsonMapper.readTree("{\"model\":\"gpt-6.1-sol\",\"input\":\"문서\"}");
		server.expect(requestTo(GMS + "/responses")).andRespond(withException(new ConnectException("refused")));
		server.expect(requestTo(GMS + "/responses"))
			.andRespond(withException(new HttpConnectTimeoutException("connect timed out")));
		server.expect(requestTo(GMS + "/responses"))
			.andRespond(withException(new HttpTimeoutException("request timed out")));
		server.expect(requestTo(GMS + "/responses")).andRespond(withException(new IOException("reset")));

		assertThat(client.call(request)).extracting(Outcome::failure, Outcome::retryable)
			.containsExactly(Failure.CALL_FAILED, true);
		assertThat(client.call(request)).extracting(Outcome::failure, Outcome::retryable)
			.containsExactly(Failure.CALL_FAILED, true);
		assertThat(client.call(request)).extracting(Outcome::failure, Outcome::retryable)
			.containsExactly(Failure.TIMEOUT, false);
		// 보냈는지 알 수 없는 끊김도 다시 보내지 않는다
		assertThat(client.call(request)).extracting(Outcome::failure, Outcome::retryable)
			.containsExactly(Failure.CALL_FAILED, false);
		server.verify();
	}

	@Test
	void 색인_등록은_PUT으로_AI_작업과_기업_범위를_보내고_제거는_DELETE로_한다() {
		RestClient.Builder builder = RestClient.builder().baseUrl(AI);
		MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
		DocumentIndexApiClient client = new DocumentIndexApiClient(builder.build(), "token", jsonMapper);
		String documentId = UUID.randomUUID().toString();
		String companyId = UUID.randomUUID().toString();
		server.expect(requestTo(AI + "/internal/v1/index/documents/" + documentId))
			.andExpect(method(HttpMethod.PUT))
			.andExpect(header("Authorization", "Bearer token"))
			.andExpect(content().json("""
				{"aiJobId":"apj-1","documentDomain":"COMPANY","contentVersion":2,"accessScope":{"companyId":"%s"}}
				""".formatted(companyId), true))
			.andRespond(withSuccess("{\"indexVersion\":\"idx-1\",\"indexedAt\":\"2026-11-05T01:00:00Z\",\"expiresAt\":\"2026-11-12T01:00:00Z\"}",
				MediaType.APPLICATION_JSON));
		server.expect(requestTo(AI + "/internal/v1/index/documents/" + documentId))
			.andExpect(method(HttpMethod.DELETE))
			.andRespond(withSuccess("{\"indexVersion\":\"idx-1\",\"deletedAt\":\"2026-11-05T02:00:00Z\"}",
				MediaType.APPLICATION_JSON));
		server.expect(requestTo(AI + "/internal/v1/index/documents/" + documentId))
			.andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE).contentType(MediaType.APPLICATION_JSON)
				.body("{\"success\":false,\"error\":{\"code\":\"AI_SERVICE_UNAVAILABLE\",\"retryable\":true}}"));
		// 형식이 다른 오류 본문도 HTTP 상태는 넘긴다(색인 제거는 404를 이미 없음으로 본다)
		server.expect(requestTo(AI + "/internal/v1/index/documents/" + documentId))
			.andExpect(method(HttpMethod.DELETE))
			.andRespond(withStatus(HttpStatus.NOT_FOUND));

		IndexRequest request = IndexRequest.company("apj-1", 2, companyId);
		assertThat(client.register(documentId, request)).isEqualTo(new DocumentIndexApiClient.IndexResult("idx-1",
			java.time.Instant.parse("2026-11-12T01:00:00Z")));
		assertThat(client.delete(documentId)).isEqualTo("idx-1");
		assertThatThrownBy(() -> client.register(documentId, request))
			.isInstanceOfSatisfying(DocumentIndexApiException.class, e -> {
				assertThat(e.code()).isEqualTo("AI_SERVICE_UNAVAILABLE");
				assertThat(e.httpStatus()).isEqualTo(503);
			});
		assertThatThrownBy(() -> client.delete(documentId))
			.isInstanceOfSatisfying(DocumentIndexApiException.class, e -> assertThat(e.httpStatus()).isEqualTo(404));
		server.verify();
	}

	@Test
	void 색인_등록_응답에_만료_시각이_없으면_갱신을_예약할_수_없어_오류다() {
		RestClient.Builder builder = RestClient.builder().baseUrl(AI);
		MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
		DocumentIndexApiClient client = new DocumentIndexApiClient(builder.build(), "token", jsonMapper);
		String documentId = UUID.randomUUID().toString();
		server.expect(requestTo(AI + "/internal/v1/index/documents/" + documentId))
			.andRespond(withSuccess("{\"indexVersion\":\"idx-1\"}", MediaType.APPLICATION_JSON));

		assertThatThrownBy(() -> client.register(documentId, IndexRequest.company("apj-1", 1, UUID.randomUUID().toString())))
			.isInstanceOfSatisfying(DocumentIndexApiException.class,
				e -> assertThat(e.code()).isEqualTo(DocumentIndexApiException.UNRECOGNIZED_ERROR));
	}

	private String securePrepared() {
		try (var in = getClass().getResourceAsStream("/ai/company-security/prepare.json")) {
			return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
		} catch (IOException e) { throw new IllegalStateException(e); }
	}

	private ExtractionRequest request() {
		return ExtractionRequest.of(UUID.randomUUID().toString(),
			new Target(UUID.randomUUID().toString(), UUID.randomUUID().toString(), 1, "prs-1", SHA, "PROJECT_EVIDENCE"),
			List.of("PROJECT"), jsonMapper.readTree("{\"parseResultId\":\"prs-1\",\"blocks\":[]}"),
			new Options(null, "TRUNCATE_AT_BLOCK"));
	}
}

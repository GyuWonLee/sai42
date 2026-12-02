package a509.sai42.integration.ai.extraction;

import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import com.fasterxml.jackson.annotation.JsonInclude;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
	* AI 기업 문서 값 후보 추출 내부 API(docs/ai/company-extraction.md). GMS는 BE가 부른다: prepare로 요청 본문을 받고 →
	* BE가 GMS 호출 → 원응답을 postprocess에 넣어 AI_DRAFT 후보를 받는다. 한 번의 HTTP 호출만 하고 재시도·저장은 하지 않는다.
	* 문서 본문(parsedDocument)과 GMS 응답은 로그·예외 메시지에 남기지 않는다.
	*/
public class CompanyExtractionApiClient {

	static final String BASE_PATH = "/internal/v1/company-extractions";
	private static final int EXTRACTION_SCHEMA_MAJOR = 1;
	private static final String FIELD_SET_VERSION = "company-fields-local-0.1";
	private static final String PROMPT_VERSION = "company-extract-ko-0.3-secure-structured1";
	// 보안 구조화 계약의 BE1 항목 사전 판(v6). 구 HTTP 계약으로 폴백하지 않는다
	private static final String PROFILE_FIELDS_VERSION = "2026-11-05.v6";

	private final RestClient restClient;
	private final String bearerToken;
	private final JsonMapper jsonMapper;

	public CompanyExtractionApiClient(RestClient restClient, String bearerToken, JsonMapper jsonMapper) {
		this.restClient = Objects.requireNonNull(restClient, "restClient");
		this.bearerToken = bearerToken == null || bearerToken.isBlank() ? null : bearerToken;
		this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
	}

	/**
	 * GMS 요청 본문 조립(AI는 모델을 부르지 않는다). 읽을 글이 없으면 status NOT_EXECUTED·modelRequest null.
	 */
	public Prepared prepare(ExtractionRequest request) {
		String expectedPolicy = expectedPolicy(request);
		JsonNode body = post("/prepare", request);
		JsonNode modelRequest = body.path("modelRequest");
		boolean ready = "READY".equals(body.path("status").asString(null));
		if (!"company-extraction/v1".equals(body.path("extractionSchemaVersion").asString(null))
			|| !expectedPolicy.equals(body.path("versions").path("transmissionPolicyVersion").asString(null))
			|| !matchingExtendedVersions(request, body)
			|| (!ready && !"NOT_EXECUTED".equals(body.path("status").asString(null)))) {
			throw CompanyTransmissionPolicy.rejected();
		}
		Prepared prepared = new Prepared(body.path("status").asString(null), body.path("reason").asString(null),
			ready ? modelRequest.path("request") : null, ready ? modelRequest.path("requestSha256").asString(null) : null,
			ready ? modelRequest.path("wireRequestBase64").asString(null) : null,
			ready ? modelRequest.path("wireRequestSha256").asString(null) : null,
			body.path("versions").path("transmissionPolicyVersion").asString(null),
			body.path("versions").path("modelContractVersion").asString(null));
		if (ready) CompanyTransmissionPolicy.validatedWire(prepared, jsonMapper);
		else if ((!modelRequest.isNull() && !modelRequest.isMissingNode())
			|| !("MASKING_UNSUPPORTED".equals(prepared.reason()) || "NO_USABLE_TEXT".equals(prepared.reason())))
			throw CompanyTransmissionPolicy.rejected();
		CompanyModelContract.require(prepared.modelContractVersion());
		return prepared;
	}

	/**
	 * GMS 원응답(또는 실패·미호출 사유)을 후처리해 후보 결과(CompanyPostprocessResult)를 그대로 돌려준다.
	 */
	public JsonNode postprocess(ExtractionRequest request, Stage stage) {
		String expectedPolicy = expectedPolicy(request);
		JsonNode result = post("/postprocess", new PostprocessRequest(request, Objects.requireNonNull(stage, "stage")));
		if (!"company-extraction/v1".equals(result.path("extractionSchemaVersion").asString(null))
			|| !expectedPolicy.equals(result.path("versions").path("transmissionPolicyVersion").asString(null))
			|| !matchingExtendedVersions(request, result))
			throw CompanyTransmissionPolicy.rejected();
		CompanyModelContract.require(result.path("versions").path("modelContractVersion").asString(null));
		return result;
	}

	private static String expectedPolicy(ExtractionRequest request) {
		Versions v = request.versions();
		if (request.extractionSchemaMajor() != EXTRACTION_SCHEMA_MAJOR) throw CompanyTransmissionPolicy.rejected();
		if (FIELD_SET_VERSION.equals(v.fieldSetVersion()) && PROMPT_VERSION.equals(v.promptVersion()))
			return CompanyTransmissionPolicy.VERSION;
		if ("company-fields-local-0.2".equals(v.fieldSetVersion())
			&& "company-extract-ko-0.4-completion-validity1".equals(v.promptVersion()))
			return CompanyTransmissionPolicy.COMPLETION_VERSION;
		throw CompanyTransmissionPolicy.rejected();
	}

	private static boolean matchingExtendedVersions(ExtractionRequest request, JsonNode response) {
		if (FIELD_SET_VERSION.equals(request.versions().fieldSetVersion())) return true;
		JsonNode versions = response.path("versions");
		return request.versions().fieldSetVersion().equals(versions.path("fieldSetVersion").asString(null))
			&& request.versions().promptVersion().equals(versions.path("promptVersion").asString(null))
			&& request.versions().profileFieldsVersion().equals(versions.path("profileFieldsVersion").asString(null));
	}

	private JsonNode post(String path, Object request) {
		byte[] body = jsonMapper.writeValueAsBytes(request);
		return read(exchange(() -> restClient.post().uri(BASE_PATH + path).headers(this::auth)
			.contentType(MediaType.APPLICATION_JSON).body(body).retrieve().body(byte[].class)));
	}

	private void auth(HttpHeaders headers) {
		if (bearerToken != null) {
			headers.setBearerAuth(bearerToken);
		}
	}

	private byte[] exchange(Supplier<byte[]> call) {
		byte[] body;
		try {
			body = call.get();
		} catch (RestClientResponseException e) {
			throw fromErrorResponse(e.getStatusCode().value(), e.getResponseBodyAsByteArray());
		} catch (ResourceAccessException e) {
			throw new CompanyExtractionApiException(null, CompanyExtractionApiException.TRANSPORT_ERROR, true,
				"AI 추출 서버에 연결하지 못했습니다.");
		} catch (RestClientException e) {
			throw new CompanyExtractionApiException(null, CompanyExtractionApiException.TRANSPORT_ERROR, true,
				"AI 추출 요청을 처리하지 못했습니다: " + e.getClass().getSimpleName());
		}
		if (body == null || body.length == 0) {
			throw new CompanyExtractionApiException(null, CompanyExtractionApiException.UNRECOGNIZED_ERROR, false,
				"AI 추출 응답 본문이 비어 있습니다.");
		}
		return body;
	}

	// 공통 오류 봉투 {success:false, error:{code, retryable, ...}}의 code·retryable만 옮긴다(본문 원문은 남기지 않음)
	private CompanyExtractionApiException fromErrorResponse(int status, byte[] body) {
		try {
			JsonNode error = jsonMapper.readTree(body).path("error");
			if (error.path("code").isString()) {
				return new CompanyExtractionApiException(status, error.path("code").asString(),
					error.path("retryable").asBoolean(false), "AI 추출 오류: " + error.path("code").asString());
			}
		} catch (RuntimeException ignored) {
			// 형식이 다른 오류 본문은 HTTP 상태만 남긴다
		}
		return new CompanyExtractionApiException(status, CompanyExtractionApiException.UNRECOGNIZED_ERROR,
			status >= 500, "AI 추출 오류 응답을 해석하지 못했습니다. HTTP " + status);
	}

	private JsonNode read(byte[] body) {
		try {
			return jsonMapper.readTree(body);
		} catch (RuntimeException e) {
			throw new CompanyExtractionApiException(null, CompanyExtractionApiException.UNRECOGNIZED_ERROR, false,
				"AI 추출 응답을 JSON으로 읽지 못했습니다.");
		}
	}

	/**
	 * prepare·postprocess 공통 입력(CompanyPrepareRequest).
	 *
	 * @param parsedDocument          저장해 둔 파싱 결과 봉투의 parsedDocument 그대로
	 * @param requestedCandidateTypes PROJECT·CERTIFICATION
	 */
	public record ExtractionRequest(String requestId, int extractionSchemaMajor, Target target,
									List<String> requestedCandidateTypes, Versions versions, JsonNode parsedDocument,
									Options options) {

		public ExtractionRequest {
			Objects.requireNonNull(requestId, "requestId");
			Objects.requireNonNull(target, "target");
			requestedCandidateTypes = List.copyOf(requestedCandidateTypes);
			Objects.requireNonNull(versions, "versions");
			Objects.requireNonNull(parsedDocument, "parsedDocument");
			Objects.requireNonNull(options, "options");
		}

		/** 현재 보안 구조화 v1 고정 버전과 BE1 사전 v6. 마스킹 미지원 문서는 거절한다. */
		public static ExtractionRequest of(String requestId, Target target, List<String> candidateTypes,
			JsonNode parsedDocument, Options options) {
			return new ExtractionRequest(requestId, EXTRACTION_SCHEMA_MAJOR, target, candidateTypes,
				new Versions(FIELD_SET_VERSION, PROMPT_VERSION, PROFILE_FIELDS_VERSION), parsedDocument, options);
		}

		/** Explicit opt-in for BE1 221 integration. Does not enable processing or adopt AI drafts. */
		public ExtractionRequest withCompletionFields() {
			return new ExtractionRequest(requestId, EXTRACTION_SCHEMA_MAJOR, target, requestedCandidateTypes,
				new Versions("company-fields-local-0.2", "company-extract-ko-0.4-completion-validity1",
					versions.profileFieldsVersion()), parsedDocument, options);
		}
	}

	/** documentType: PROJECT_EVIDENCE·CERTIFICATE만 추출 대상(그 밖은 AI가 422 DOCUMENT_TYPE_UNSUPPORTED). */
	public record Target(String companyId, String documentId, long contentVersion, String parseResultId,
						 String fileSha256, String documentType) {
	}

	public record Versions(String fieldSetVersion, String promptVersion, String profileFieldsVersion) {
	}

	/**
	 * @param onOverflow 입력 상한(3만 자) 초과 시 REJECT(422 INPUT_TOO_LONG) 또는 TRUNCATE_AT_BLOCK(블록 단위로 잘라 PARTIAL)
	 */
	@JsonInclude(JsonInclude.Include.NON_NULL)
	public record Options(Integer maxInputChars, String onOverflow) {
	}

	/**
	 * GMS 호출 결과(CompanyStageInput). status RESPONDED·FAILED·NOT_EXECUTED, reason은 실패·미호출 사유.
	 *
	 * @param response GMS 원응답(Responses 객체) 그대로. RESPONDED일 때만
	 */
	@JsonInclude(JsonInclude.Include.NON_NULL)
	public record Stage(String status, String reason, String requestSha256, JsonNode response) {
	}

	/**
	 * @param status        READY 또는 NOT_EXECUTED(읽을 글 없음)
	 * @param modelRequest  GMS에 그대로 보낼 Responses 요청 본문. NOT_EXECUTED면 null
	 * @param requestSha256 그 본문의 지문. postprocess stage에 그대로 넣는다
	 */
	public record Prepared(String status, String reason, JsonNode modelRequest, String requestSha256,
							String wireRequestBase64, String wireRequestSha256, String transmissionPolicyVersion, String modelContractVersion) {

		public boolean ready() {
			return modelRequest != null;
		}
	}

	// CompanyPostprocessRequest = 같은 입력 + stage. JSON은 평평한 한 객체
	record PostprocessRequest(String requestId, int extractionSchemaMajor, Target target,
							  List<String> requestedCandidateTypes, Versions versions, JsonNode parsedDocument,
							  Options options, Stage stage) {

		PostprocessRequest(ExtractionRequest request, Stage stage) {
			this(request.requestId(), request.extractionSchemaMajor(), request.target(),
				request.requestedCandidateTypes(), request.versions(), request.parsedDocument(), request.options(),
				stage);
		}
	}
}

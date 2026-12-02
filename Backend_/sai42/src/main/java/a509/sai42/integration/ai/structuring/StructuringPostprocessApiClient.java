package a509.sai42.integration.ai.structuring;

import java.util.Objects;

import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * AI 공고 구조화 후처리 내부 API 클라이언트({@code POST /internal/v1/structuring/postprocess}, 계약 {@code postprocess/v1}).
 * 한 번의 HTTP 호출만 한다. 재시도·GMS 호출·저장·응답 검증은 하지 않는다(구조화 실행기 몫).
 *
 * <ul>
 *   <li>{@code AiServiceConfig}가 AI 주소({@code sai42.ai-service.base-url})가 있을 때만 빈으로 등록한다.</li>
 *   <li>요청 본문은 호출자가 만든 wire 객체(BE2 {@code PostprocessRequest})를 그대로 JSON으로 보낸다. 본문(공고 블록 원문)은
 *       로그·예외 메시지에 남기지 않는다.</li>
 *   <li>성공 응답은 JSON 트리 그대로 돌려준다({@code responsePhase} PREPARING·FINAL 모두 HTTP 200). 내용 검증은
 *       {@code PostprocessResponseValidator}가 한다.</li>
 *   <li>오류 응답은 {@code error.code}·{@code error.retryable}을 {@link StructuringApiException}으로 옮긴다. 미지원
 *       {@code postprocessSchemaMajor}는 422다. retryable은 정보이며 여기서 다시 부르지 않는다.</li>
 * </ul>
 */
public class StructuringPostprocessApiClient {

	static final String POSTPROCESS_PATH = "/internal/v1/structuring/postprocess";
	static final String SPEC_PATH = "/internal/v1/structuring/spec";

	private final RestClient restClient;
	private final String bearerToken;
	private final JsonMapper jsonMapper;

	public StructuringPostprocessApiClient(RestClient restClient, String bearerToken, JsonMapper jsonMapper) {
		this.restClient = Objects.requireNonNull(restClient, "restClient");
		this.bearerToken = bearerToken == null || bearerToken.isBlank() ? null : bearerToken;
		this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
	}

	/** @param request wire 형식 요청 객체({@code postprocess-request.schema.json}) */
	public JsonNode postprocess(Object request) {
		Objects.requireNonNull(request, "request");
		return postprocessBytes(jsonMapper.writeValueAsBytes(request)).tree();
	}

	/**
	 * 호출자가 만든 바이트를 그대로 보낸다(구조화 실행기: 159에 남기는 송신 SHA와 실제 보낸 바이트를 같게).
	 *
	 * @param httpStatus 응답 HTTP 상태
	 * @param body       받은 응답 바이트 그대로
	 * @param tree       그 바이트를 읽은 JSON 객체
	 */
	public record Raw(int httpStatus, byte[] body, JsonNode tree) {
	}

	public Raw postprocessBytes(byte[] body) {
		Objects.requireNonNull(body, "body");
		ResponseEntity<byte[]> entity;
		try {
			entity = restClient.post().uri(POSTPROCESS_PATH).headers(headers -> {
				if (bearerToken != null) {
					headers.setBearerAuth(bearerToken);
				}
			}).contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toEntity(byte[].class);
		} catch (RestClientResponseException e) {
			throw fromErrorResponse(e.getStatusCode(), e.getResponseBodyAsByteArray());
		} catch (ResourceAccessException e) {
			throw new StructuringApiException(null, StructuringApiException.TRANSPORT_ERROR, null,
				"AI 구조화 서버에 연결하지 못했습니다.");
		} catch (RestClientException e) {
			throw new StructuringApiException(null, StructuringApiException.TRANSPORT_ERROR, null,
				"AI 구조화 요청을 처리하지 못했습니다: " + e.getClass().getSimpleName());
		}
		byte[] response = entity.getBody();
		if (response == null || response.length == 0) {
			throw new StructuringApiException(entity.getStatusCode().value(), StructuringApiException.INVALID_RESPONSE, null,
				"AI 구조화 응답 본문이 비어 있습니다.");
		}
		JsonNode tree;
		try {
			tree = jsonMapper.readTree(response);
		} catch (RuntimeException e) {
			throw new StructuringApiException(entity.getStatusCode().value(), StructuringApiException.INVALID_RESPONSE, null,
				"AI 구조화 응답을 JSON으로 읽지 못했습니다.");
		}
		if (tree == null || !tree.isObject()) {
			throw new StructuringApiException(entity.getStatusCode().value(), StructuringApiException.INVALID_RESPONSE, null,
				"AI 구조화 응답이 JSON 객체가 아닙니다.");
		}
		return new Raw(entity.getStatusCode().value(), response, tree);
	}

	/**
	 * AI 구조화 스펙 조회({@code GET /internal/v1/structuring/spec}, AI v2). 추출 프로필·스키마·프롬프트 버전과
	 * {@code requiredSchemaMajor}를 준다(계약 표본 {@code spec-v4.2.json}). 응답 JSON 객체를 그대로 돌려준다.
	 */
	public JsonNode spec() {
		byte[] response;
		try {
			response = restClient.get().uri(SPEC_PATH).headers(headers -> {
				if (bearerToken != null) {
					headers.setBearerAuth(bearerToken);
				}
			}).retrieve().body(byte[].class);
		} catch (RestClientResponseException e) {
			throw fromErrorResponse(e.getStatusCode(), e.getResponseBodyAsByteArray());
		} catch (RestClientException e) {
			throw new StructuringApiException(null, StructuringApiException.TRANSPORT_ERROR, null,
				"AI 구조화 스펙을 가져오지 못했습니다.");
		}
		JsonNode tree;
		try {
			tree = response == null ? null : jsonMapper.readTree(response);
		} catch (RuntimeException e) {
			tree = null;
		}
		if (tree == null || !tree.isObject()) {
			throw new StructuringApiException(null, StructuringApiException.INVALID_RESPONSE, null,
				"AI 구조화 스펙 응답이 JSON 객체가 아닙니다.");
		}
		return tree;
	}

	private StructuringApiException fromErrorResponse(HttpStatusCode status, byte[] body) {
		try {
			JsonNode error = jsonMapper.readTree(body).path("error");
			JsonNode code = error.path("code");
			if (code.isString() && !code.asString().isBlank()) {
				JsonNode retryable = error.path("retryable");
				return new StructuringApiException(status.value(), code.asString(),
					retryable.isBoolean() ? retryable.asBoolean() : null, "AI 구조화 오류: " + code.asString());
			}
		} catch (RuntimeException ignored) {
			// 형식이 다른 오류 본문은 HTTP 상태만 남긴다(본문은 남기지 않음)
		}
		return new StructuringApiException(status.value(), StructuringApiException.UNRECOGNIZED_ERROR, null,
			"AI 구조화 오류 응답을 해석하지 못했습니다. HTTP " + status.value());
	}
}

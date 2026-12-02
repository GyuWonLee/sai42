package a509.sai42.integration.ai.index;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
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
 * AI 검색 색인 내부 API(API 명세 9.7). 처리 결과를 저장한 문서를 색인에 등록하고(PUT), 삭제 문서는 색인에서 뺀다(DELETE).
 * 같은 documentId·contentVersion 재등록은 AI가 멱등하게 받는다. 한 번의 HTTP 호출만 하고 재시도·상태 저장은 하지 않는다.
 * 등록 응답은 indexVersion과 expiresAt(색인이 참조하는 파싱 결과의 만료 시각)을 읽는다. 같은 파싱 identity면 indexVersion이 그대로일
 * 수 있어 갱신 성공은 expiresAt으로 판단한다. indexedAt·deletedAt은 저장하지 않는다.
 */
public class DocumentIndexApiClient {

	static final String BASE_PATH = "/internal/v1/index/documents";

	private final RestClient restClient;
	private final String bearerToken;
	private final JsonMapper jsonMapper;

	public DocumentIndexApiClient(RestClient restClient, String bearerToken, JsonMapper jsonMapper) {
		this.restClient = Objects.requireNonNull(restClient, "restClient");
		this.bearerToken = bearerToken == null || bearerToken.isBlank() ? null : bearerToken;
		this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
	}

	/**
	 * 색인 등록.
	 *
	 * @return 색인 버전과 만료 시각. 만료 시각이 없거나 형식이 틀리면 오류(만료를 모르면 갱신을 예약할 수 없다)
	 */
	public IndexResult register(String documentId, IndexRequest request) {
		Objects.requireNonNull(request, "request");
		byte[] body = jsonMapper.writeValueAsBytes(request);
		JsonNode response = readBody(exchange(() -> restClient.put().uri(BASE_PATH + "/{documentId}", documentId)
			.headers(this::auth).contentType(MediaType.APPLICATION_JSON).body(body).retrieve().body(byte[].class)));
		return new IndexResult(indexVersion(response), expiresAt(response));
	}

	/**
	 * 색인 제거(문서 삭제에서 쓴다).
	 *
	 * @return 색인 버전(indexVersion)
	 */
	public String delete(String documentId) {
		return indexVersion(readBody(exchange(() -> restClient.delete().uri(BASE_PATH + "/{documentId}", documentId)
			.headers(this::auth).retrieve().body(byte[].class))));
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
			throw new DocumentIndexApiException(DocumentIndexApiException.TRANSPORT_ERROR,
				"AI 색인 서버에 연결하지 못했습니다.");
		} catch (RestClientException e) {
			throw new DocumentIndexApiException(DocumentIndexApiException.TRANSPORT_ERROR,
				"AI 색인 요청을 처리하지 못했습니다: " + e.getClass().getSimpleName());
		}
		if (body == null || body.length == 0) {
			throw new DocumentIndexApiException(DocumentIndexApiException.UNRECOGNIZED_ERROR,
				"AI 색인 응답 본문이 비어 있습니다.");
		}
		return body;
	}

	// 공통 오류 봉투 {success:false, error:{code, ...}}의 code와 HTTP 상태만 옮긴다(본문 원문은 남기지 않음)
	private DocumentIndexApiException fromErrorResponse(int status, byte[] body) {
		try {
			JsonNode code = jsonMapper.readTree(body).path("error").path("code");
			if (code.isString()) {
				return new DocumentIndexApiException(status, code.asString(), "AI 색인 오류: " + code.asString());
			}
		} catch (RuntimeException ignored) {
			// 형식이 다른 오류 본문은 HTTP 상태만 남긴다
		}
		return new DocumentIndexApiException(status, DocumentIndexApiException.UNRECOGNIZED_ERROR,
			"AI 색인 오류 응답을 해석하지 못했습니다. HTTP " + status);
	}

	// 응답 본문을 한 번만 읽는다. 읽지 못하면 빈 노드(아래 값 검사에서 오류)
	private JsonNode readBody(byte[] body) {
		try {
			return jsonMapper.readTree(body);
		} catch (RuntimeException e) {
			return jsonMapper.createObjectNode();
		}
	}

	private static String indexVersion(JsonNode body) {
		String value = body.path("indexVersion").asString(null);
		if (value == null || value.isBlank()) {
			throw unrecognized("indexVersion");
		}
		return value;
	}

	private static Instant expiresAt(JsonNode body) {
		String value = body.path("expiresAt").asString(null);
		if (value == null || value.isBlank()) {
			throw unrecognized("expiresAt");
		}
		try {
			return OffsetDateTime.parse(value).toInstant();
		} catch (DateTimeParseException e) {
			throw unrecognized("expiresAt");
		}
	}

	private static DocumentIndexApiException unrecognized(String field) {
		return new DocumentIndexApiException(DocumentIndexApiException.UNRECOGNIZED_ERROR,
			"AI 색인 응답에서 " + field + "을 읽지 못했습니다.");
	}

	/**
	 * 색인 등록 결과.
	 *
	 * @param expiresAt 색인이 참조하는 파싱 결과의 만료 시각. 이 시각 전에 색인 전용 재파싱으로 갱신한다
	 */
	public record IndexResult(String indexVersion, Instant expiresAt) {
	}

	/**
	 * 색인 등록 요청(API 9.7).
	 *
	 * @param aiJobId        색인할 파싱 결과의 AI 작업 ID
	 * @param documentDomain COMPANY 또는 NOTICE
	 * @param accessScope    기업 문서는 companyId, 공고 문서는 noticeVersionId
	 */
	public record IndexRequest(String aiJobId, String documentDomain, long contentVersion, AccessScope accessScope) {

		public IndexRequest {
			Objects.requireNonNull(aiJobId, "aiJobId");
			Objects.requireNonNull(documentDomain, "documentDomain");
			Objects.requireNonNull(accessScope, "accessScope");
		}

		/** 기업 문서 색인 요청. */
		public static IndexRequest company(String aiJobId, long contentVersion, String companyId) {
			return new IndexRequest(aiJobId, "COMPANY", contentVersion,
				new AccessScope(Objects.requireNonNull(companyId, "companyId"), null));
		}
	}

	@JsonInclude(JsonInclude.Include.NON_NULL)
	public record AccessScope(String companyId, String noticeVersionId) {
	}
}

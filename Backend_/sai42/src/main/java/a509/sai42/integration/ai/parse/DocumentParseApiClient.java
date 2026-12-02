package a509.sai42.integration.ai.parse;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import a509.sai42.common.idempotency.RequestHasher;
import a509.sai42.integration.ai.parse.DocumentProcessContract.Accepted;
import a509.sai42.integration.ai.parse.DocumentProcessContract.ErrorResponse;
import a509.sai42.integration.ai.parse.DocumentProcessContract.Request;
import a509.sai42.integration.ai.parse.DocumentProcessContract.Status;
import tools.jackson.databind.json.JsonMapper;

/**
 * AI 문서 파싱 내부 API 클라이언트(접수·상태·결과). 한 번의 HTTP 호출만 하고 재시도·polling 주기·저장은 하지 않는다.
 *
 * <ul>
 *   <li>{@code AiServiceConfig}가 AI 주소({@code sai42.ai-service.base-url})가 있을 때만 스프링 빈으로 등록한다. `company`·`notice` 모듈은 이 빈을
 *       주입받아 쓰고 같은 타입의 빈을 따로 만들지 않는다. 테스트는 {@code RestClient}(기준 주소 포함)와 선택 Bearer 토큰을 직접 넘겨
 *       만들 수 있다.</li>
 *   <li>요청 본문의 {@code downloadUrl}은 로그·예외 메시지에 남기지 않는다.</li>
 *   <li>결과는 응답 바이트 그대로 돌려준다(봉투 보존·지문 검증은 {@link DocumentProcessVerifier}).</li>
 *   <li>오류 응답은 {@code ErrorResponse}의 code·retryable·stage를 {@link DocumentParseApiException}으로 옮긴다. retryable은 정보다.</li>
 * </ul>
 */
public class DocumentParseApiClient {

	static final String BASE_PATH = "/internal/v1/document-processes";
	// HWP 원본 보기 PDF 상한
	private static final int MAX_PREVIEW_BYTES = 50 * 1024 * 1024;

	private final RestClient restClient;
	private final String bearerToken;
	private final JsonMapper jsonMapper;

	public DocumentParseApiClient(RestClient restClient, String bearerToken, JsonMapper jsonMapper) {
		this.restClient = Objects.requireNonNull(restClient, "restClient");
		this.bearerToken = bearerToken == null || bearerToken.isBlank() ? null : bearerToken;
		this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
	}

	/** 접수(HTTP 202). 응답 상관 필드는 {@link DocumentProcessVerifier#verifyAccepted}로 확인한다. */
	public Accepted submit(Request request) {
		Objects.requireNonNull(request, "request");
		byte[] body = jsonMapper.writeValueAsBytes(request);
		byte[] response = exchange(() -> restClient.post().uri(BASE_PATH).headers(this::auth).contentType(MediaType.APPLICATION_JSON)
			.body(body).retrieve().toEntity(byte[].class));
		return DocumentProcessVerifier.verifyAccepted(request, read(response, Accepted.class));
	}

	public Status status(Request request, String aiJobId) {
		return status(DocumentProcessVerifier.Correlation.of(request), aiJobId);
	}

	/** 폴링용: 원 요청 대신 015 기록의 상관 필드로 응답을 확인한다. */
	public Status status(DocumentProcessVerifier.Correlation expected, String aiJobId) {
		byte[] response = exchange(() -> restClient.get().uri(BASE_PATH + "/{aiJobId}", aiJobId).headers(this::auth).retrieve()
			.toEntity(byte[].class));
		return DocumentProcessVerifier.verifyStatus(expected, aiJobId, read(response, Status.class));
	}

	/**
	 * 결과 봉투 원응답 바이트. 처리 중 409 AI_JOB_NOT_COMPLETED, 결과 없는 종료 409 AI_RESULT_NOT_AVAILABLE, 보관 만료 410
	 * RESULT_EXPIRED는 {@link DocumentParseApiException}.
	 */
	public byte[] resultBytes(String aiJobId) {
		return exchange(() -> restClient.get().uri(BASE_PATH + "/{aiJobId}/result", aiJobId).headers(this::auth).retrieve()
			.toEntity(byte[].class));
	}

	/** 협조 취소. 종료 여부는 반환 상태와 후속 폴링으로 확인하며 DB 상태를 임의 전환하지 않는다. */
	public Status cancel(DocumentProcessVerifier.Correlation expected, String aiJobId, String reasonCode) {
		if (reasonCode == null || !reasonCode.matches("^[A-Z][A-Z0-9_]{1,63}$")) {
			throw new IllegalArgumentException("reasonCode 형식이 올바르지 않습니다.");
		}
		byte[] response = exchange(() -> restClient.post().uri(BASE_PATH + "/{aiJobId}/cancel", aiJobId)
			.headers(this::auth).contentType(MediaType.APPLICATION_JSON)
			.body(jsonMapper.writeValueAsBytes(java.util.Map.of("serviceJobId", expected.serviceJobId(),
				"attemptNo", expected.attemptNo(), "reasonCode", reasonCode)))
			.retrieve().toEntity(byte[].class));
		return DocumentProcessVerifier.verifyStatus(expected, aiJobId, read(response, Status.class));
	}

	private void auth(HttpHeaders headers) {
		if (bearerToken != null) {
			headers.setBearerAuth(bearerToken);
		}
	}

	/**
	 * 같은 파싱 작업의 SDK 원본 페이지 PDF(HWP 원본 보기). 응답의 원문 SHA-256이 기대한 원문과 같고, 본문이 PDF이며
	 * 상한(50MiB) 안이고 PDF SHA-256 헤더와 맞을 때만 돌려준다. 아니면 409 계열 예외.
	 */
	public byte[] previewBytes(String aiJobId, String sourceSha256) {
		return exchange(() -> {
			var response = restClient.get().uri(BASE_PATH + "/{aiJobId}/preview", aiJobId).headers(this::auth)
				.accept(MediaType.APPLICATION_PDF).retrieve().toEntity(byte[].class);
			if (response.getStatusCode().value() != 200
				|| !sourceSha256.equals(response.getHeaders().getFirst("X-Source-Sha256"))) {
				throw new DocumentParseApiException(409, "HWP_PREVIEW_SOURCE_MISMATCH", false, null,
					"원문과 미리보기가 다릅니다.");
			}
			byte[] bytes = response.getBody();
			if (bytes == null || bytes.length < 5 || bytes.length > MAX_PREVIEW_BYTES || bytes[0] != '%'
				|| bytes[1] != 'P' || bytes[2] != 'D' || bytes[3] != 'F'
				|| !RequestHasher.sha256(bytes).equals(response.getHeaders().getFirst("X-PDF-Sha256"))) {
				throw new DocumentParseApiException(409, "HWP_PREVIEW_INTEGRITY_FAILED", false, null,
					"미리보기 무결성 오류입니다.");
			}
			return response;
		});
	}

	/**
	 * {@link #derivedHwpxBytes}가 이 코드로 실패하면 HWPX를 쓸 수 없는 것이라 SDK PDF로 대체한다(기업 자료함·공고 첨부 공용).
	 * AI: 변환본 없음·변환 실패·보관 파일 무결성 실패. 클라이언트: 원문 불일치·받은 응답 오류.
	 */
	public static final Set<String> HWPX_FALLBACK_CODES = Set.of("HWPX_NOT_AVAILABLE",
		"HWP_OSS_CONVERT_FAILED", "HWPX_INTEGRITY_FAILED", "HWPX_SOURCE_MISMATCH", "HWPX_RESPONSE_INVALID");

	/** HWPX 미리보기 원본으로 쓰는 ZIP 머리(PK\3\4). */
	private static final byte[] ZIP_HEADER = {0x50, 0x4B, 0x03, 0x04};

	/**
	 * 같은 파싱 작업이 hwp2hwpx로 만들어 보관한 HWPX(HWP 원본 보기를 백엔드 변환기로 만들 때, AI 11-16 계약).
	 * 응답의 원문 SHA-256({@code X-Source-Sha256})이 기대한 원문과 같고, 본문이 ZIP(HWPX)이며 상한(50MiB) 안이고
	 * HWPX SHA-256 헤더({@code X-Derived-Sha256})와 맞을 때만 돌려준다. 아니면 409 {@code HWPX_SOURCE_MISMATCH}(원문이 다름)·
	 * {@code HWPX_RESPONSE_INVALID}(받은 본문이 ZIP이 아니거나 상한 초과·SHA 불일치). AI가 보관 파일 무결성 실패로 답한
	 * {@code HWPX_INTEGRITY_FAILED}와 구분해 로그로 어느 쪽 문제인지 알 수 있게 한다.
	 * AI 오류(404 작업 없음, 409 {@code AI_JOB_NOT_COMPLETED}·{@code HWPX_NOT_AVAILABLE}·{@code HWP_OSS_CONVERT_FAILED}·
	 * {@code HWPX_INTEGRITY_FAILED}, 410 {@code RESULT_EXPIRED})는 코드 그대로 {@link DocumentParseApiException}으로 올린다.
	 */
	public byte[] derivedHwpxBytes(String aiJobId, String sourceSha256) {
		return exchange(() -> {
			var response = restClient.get().uri(BASE_PATH + "/{aiJobId}/derived-hwpx", aiJobId).headers(this::auth)
				.accept(MediaType.parseMediaType("application/hwp+zip"), MediaType.APPLICATION_OCTET_STREAM).retrieve()
				.toEntity(byte[].class);
			if (response.getStatusCode().value() != 200
				|| !sourceSha256.equals(response.getHeaders().getFirst("X-Source-Sha256"))) {
				throw new DocumentParseApiException(409, "HWPX_SOURCE_MISMATCH", false, null, "원문과 변환된 HWPX가 다릅니다.");
			}
			byte[] bytes = response.getBody();
			if (bytes == null || bytes.length < ZIP_HEADER.length || bytes.length > MAX_PREVIEW_BYTES
				|| !java.util.Arrays.equals(bytes, 0, ZIP_HEADER.length, ZIP_HEADER, 0, ZIP_HEADER.length)
				|| !RequestHasher.sha256(bytes).equals(response.getHeaders().getFirst("X-Derived-Sha256"))) {
				throw new DocumentParseApiException(409, "HWPX_RESPONSE_INVALID", false, null, "받은 HWPX 응답이 올바르지 않습니다.");
			}
			return response;
		});
	}

	/**
	 * HWP 원본 보기 준비 상태(preview-capability)를 한 번 읽는다. 두 경로를 다 볼 때 같은 API를 두 번 부르지 않으려는 것이다.
	 * AI에 이 기능이 없으면(404) 둘 다 false. 그 밖의 오류는 {@link DocumentParseApiException}.
	 */
	@SuppressWarnings("unchecked")
	public PreviewCapability previewCapability() {
		try {
			Map<String, Object> body = read(exchange(() -> restClient.get().uri(BASE_PATH + "/preview-capability")
				.headers(this::auth).retrieve().toEntity(byte[].class)), Map.class);
			return new PreviewCapability(
				Boolean.TRUE.equals(body.get("nativePreview")) && Boolean.TRUE.equals(body.get("workerReady")),
				Boolean.TRUE.equals(body.get("derivedHwpx")));
		} catch (DocumentParseApiException e) {
			if (Integer.valueOf(404).equals(e.httpStatus())) {
				return new PreviewCapability(false, false);
			}
			throw e;
		}
	}

	/**
	 * @param nativeReady SDK로 원본 페이지 PDF를 만들 수 있음({@code nativePreview} + {@code workerReady})
	 * @param hwpxReady   hwp2hwpx로 HWPX를 만들 수 있음({@code derivedHwpx}, AI 11-16 계약). SDK 상태와 따로 온다
	 */
	public record PreviewCapability(boolean nativeReady, boolean hwpxReady) {
	}

	/** AI가 hwp2hwpx로 HWPX를 만들 수 있으면 true. AI에 이 기능이 없으면(404) false. */
	public boolean hwpxPreviewReady() {
		return previewCapability().hwpxReady();
	}

	/** AI가 HWP 원본 보기 PDF를 만들 수 있으면(SDK 지원·워커 준비) true. AI에 이 기능이 없으면(404) false. */
	public boolean nativePreviewReady() {
		return previewCapability().nativeReady();
	}

	private byte[] exchange(Supplier<ResponseEntity<byte[]>> call) {
		ResponseEntity<byte[]> entity;
		try {
			entity = call.get();
		} catch (RestClientResponseException e) {
			throw fromErrorResponse(e.getStatusCode(), e.getResponseBodyAsByteArray());
		} catch (ResourceAccessException e) {
			throw new DocumentParseApiException(null, DocumentParseApiException.TRANSPORT_ERROR, null, null,
				"AI 파싱 서버에 연결하지 못했습니다.");
		} catch (RestClientException e) {
			throw new DocumentParseApiException(null, DocumentParseApiException.TRANSPORT_ERROR, null, null,
				"AI 파싱 요청을 처리하지 못했습니다: " + e.getClass().getSimpleName());
		}
		byte[] body = entity.getBody();
		if (body == null || body.length == 0) {
			throw new DocumentProcessVerifier.Violation("AI 응답 본문이 비어 있습니다.");
		}
		return body;
	}

	private DocumentParseApiException fromErrorResponse(HttpStatusCode status, byte[] body) {
		try {
			ErrorResponse error = jsonMapper.readValue(body, ErrorResponse.class);
			if (error != null && error.error() != null && error.error().code() != null) {
				return new DocumentParseApiException(status.value(), error.error().code(), error.error().retryable(),
					error.error().stage(), "AI 파싱 오류: " + error.error().code());
			}
		} catch (RuntimeException ignored) {
			// 형식이 다른 오류 본문은 HTTP 상태만 남긴다(본문은 남기지 않음)
		}
		return new DocumentParseApiException(status.value(), DocumentParseApiException.UNRECOGNIZED_ERROR, null, null,
			"AI 파싱 오류 응답을 해석하지 못했습니다. HTTP " + status.value());
	}

	private <T> T read(byte[] body, Class<T> type) {
		try {
			return jsonMapper.readValue(body, type);
		} catch (RuntimeException e) {
			throw new DocumentProcessVerifier.Violation("AI 응답을 " + type.getSimpleName() + "으로 읽지 못했습니다.");
		}
	}
}

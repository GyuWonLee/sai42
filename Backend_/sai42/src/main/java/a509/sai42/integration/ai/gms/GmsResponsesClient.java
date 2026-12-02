package a509.sai42.integration.ai.gms;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.net.ConnectException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Objects;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import a509.sai42.integration.ai.extraction.CompanyExtractionApiClient.Prepared;
import a509.sai42.integration.ai.extraction.CompanyTransmissionPolicy;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
	* GMS(OpenAI 호환) Responses API 호출 1회. 요청 본문은 AI가 조립한 것을 바꾸지 않고 보내고, 응답은 원문 그대로 돌려준다.
	* 재시도는 하지 않고 결과만 구분한다(재시도 여부는 호출자가 정한다). 요청·응답 본문과 키는 로그·예외에 남기지 않는다.
	* <p>
	* 다시 보낼 만한 실패는 요청이 가지 않은 것이 확실한 연결 실패와 429뿐이다. 읽기 시간 초과·5xx·그 밖의 오류는 GMS가 이미 처리해
	* 비용이 났을 수 있어 다시 보내지 않는다(AI 협의 2026-11-06).
	*/
public class GmsResponsesClient {

	static final String PATH = "/responses";

	private final RestClient restClient;
	private final String apiKey;
	private final JsonMapper jsonMapper;

	public GmsResponsesClient(RestClient restClient, String apiKey, JsonMapper jsonMapper) {
		this.restClient = Objects.requireNonNull(restClient, "restClient");
		this.apiKey = Objects.requireNonNull(apiKey, "apiKey");
		this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
	}

	public Outcome call(JsonNode request) {
		return send(jsonMapper.writeValueAsBytes(Objects.requireNonNull(request, "request")));
	}

	/** Company extraction only: validate contract and exact bytes again immediately before HTTP. */
	public Outcome callProtected(Prepared prepared) {
		return send(CompanyTransmissionPolicy.validatedWire(prepared, jsonMapper));
	}


	/** 원응답 보관 상한(159와 같음). 초과 시 접두부만 반환하고 complete=false로 표시한다. */
	public static final int RAW_RESPONSE_MAX_BYTES = 16 * 1024 * 1024;

	/**
	 * 호출자가 계약·wire SHA를 검증한 요청 바이트를 그대로 한 번 보낸다. 기업 전용 계약 검사는 하지 않는다.
	 * JSON 파싱/재직렬화·상태별 재시도·본문/키 로깅은 없다. 호출자는 complete와 failure 확인 후159에 기록해야 한다.
	 * 주입한 HTTP 클라이언트 자체의 자동 재시도도 꺼 두어야 한다.
	 */
	public RawOutcome sendExact(byte[] body) {
		Objects.requireNonNull(body, "body");
		byte[] wire = body.clone();
		try {
			return restClient.post().uri(PATH).headers(headers -> headers.setBearerAuth(apiKey))
				.contentType(MediaType.APPLICATION_JSON).body(wire).exchange((request, response) -> {
					int status = response.getStatusCode().value();
					Duration retry = status == 429 ? retryAfter(response.getHeaders()) : null;
					ByteArrayOutputStream bytes = new ByteArrayOutputStream();
					long observed = 0;
					try {
						InputStream in = response.getBody();
						byte[] buffer = new byte[8192];
						while (true) {
							int n = in.read(buffer, 0, (int) Math.min(buffer.length, RAW_RESPONSE_MAX_BYTES + 1L - observed));
							if (n < 0) {
								long expected = response.getHeaders().getContentLength();
								if (expected >= 0 && observed != expected) {
									return new RawOutcome(status, bytes.toByteArray(), RawFailure.CALL_FAILED, retry, observed, false);
								}
								return new RawOutcome(status, bytes.toByteArray(), status >= 200 && status < 300 ? null
									: RawFailure.HTTP_ERROR, retry, observed, true);
							}
							int keep = Math.min(n, RAW_RESPONSE_MAX_BYTES - bytes.size());
							bytes.write(buffer, 0, keep);
							observed += n;
							if (observed > RAW_RESPONSE_MAX_BYTES) {
								return new RawOutcome(status, bytes.toByteArray(), RawFailure.RESPONSE_TOO_LARGE, retry,
									observed, false);
							}
						}
					} catch (IOException e) {
						return new RawOutcome(status, bytes.toByteArray(), isTimeout(e) ? RawFailure.TIMEOUT
							: RawFailure.CALL_FAILED, retry, observed, false);
					}
				});
		} catch (ResourceAccessException e) {
			RawFailure failure = hasCause(e, ConnectException.class) || hasCause(e, HttpConnectTimeoutException.class)
				? RawFailure.CONNECTION_FAILED : isTimeout(e) ? RawFailure.TIMEOUT : RawFailure.CALL_FAILED;
			return new RawOutcome(null, null, failure, null, 0, false);
		} catch (RestClientException e) {
			return new RawOutcome(null, null, RawFailure.CALL_FAILED, null, 0, false);
		}
	}

	private static boolean isTimeout(Throwable error) {
		return hasCause(error, HttpTimeoutException.class) || hasCause(error, SocketTimeoutException.class);
	}

	private static boolean hasCause(Throwable error, Class<? extends Throwable> type) {
		for (Throwable cause = error; cause != null; cause = cause.getCause()) {
			if (type.isInstance(cause)) {
				return true;
			}
		}
		return false;
	}

	/** CONNECTION_FAILED만 송신 전 실패다. 그 밖의 통신 실패는 송신됐을 가능성이 있다. */
	public enum RawFailure {
		CONNECTION_FAILED, TIMEOUT, HTTP_ERROR, CALL_FAILED, RESPONSE_TOO_LARGE
	}

	/**
	 * body는 받은 원바이트다. 초과/중단 시 접두부이므로 완전한 원응답 SHA로 취급하지 않는다.
	 * responseBytesObserved는 초과 시 상한+1의 하한값, complete=true일 때만 전체 응답 크기다.
	 * null body는 응답 미수신, 빈 배열은 빈 응답이다. HTTP 오류도 완전 수신이면 complete=true다.
	 */
	public record RawOutcome(Integer httpStatus, byte[] body, RawFailure failure, Duration retryAfter,
							 long responseBytesObserved, boolean complete) {
		public RawOutcome {
			body = body == null ? null : body.clone();
		}

		@Override
		public byte[] body() {
			return body == null ? null : body.clone();
		}
	}

	private Outcome send(byte[] body) {
		byte[] response;
		try {
			response = restClient.post().uri(PATH).headers(headers -> headers.setBearerAuth(apiKey))
				.contentType(MediaType.APPLICATION_JSON).body(body).retrieve().body(byte[].class);
		} catch (RestClientResponseException e) {
			int status = e.getStatusCode().value();
			return status == 429 ? Outcome.rateLimited(retryAfter(e.getResponseHeaders()))
				: Outcome.failed(Failure.HTTP_ERROR, status, false);
		} catch (ResourceAccessException e) {
			Throwable cause = e.getCause();
			// 연결 시간 초과도 HttpTimeoutException이라 읽기 시간 초과보다 먼저 본다
			if (cause instanceof ConnectException || cause instanceof HttpConnectTimeoutException) {
				return Outcome.failed(Failure.CALL_FAILED, null, true);
			}
			return Outcome.failed(cause instanceof HttpTimeoutException ? Failure.TIMEOUT : Failure.CALL_FAILED, null,
				false);
		} catch (RestClientException e) {
			return Outcome.failed(Failure.CALL_FAILED, null, false);
		}
		try {
			return Outcome.responded(jsonMapper.readTree(response));
		} catch (RuntimeException e) {
			// 응답은 왔지만 JSON이 아니다. 비용은 이미 났을 수 있어 같은 요청을 다시 보내지 않는다
			return Outcome.failed(Failure.CALL_FAILED, null, false);
		}
	}

	// Retry-After: 초 또는 HTTP 날짜. 없거나 읽을 수 없으면 null(호출자의 기본 간격)
	static Duration retryAfter(HttpHeaders headers) {
		String value = headers == null ? null : headers.getFirst(HttpHeaders.RETRY_AFTER);
		if (value == null || value.isBlank()) {
			return null;
		}
		String trimmed = value.trim();
		if (trimmed.length() <= 9 && trimmed.chars().allMatch(Character::isDigit)) {
			return Duration.ofSeconds(Long.parseLong(trimmed));
		}
		try {
			Instant at = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
			Duration wait = Duration.between(Instant.now(), at);
			return wait.isNegative() ? Duration.ZERO : wait;
		} catch (DateTimeParseException e) {
			return null;
		}
	}

	/**
	 * AI 후처리 stage.reason과 같은 값(CALL_FAILED·TIMEOUT·HTTP_ERROR).
	 */
	public enum Failure {
		CALL_FAILED, TIMEOUT, HTTP_ERROR
	}

	/**
	 * @param response   GMS 원응답. 실패면 null
	 * @param failure    실패 사유. 응답을 받았으면 null
	 * @param httpStatus 오류 응답의 HTTP 상태(없으면 null)
	 * @param retryable  다시 보낼 만한 실패(요청이 가지 않은 연결 실패·429)인지
	 * @param retryAfter 429의 Retry-After. 없으면 null
	 */
	public record Outcome(JsonNode response, Failure failure, Integer httpStatus, boolean retryable,
						  Duration retryAfter) {

		static Outcome responded(JsonNode response) {
			return new Outcome(Objects.requireNonNull(response), null, null, false, null);
		}

		static Outcome failed(Failure failure, Integer httpStatus, boolean retryable) {
			return new Outcome(null, failure, httpStatus, retryable, null);
		}

		// 429: 다시 보낼 만하다
		static Outcome rateLimited(Duration retryAfter) {
			return new Outcome(null, Failure.HTTP_ERROR, 429, true, retryAfter);
		}

		public boolean responded() {
			return response != null;
		}
	}
}

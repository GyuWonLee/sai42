package a509.sai42.integration.procurement.notice;

import java.net.SocketTimeoutException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import a509.sai42.integration.procurement.notice.dto.ServiceNoticeItem;
import a509.sai42.integration.procurement.notice.dto.ServiceNoticeListResponse;
import a509.sai42.integration.procurement.notice.dto.ServiceNoticeSearchRequest;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * 조달청 나라장터 입찰공고정보서비스({@code BidPublicInfoService}) 클라이언트.
 *
 * <p>지금은 용역 공고 목록 조회({@code getBidPblancListInfoServc}) 하나만 제공한다.
 * 한 번의 HTTP 호출만 수행하며 자동 재시도·페이지 순회·DB 저장은 하지 않는다.</p>
 *
 * <p>민감값 처리: 서비스키는 요청 URI에만 들어가고 {@code requestParams}·로그·예외 메시지·예외 원인·원문 응답에는
 * 남기지 않는다. 원문 응답과 공고 목록은 로그에 출력하지 않는다.</p>
 */
@Component
public class BidNoticeApiClient {

	public static final String SERVICE_NAME = "BidPublicInfoService";
	public static final String SERVICE_NOTICE_LIST_OPERATION = "getBidPblancListInfoServc";
	public static final String RESPONSE_FORMAT = "json";
	public static final String HASH_ALGORITHM = "SHA-256";

	private static final Logger log = LoggerFactory.getLogger(BidNoticeApiClient.class);

	private static final String SUCCESS_RESULT_CODE = "00";
	// 실호출로 검증한 조회구분은 기간 조회(1)뿐이다.
	private static final String INQRY_DIV_BY_PERIOD = "1";
	// 공고번호 재확인 조회(NTC-001). 조건 조회 3종과 같은 값이며 목록 API에서는 아직 실호출 미검증(재확인 스위치 켜기 전 확인)
	private static final String INQRY_DIV_BY_NOTICE_NO = "2";
	private static final ZoneId PROVIDER_ZONE = ZoneId.of("Asia/Seoul");
	private static final DateTimeFormatter INQRY_DT_FORMAT = DateTimeFormatter.ofPattern("yyyyMMddHHmm");

	// 앱 전역 Jackson 설정(이름 전략 등)이 바뀌어도 외부 응답 계약이 흔들리지 않도록 전용 매퍼를 쓴다.
	private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

	private final RestClient restClient;
	private final BidNoticeApiProperties properties;
	private final SensitiveValueMasker masker;

	public BidNoticeApiClient(@Qualifier("bidNoticeRestClient") RestClient restClient,
			BidNoticeApiProperties properties) {
		this.restClient = restClient;
		this.properties = properties;
		this.masker = new SensitiveValueMasker(properties.serviceKey());
	}

	public ServiceNoticeListResult fetchServiceNotices(ServiceNoticeSearchRequest request) {
		if (request == null) {
			throw new IllegalArgumentException("조회 요청은 필수입니다.");
		}
		if (!properties.hasServiceKey()) {
			throw new IllegalStateException("나라장터 서비스키(integration.procurement.bid-notice.service-key)가 설정되지 않았습니다.");
		}

		Map<String, String> requestParams = requestParams(request);
		Instant requestedAt = Instant.now();
		long startedNanos = System.nanoTime();

		ResponseEntity<byte[]> response;
		try {
			response = restClient.get()
					.uri(uriBuilder -> {
						// 경로에만 접미사(예: 02 버전)를 붙인다. 기록·해시에 쓰는 이름은 SERVICE_NOTICE_LIST_OPERATION 그대로
						uriBuilder.path(properties.operationPath(SERVICE_NOTICE_LIST_OPERATION))
								// 서비스키는 URI 변수로 넘겨 VALUES_ONLY 인코딩을 적용받게 한다.
								.queryParam("serviceKey", "{serviceKey}");
						requestParams.forEach(uriBuilder::queryParam);
						return uriBuilder.build(Map.of("serviceKey", properties.serviceKey()));
					})
					.retrieve()
					.toEntity(byte[].class);
		} catch (RestClientResponseException e) {
			int status = e.getStatusCode().value();
			String raw = masker.mask(e.getResponseBodyAsString(StandardCharsets.UTF_8));
			throw fail(BidNoticeApiException.builder(BidNoticeApiFailureType.HTTP_ERROR)
					.retryable(isRetryableHttpStatus(status))
					.httpStatus(status)
					.rawResponse(emptyToNull(raw), hashOrNull(raw)),
					requestParams, requestedAt, startedNanos,
					"나라장터 용역 공고 조회가 HTTP 오류로 실패했습니다. httpStatus=" + status, e);
		} catch (ResourceAccessException e) {
			// 연결 거부·호스트 조회 실패·타임아웃 등 응답을 받지 못한 경우. 일시적일 수 있어 재시도 가능으로 둔다.
			boolean timeout = hasCause(e, SocketTimeoutException.class);
			throw fail(BidNoticeApiException.builder(BidNoticeApiFailureType.TRANSPORT_ERROR)
					.retryable(true)
					.timeout(timeout),
					requestParams, requestedAt, startedNanos,
					timeout ? "나라장터 용역 공고 조회 요청이 시간 내에 완료되지 않았습니다."
							: "나라장터 용역 공고 조회 중 네트워크 오류가 발생했습니다.", e);
		} catch (RestClientException e) {
			throw fail(BidNoticeApiException.builder(BidNoticeApiFailureType.TRANSPORT_ERROR),
					requestParams, requestedAt, startedNanos,
					"나라장터 용역 공고 조회 요청을 처리하지 못했습니다.", e);
		}

		int httpStatus = response.getStatusCode().value();
		String raw = masker.mask(decode(response));
		String rawHash = hash(raw);

		ServiceNoticeListResponse parsed;
		try {
			parsed = JSON_MAPPER.readValue(raw, ServiceNoticeListResponse.class);
		} catch (JacksonException e) {
			throw fail(parsingError(httpStatus, raw, rawHash), requestParams, requestedAt, startedNanos,
					"나라장터 용역 공고 조회 응답을 확인된 JSON 구조로 읽지 못했습니다.", e);
		}

		if (parsed == null || parsed.payload() == null || parsed.payload().header() == null
				|| parsed.payload().header().resultCode() == null) {
			// 오류 응답은 response가 아닌 다른 봉투로 온다(예: {"nkoneps.com.response.ResponseError":{"header":{"resultCode":"07",
			// "resultMsg":"입력범위값 초과 에러"}}}). 그 결과코드를 읽어 원천 오류로 남긴다(2026-11-12 운영: PARSING_ERROR로만 남던 문제)
			String[] error = errorEnvelope(raw);
			if (error != null) {
				throw fail(BidNoticeApiException.builder(BidNoticeApiFailureType.PROVIDER_ERROR)
						.httpStatus(httpStatus)
						.result(error[0], masker.mask(error[1]))
						.rawResponse(raw, rawHash),
						requestParams, requestedAt, startedNanos,
						"나라장터 용역 공고 조회 결과코드 오류: resultCode=" + error[0], null);
			}
			throw fail(parsingError(httpStatus, raw, rawHash), requestParams, requestedAt, startedNanos,
					"나라장터 용역 공고 조회 응답에 response.header.resultCode가 없습니다.", null);
		}

		ServiceNoticeListResponse.Header header = parsed.payload().header();
		String resultMessage = masker.mask(header.resultMsg());
		if (!SUCCESS_RESULT_CODE.equals(header.resultCode())) {
			// 공식 문서로 재시도 가능 여부를 확인한 결과코드가 없어 모두 재시도 불가로 둔다.
			throw fail(BidNoticeApiException.builder(BidNoticeApiFailureType.PROVIDER_ERROR)
					.httpStatus(httpStatus)
					.result(header.resultCode(), resultMessage)
					.rawResponse(raw, rawHash),
					requestParams, requestedAt, startedNanos,
					"나라장터 용역 공고 조회 결과코드 오류: resultCode=" + header.resultCode(), null);
		}

		ServiceNoticeListResponse.Body body = parsed.payload().body();
		if (body == null || body.totalCount() == null) {
			throw fail(parsingError(httpStatus, raw, rawHash).result(header.resultCode(), resultMessage),
					requestParams, requestedAt, startedNanos,
					"나라장터 용역 공고 조회 응답에 response.body.totalCount가 없습니다.", null);
		}

		long totalCount = body.totalCount();
		List<ServiceNoticeItem> items = body.items();
		String inconsistency = findInconsistency(request, totalCount, items);
		if (inconsistency != null) {
			throw fail(BidNoticeApiException.builder(BidNoticeApiFailureType.INCONSISTENT_RESPONSE)
					.httpStatus(httpStatus)
					.result(header.resultCode(), resultMessage)
					.rawResponse(raw, rawHash),
					requestParams, requestedAt, startedNanos,
					"나라장터 용역 공고 조회 응답 내용이 맞지 않습니다: " + inconsistency, null);
		}

		Duration elapsed = Duration.ofNanos(System.nanoTime() - startedNanos);
		ServiceNoticeListResult result = new ServiceNoticeListResult(
				SERVICE_NAME, SERVICE_NOTICE_LIST_OPERATION, requestParams,
				requestedAt, requestedAt.plus(elapsed), elapsed,
				httpStatus, header.resultCode(), resultMessage,
				totalCount, request.pageNo(), request.numOfRows(),
				outcome(request, totalCount, items), items,
				RESPONSE_FORMAT, raw, HASH_ALGORITHM, rawHash);

		log.info("나라장터 용역 공고 조회 성공: operation={}, outcome={}, httpStatus={}, resultCode={}, totalCount={}, "
						+ "pageNo={}, numOfRows={}, returnedCount={}, elapsedMs={}",
				SERVICE_NOTICE_LIST_OPERATION, result.outcome(), httpStatus, header.resultCode(), totalCount,
				request.pageNo(), request.numOfRows(), result.returnedCount(), elapsed.toMillis());
		return result;
	}

	/**
	 * 실제 요청에 쓰는 서비스키 외 파라미터. 호출 전에 041 {@code request_params_json}을 남길 때도 쓴다.
	 */
	public static Map<String, String> requestParams(ServiceNoticeSearchRequest request) {
		Map<String, String> params = new LinkedHashMap<>();
		params.put("pageNo", String.valueOf(request.pageNo()));
		params.put("numOfRows", String.valueOf(request.numOfRows()));
		params.put("type", RESPONSE_FORMAT);
		if (request.byNoticeNo()) {
			params.put("inqryDiv", INQRY_DIV_BY_NOTICE_NO);
			params.put("bidNtceNo", request.noticeNo());
			return params;
		}
		params.put("inqryDiv", INQRY_DIV_BY_PERIOD);
		params.put("inqryBgnDt", toProviderDateTime(request.inquiryFrom()));
		params.put("inqryEndDt", toProviderDateTime(request.inquiryTo()));
		return params;
	}

	static String toProviderDateTime(Instant instant) {
		return INQRY_DT_FORMAT.format(instant.atZone(PROVIDER_ZONE));
	}

	/**
	 * 구조는 정상이지만 내용이 서로 맞지 않는 경우를 찾는다. 없으면 {@code null}.
	 * totalCount가 양수인데 요청 페이지가 전체 범위 안이면서 items가 비어 있으면 정상 0건이 아니라 비정상으로 본다.
	 */
	private static String findInconsistency(ServiceNoticeSearchRequest request, long totalCount,
			List<ServiceNoticeItem> items) {
		if (totalCount < 0) {
			return "totalCount가 음수입니다. totalCount=" + totalCount;
		}
		if (totalCount == 0 && !items.isEmpty()) {
			return "totalCount가 0인데 items가 " + items.size() + "건 있습니다.";
		}
		if (items.size() > request.numOfRows()) {
			return "items가 요청한 numOfRows보다 많습니다. items=" + items.size() + ", numOfRows=" + request.numOfRows();
		}
		if (totalCount > 0 && items.isEmpty() && !isPageOutOfRange(request, totalCount)) {
			return "totalCount=" + totalCount + "인데 범위 안 페이지(pageNo=" + request.pageNo() + ")의 items가 비어 있습니다.";
		}
		return null;
	}

	private static ServiceNoticeListOutcome outcome(ServiceNoticeSearchRequest request, long totalCount,
			List<ServiceNoticeItem> items) {
		if (!items.isEmpty()) {
			return ServiceNoticeListOutcome.WITH_DATA;
		}
		if (totalCount == 0) {
			return ServiceNoticeListOutcome.NO_MATCHING_NOTICES;
		}
		return ServiceNoticeListOutcome.PAGE_OUT_OF_RANGE;
	}

	private static boolean isPageOutOfRange(ServiceNoticeSearchRequest request, long totalCount) {
		long firstRowOffset = (long) (request.pageNo() - 1) * request.numOfRows();
		return firstRowOffset >= totalCount;
	}

	/** 일시적 장애로 볼 수 있는 HTTP 상태만 재시도 가능으로 둔다. */
	static boolean isRetryableHttpStatus(int status) {
		return status == 408 || status == 429 || status >= 500;
	}

	/**
	 * {@code response} 봉투가 아닌 오류 응답에서 결과코드·메시지를 찾는다: 최상위 객체의 어느 칸이든 그 아래 {@code header.resultCode}가
	 * 문자열이면 그 값. 없으면 null.
	 *
	 * @return {결과코드, 메시지(없으면 null)} 또는 null
	 */
	static String[] errorEnvelope(String raw) {
		try {
			tools.jackson.databind.JsonNode root = JSON_MAPPER.readTree(raw);
			if (root == null || !root.isObject()) {
				return null;
			}
			for (tools.jackson.databind.JsonNode envelope : root) {
				tools.jackson.databind.JsonNode code = envelope.path("header").path("resultCode");
				if (code.isString() && !code.asString().isBlank()) {
					tools.jackson.databind.JsonNode message = envelope.path("header").path("resultMsg");
					return new String[] {code.asString(), message.isString() ? message.asString() : null};
				}
			}
			return null;
		} catch (JacksonException e) {
			return null;
		}
	}

	private BidNoticeApiException.Builder parsingError(int httpStatus, String raw, String rawHash) {
		return BidNoticeApiException.builder(BidNoticeApiFailureType.PARSING_ERROR)
				.httpStatus(httpStatus)
				.rawResponse(raw, rawHash);
	}

	private BidNoticeApiException fail(BidNoticeApiException.Builder builder, Map<String, String> requestParams,
			Instant requestedAt, long startedNanos, String message, Throwable cause) {
		Duration elapsed = Duration.ofNanos(System.nanoTime() - startedNanos);
		builder.call(SERVICE_NOTICE_LIST_OPERATION, requestParams, requestedAt, requestedAt.plus(elapsed), elapsed);

		String safeMessage = masker.mask(message);
		// 예외 원인은 원본 대신 민감값을 가린 사본으로 넘긴다. 로그에는 예외 객체(스택트레이스)를 넘기지 않는다.
		BidNoticeApiException exception = new BidNoticeApiException(
				builder, safeMessage, cause == null ? null : masker.maskCauseChain(cause));

		log.warn("나라장터 용역 공고 조회 실패: operation={}, failureType={}, retryable={}, timeout={}, httpStatus={}, "
						+ "resultCode={}, elapsedMs={}",
				SERVICE_NOTICE_LIST_OPERATION, builder.failureType(), builder.isRetryable(), builder.isTimeout(),
				builder.httpStatusValue(), builder.resultCodeValue(), elapsed.toMillis());
		return exception;
	}

	static String decode(ResponseEntity<byte[]> response) {
		byte[] body = response.getBody();
		if (body == null) {
			return "";
		}
		MediaType contentType = response.getHeaders().getContentType();
		Charset charset = contentType != null && contentType.getCharset() != null
				? contentType.getCharset()
				: StandardCharsets.UTF_8;
		return new String(body, charset);
	}

	static String hash(String text) {
		try {
			MessageDigest digest = MessageDigest.getInstance(HASH_ALGORITHM);
			return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(HASH_ALGORITHM + " 알고리즘을 사용할 수 없습니다.", e);
		}
	}

	static String hashOrNull(String text) {
		return text == null || text.isEmpty() ? null : hash(text);
	}

	static String emptyToNull(String text) {
		return text == null || text.isEmpty() ? null : text;
	}

	static boolean hasCause(Throwable throwable, Class<? extends Throwable> type) {
		for (Throwable current = throwable; current != null; current = current.getCause()) {
			if (type.isInstance(current)) {
				return true;
			}
			if (current.getCause() == current) {
				break;
			}
		}
		return false;
	}
}

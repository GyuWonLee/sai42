package a509.sai42.integration.procurement.notice;

import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import a509.sai42.integration.procurement.notice.dto.LicenseLimitItem;
import a509.sai42.integration.procurement.notice.dto.NoticeConditionSearchRequest;
import a509.sai42.integration.procurement.notice.dto.ParticipableRegionItem;
import a509.sai42.integration.procurement.notice.dto.ServiceBaseAmountItem;

/**
 * 나라장터 입찰공고정보서비스의 용역 기초금액·면허제한·참가가능지역 조회 클라이언트.
 *
 * <p>근거: 공공데이터포털 15129394 참고문서 "조달청_OpenAPI참고자료_나라장터_입찰공고정보서비스_1.2"
 * 오퍼레이션 7({@code getBidPblancListInfoServcBsisAmount}), 15({@code getBidPblancListInfoLicenseLimit}),
 * 16({@code getBidPblancListInfoPrtcptPsblRgn})의 요청·응답 메시지 명세와 예제.</p>
 *
 * <ul>
 *   <li>응답은 XML로 받는다. {@code type}을 보내지 않으면 XML이고(문서: JSON은 {@code type=json}을 지정할 때),
 *       문서의 응답 예제가 모두 XML이다. 이 세 오퍼레이션의 JSON 구조는 문서·실호출로 확인하지 않았다.</li>
 *   <li>한 번의 HTTP 호출만 한다. 자동 재시도·페이지 순회·DB 저장·업종/지역 판정은 하지 않는다.</li>
 *   <li>서비스키는 요청 URI에만 넣고 결과·로그·예외에는 남기지 않는다({@link BidNoticeApiClient}와 같은 규칙).</li>
 *   <li>결과코드 {@code 00}이 아니면 실패다. 문서의 에러코드표(03 No Data 포함)는 재시도 가능 여부를 정하지 않아 모두 재시도 불가로 둔다.
 *       조건에 맞는 항목이 없을 때는 {@code 00}·{@code totalCount=0}으로 오는 것을 2026-10-30 실호출로 확인했다
 *       ({@code items}가 빈 요소이거나 아예 없음). 그래서 03을 정상 0건으로 바꾸지 않는다.</li>
 * </ul>
 */
@Component
public class NoticeConditionApiClient {

	public static final String SERVICE_BASE_AMOUNT_OPERATION = "getBidPblancListInfoServcBsisAmount";
	public static final String LICENSE_LIMIT_OPERATION = "getBidPblancListInfoLicenseLimit";
	public static final String PARTICIPABLE_REGION_OPERATION = "getBidPblancListInfoPrtcptPsblRgn";
	public static final String RESPONSE_FORMAT = "xml";

	private static final Logger log = LoggerFactory.getLogger(NoticeConditionApiClient.class);

	private static final String SUCCESS_RESULT_CODE = "00";
	private static final String INQRY_DIV_BY_PERIOD = "1";
	private static final String INQRY_DIV_BY_NOTICE = "2";

	private final RestClient restClient;
	private final BidNoticeApiProperties properties;
	private final SensitiveValueMasker masker;

	public NoticeConditionApiClient(@Qualifier("bidNoticeRestClient") RestClient restClient,
			BidNoticeApiProperties properties) {
		this.restClient = restClient;
		this.properties = properties;
		this.masker = new SensitiveValueMasker(properties.serviceKey());
	}

	/** 용역 기초금액조회. 공고번호 조회에는 차수 파라미터가 없으므로 {@code bidNtceOrd}를 넣으면 거절한다. */
	public NoticeConditionListResult<ServiceBaseAmountItem> fetchServiceBaseAmounts(
			NoticeConditionSearchRequest request) {
		return call(SERVICE_BASE_AMOUNT_OPERATION, request, false, ServiceBaseAmountItem::fromElements);
	}

	/** 면허제한정보조회. 공고번호 조회에는 차수가 필수다. */
	public NoticeConditionListResult<LicenseLimitItem> fetchLicenseLimits(NoticeConditionSearchRequest request) {
		return call(LICENSE_LIMIT_OPERATION, request, true, LicenseLimitItem::fromElements);
	}

	/** 참가가능지역정보조회. 공고번호 조회에는 차수가 필수다. */
	public NoticeConditionListResult<ParticipableRegionItem> fetchParticipableRegions(
			NoticeConditionSearchRequest request) {
		return call(PARTICIPABLE_REGION_OPERATION, request, true, ParticipableRegionItem::fromElements);
	}

	private <T> NoticeConditionListResult<T> call(String operation, NoticeConditionSearchRequest request,
			boolean orderParameter, Function<Map<String, String>, T> mapper) {
		if (request == null) {
			throw new IllegalArgumentException("조회 요청은 필수입니다.");
		}
		if (!properties.hasServiceKey()) {
			throw new IllegalStateException("나라장터 서비스키(integration.procurement.bid-notice.service-key)가 설정되지 않았습니다.");
		}
		Map<String, String> requestParams = requestParams(operation, request, orderParameter);
		Instant requestedAt = Instant.now();
		long startedNanos = System.nanoTime();

		ResponseEntity<byte[]> response;
		try {
			response = restClient.get()
					.uri(uriBuilder -> {
						// 경로에만 접미사(예: 02 버전)를 붙인다. 기록·해시에 쓰는 이름은 operation 그대로
						uriBuilder.path(properties.operationPath(operation)).queryParam("serviceKey", "{serviceKey}");
						requestParams.forEach(uriBuilder::queryParam);
						return uriBuilder.build(Map.of("serviceKey", properties.serviceKey()));
					})
					.retrieve()
					.toEntity(byte[].class);
		} catch (RestClientResponseException e) {
			int status = e.getStatusCode().value();
			String raw = masker.mask(e.getResponseBodyAsString(StandardCharsets.UTF_8));
			throw fail(operation, BidNoticeApiException.builder(BidNoticeApiFailureType.HTTP_ERROR)
							.retryable(BidNoticeApiClient.isRetryableHttpStatus(status))
							.httpStatus(status)
							.rawResponse(BidNoticeApiClient.emptyToNull(raw), BidNoticeApiClient.hashOrNull(raw)),
					requestParams, requestedAt, startedNanos, "HTTP 오류로 실패했습니다. httpStatus=" + status, e);
		} catch (ResourceAccessException e) {
			boolean timeout = BidNoticeApiClient.hasCause(e, SocketTimeoutException.class);
			throw fail(operation, BidNoticeApiException.builder(BidNoticeApiFailureType.TRANSPORT_ERROR)
							.retryable(true)
							.timeout(timeout),
					requestParams, requestedAt, startedNanos,
					timeout ? "요청이 시간 내에 완료되지 않았습니다." : "네트워크 오류가 발생했습니다.", e);
		} catch (RestClientException e) {
			throw fail(operation, BidNoticeApiException.builder(BidNoticeApiFailureType.TRANSPORT_ERROR),
					requestParams, requestedAt, startedNanos, "요청을 처리하지 못했습니다.", e);
		}

		int httpStatus = response.getStatusCode().value();
		String raw = masker.mask(BidNoticeApiClient.decode(response));
		String rawHash = BidNoticeApiClient.hash(raw);

		BidNoticeXmlEnvelope envelope;
		try {
			envelope = BidNoticeXmlEnvelope.parse(raw);
		} catch (BidNoticeXmlEnvelope.MalformedException e) {
			throw fail(operation, parsingError(httpStatus, raw, rawHash), requestParams, requestedAt, startedNanos,
					"응답을 확인된 XML 구조로 읽지 못했습니다: " + e.getMessage(), null);
		}
		if (envelope.resultCode == null) {
			throw fail(operation, parsingError(httpStatus, raw, rawHash), requestParams, requestedAt, startedNanos,
					"응답에 response.header.resultCode가 없습니다.", null);
		}
		String resultMessage = masker.mask(envelope.resultMsg);
		if (!SUCCESS_RESULT_CODE.equals(envelope.resultCode)) {
			throw fail(operation, BidNoticeApiException.builder(BidNoticeApiFailureType.PROVIDER_ERROR)
							.httpStatus(httpStatus)
							.result(envelope.resultCode, resultMessage)
							.rawResponse(raw, rawHash),
					requestParams, requestedAt, startedNanos, "결과코드 오류: resultCode=" + envelope.resultCode, null);
		}
		Long totalCount = parseCount(envelope.totalCount);
		if (totalCount == null) {
			throw fail(operation, parsingError(httpStatus, raw, rawHash).result(envelope.resultCode, resultMessage),
					requestParams, requestedAt, startedNanos, "응답의 response.body.totalCount가 없거나 숫자가 아닙니다.", null);
		}

		List<T> items = envelope.items.stream().map(mapper).toList();
		String inconsistency = findInconsistency(request, totalCount, items.size());
		if (inconsistency != null) {
			throw fail(operation, BidNoticeApiException.builder(BidNoticeApiFailureType.INCONSISTENT_RESPONSE)
							.httpStatus(httpStatus)
							.result(envelope.resultCode, resultMessage)
							.rawResponse(raw, rawHash),
					requestParams, requestedAt, startedNanos, "응답 내용이 맞지 않습니다: " + inconsistency, null);
		}

		Duration elapsed = Duration.ofNanos(System.nanoTime() - startedNanos);
		NoticeConditionListResult<T> result = new NoticeConditionListResult<>(
				BidNoticeApiClient.SERVICE_NAME, operation, requestParams,
				requestedAt, requestedAt.plus(elapsed), elapsed,
				httpStatus, envelope.resultCode, resultMessage,
				totalCount, request.pageNo(), request.numOfRows(),
				outcome(request, totalCount, items.size()), items, envelope.items,
				RESPONSE_FORMAT, raw, BidNoticeApiClient.HASH_ALGORITHM, rawHash);
		log.info("나라장터 공고 조건 조회 성공: operation={}, outcome={}, httpStatus={}, resultCode={}, totalCount={}, "
						+ "pageNo={}, numOfRows={}, returnedCount={}, elapsedMs={}",
				operation, result.outcome(), httpStatus, envelope.resultCode, totalCount,
				request.pageNo(), request.numOfRows(), result.returnedCount(), elapsed.toMillis());
		return result;
	}

	private static Map<String, String> requestParams(String operation, NoticeConditionSearchRequest request,
			boolean orderParameter) {
		Map<String, String> params = new LinkedHashMap<>();
		params.put("pageNo", String.valueOf(request.pageNo()));
		params.put("numOfRows", String.valueOf(request.numOfRows()));
		switch (request.inquiry()) {
			case NoticeConditionSearchRequest.ByPeriod period -> {
				params.put("inqryDiv", INQRY_DIV_BY_PERIOD);
				params.put("inqryBgnDt", BidNoticeApiClient.toProviderDateTime(period.from()));
				params.put("inqryEndDt", BidNoticeApiClient.toProviderDateTime(period.to()));
			}
			case NoticeConditionSearchRequest.ByNotice notice -> {
				if (orderParameter && notice.bidNtceOrd() == null) {
					throw new IllegalArgumentException(operation + " 공고번호 조회에는 입찰공고차수가 필요합니다.");
				}
				if (!orderParameter && notice.bidNtceOrd() != null) {
					throw new IllegalArgumentException(operation + " 공고번호 조회에는 입찰공고차수 파라미터가 없습니다.");
				}
				params.put("inqryDiv", INQRY_DIV_BY_NOTICE);
				params.put("bidNtceNo", notice.bidNtceNo());
				if (orderParameter) {
					params.put("bidNtceOrd", notice.bidNtceOrd());
				}
			}
		}
		return params;
	}

	/** {@link BidNoticeApiClient}와 같은 판정: 범위 안 페이지가 비었거나 건수가 맞지 않으면 정상 0건이 아니다. */
	private static String findInconsistency(NoticeConditionSearchRequest request, long totalCount, int returned) {
		if (totalCount < 0) {
			return "totalCount가 음수입니다. totalCount=" + totalCount;
		}
		if (totalCount == 0 && returned > 0) {
			return "totalCount가 0인데 items가 " + returned + "건 있습니다.";
		}
		if (returned > request.numOfRows()) {
			return "items가 요청한 numOfRows보다 많습니다. items=" + returned + ", numOfRows=" + request.numOfRows();
		}
		if (totalCount > 0 && returned == 0 && !isPageOutOfRange(request, totalCount)) {
			return "totalCount=" + totalCount + "인데 범위 안 페이지(pageNo=" + request.pageNo() + ")의 items가 비어 있습니다.";
		}
		return null;
	}

	private static ServiceNoticeListOutcome outcome(NoticeConditionSearchRequest request, long totalCount,
			int returned) {
		if (returned > 0) {
			return ServiceNoticeListOutcome.WITH_DATA;
		}
		return totalCount == 0 ? ServiceNoticeListOutcome.NO_MATCHING_NOTICES : ServiceNoticeListOutcome.PAGE_OUT_OF_RANGE;
	}

	private static boolean isPageOutOfRange(NoticeConditionSearchRequest request, long totalCount) {
		return (long) (request.pageNo() - 1) * request.numOfRows() >= totalCount;
	}

	private static Long parseCount(String value) {
		if (value == null || !value.matches("-?\\d{1,18}")) {
			return null;
		}
		return Long.parseLong(value);
	}

	private static BidNoticeApiException.Builder parsingError(int httpStatus, String raw, String rawHash) {
		return BidNoticeApiException.builder(BidNoticeApiFailureType.PARSING_ERROR)
				.httpStatus(httpStatus)
				.rawResponse(raw, rawHash);
	}

	private BidNoticeApiException fail(String operation, BidNoticeApiException.Builder builder,
			Map<String, String> requestParams, Instant requestedAt, long startedNanos, String message,
			Throwable cause) {
		Duration elapsed = Duration.ofNanos(System.nanoTime() - startedNanos);
		builder.call(operation, requestParams, requestedAt, requestedAt.plus(elapsed), elapsed);
		String safeMessage = masker.mask("나라장터 " + operation + " 조회: " + message);
		BidNoticeApiException exception = new BidNoticeApiException(
				builder, safeMessage, cause == null ? null : masker.maskCauseChain(cause));
		log.warn("나라장터 공고 조건 조회 실패: operation={}, failureType={}, retryable={}, timeout={}, httpStatus={}, "
						+ "resultCode={}, elapsedMs={}",
				operation, builder.failureType(), builder.isRetryable(), builder.isTimeout(),
				builder.httpStatusValue(), builder.resultCodeValue(), elapsed.toMillis());
		return exception;
	}
}

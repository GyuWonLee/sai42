package a509.sai42.integration.procurement.notice;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.Consumer;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.ResponseActions;
import org.springframework.web.client.RestClient;

import a509.sai42.integration.procurement.notice.dto.ServiceNoticeItem;
import a509.sai42.integration.procurement.notice.dto.ServiceNoticeSearchRequest;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * 실제 네트워크 없이 MockRestServiceServer로 BidNoticeApiClient의 매핑·결과 구분·오류 처리·민감값 처리를 검증한다.
 * Spring ApplicationContext와 DB를 띄우지 않는다.
 */
class BidNoticeApiClientTest {

	private static final String BASE_URL = "https://apis.data.go.kr/1230000/ad/BidPublicInfoService";
	// URL 인코딩이 필요한 문자를 섞어 인코딩·마스킹을 함께 검증한다.
	private static final String SERVICE_KEY = "Test+Key/Value=99%";
	private static final String ENCODED_SERVICE_KEY = "Test%2BKey%2FValue%3D99%25";

	// 2026-10-26 00:00 ~ 11:14:59 (Asia/Seoul)
	private static final Instant FROM = Instant.parse("2026-10-25T15:00:00Z");
	private static final Instant TO = Instant.parse("2026-10-26T02:14:59Z");

	private MockRestServiceServer server;
	private BidNoticeApiClient client;
	private ListAppender<ILoggingEvent> logAppender;

	@BeforeEach
	void setUp() {
		client = clientWithKey(SERVICE_KEY);

		logAppender = new ListAppender<>();
		logAppender.start();
		clientLogger().addAppender(logAppender);
	}

	@AfterEach
	void tearDown() {
		clientLogger().detachAppender(logAppender);
	}

	@Test
	void 운영계정_02_버전은_URL_경로의_오퍼레이션명에만_접미사를_붙인다() throws IOException {
		BidNoticeApiProperties properties = new BidNoticeApiProperties(
				BASE_URL + "02", SERVICE_KEY, Duration.ofSeconds(3), Duration.ofSeconds(10), "02");
		RestClient.Builder builder = BidNoticeApiClientConfig.restClientBuilder(properties);
		MockRestServiceServer v2 = MockRestServiceServer.bindTo(builder).build();
		BidNoticeApiClient v2Client = new BidNoticeApiClient(builder.build(), properties);
		v2.expect(requestTo(Matchers.startsWith(BASE_URL + "02/getBidPblancListInfoServc02?")))
				.andRespond(withSuccess(sample("service-notice-list-empty.json"), MediaType.APPLICATION_JSON));

		v2Client.fetchServiceNotices(request(1, 5));

		v2.verify();
		// 기록·해시에 쓰는 이름은 그대로
		assertThat(BidNoticeApiClient.SERVICE_NOTICE_LIST_OPERATION).isEqualTo("getBidPblancListInfoServc");
		assertThat(properties.operationPath(BidNoticeApiClient.SERVICE_NOTICE_LIST_OPERATION))
				.isEqualTo("/getBidPblancListInfoServc02");
		// 접미사는 영문·숫자만, 기존 생성자는 접미사 없음
		assertThat(new BidNoticeApiProperties(BASE_URL, null, Duration.ofSeconds(3), Duration.ofSeconds(10)).operationSuffix())
				.isEmpty();
		assertThatThrownBy(() -> new BidNoticeApiProperties(BASE_URL, null, Duration.ofSeconds(3), Duration.ofSeconds(10), "/x"))
				.isInstanceOf(IllegalArgumentException.class);
	}

	private BidNoticeApiClient clientWithKey(String serviceKey) {
		BidNoticeApiProperties properties = new BidNoticeApiProperties(
				BASE_URL, serviceKey, Duration.ofSeconds(3), Duration.ofSeconds(10));
		RestClient.Builder builder = BidNoticeApiClientConfig.restClientBuilder(properties);
		server = MockRestServiceServer.bindTo(builder).build();
		return new BidNoticeApiClient(builder.build(), properties);
	}

	private static Logger clientLogger() {
		return (Logger) LoggerFactory.getLogger(BidNoticeApiClient.class);
	}

	private static ServiceNoticeSearchRequest request(int pageNo, int numOfRows) {
		return new ServiceNoticeSearchRequest(pageNo, numOfRows, FROM, TO);
	}

	private ResponseActions expectCall() {
		return server.expect(requestTo(Matchers.containsString("/getBidPblancListInfoServc")))
				.andExpect(method(HttpMethod.GET));
	}

	private static String sample(String fileName) throws IOException {
		try (InputStream in = new ClassPathResource("procurement/notice/" + fileName).getInputStream()) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	private static String body(long totalCount, int numOfRows, int pageNo, String itemsJson) {
		return """
				{"response":{"header":{"resultCode":"00","resultMsg":"정상"},\
				"body":{%s"numOfRows":%d,"pageNo":%d,"totalCount":%d}}}"""
				.formatted(itemsJson == null ? "" : "\"items\":" + itemsJson + ",", numOfRows, pageNo, totalCount);
	}

	private BidNoticeApiException failure(ServiceNoticeSearchRequest request) {
		Throwable thrown = catchThrowable(() -> client.fetchServiceNotices(request));
		assertThat(thrown).isInstanceOf(BidNoticeApiException.class);
		return (BidNoticeApiException) thrown;
	}

	@Nested
	class 정상_응답 {

		@Test
		void 여러건_응답의_핵심_필드를_매핑하고_빈_문자열을_보존한다() throws IOException {
			String json = sample("service-notice-list-multiple.json");
			expectCall().andRespond(withSuccess(json, MediaType.APPLICATION_JSON));

			ServiceNoticeListResult result = client.fetchServiceNotices(request(1, 2));

			assertThat(result.outcome()).isEqualTo(ServiceNoticeListOutcome.WITH_DATA);
			assertThat(result.httpStatus()).isEqualTo(200);
			assertThat(result.resultCode()).isEqualTo("00");
			assertThat(result.resultMessage()).isEqualTo("정상");
			assertThat(result.totalCount()).isEqualTo(203);
			assertThat(result.returnedCount()).isEqualTo(2);

			ServiceNoticeItem first = result.items().get(0);
			assertThat(first.bidNtceNo()).isEqualTo("R26BK01779921");
			assertThat(first.bidNtceOrd()).isEqualTo("000");
			assertThat(first.ntceKindNm()).isEqualTo("등록공고");
			assertThat(first.bidNtceNm()).isEqualTo("2027 개인정보보호위원회 종합 홍보 사업");
			assertThat(first.ntceInsttNm()).isEqualTo("조달청 서울지방조달청");
			assertThat(first.dminsttNm()).isEqualTo("개인정보보호위원회");
			assertThat(first.cntrctCnclsMthdNm()).isEqualTo("제한경쟁");
			assertThat(first.bidNtceDt()).isEqualTo("2026-10-26 08:56:32");
			assertThat(first.bidClseDt()).isEqualTo("2026-11-10 10:00:00");
			assertThat(first.opengDt()).isEqualTo("2026-11-10 11:00:00");
			assertThat(first.presmptPrce()).isEqualTo("181818182");
			assertThat(first.asignBdgtAmt()).isEqualTo("201830000");
			assertThat(first.untyNtceNo()).isEqualTo("R26BM01000001");
			assertThat(first.srvceDivNm()).isEqualTo("일반용역");
			assertThat(first.cmmnSpldmdMethdNm()).isEqualTo("(없음)공동수급불허");
			assertThat(first.ntceSpecFileNm1()).isEqualTo("입찰공고서(개인정보보호위원회)_국가_중소우선_수평_9999.hwpx");
			// 실응답처럼 값이 없는 필드는 null이 아니라 빈 문자열로 보존한다
			assertThat(first.ntceSpecDocUrl2()).isEmpty();
			assertThat(first.chgDt()).isEmpty();
			// 응답에 키가 없는 필드는 null
			assertThat(first.cmmnSpldmdCnum()).isNull();

			ServiceNoticeItem second = result.items().get(1);
			assertThat(second.bidNtceNo()).isEqualTo("R26BK01789810");
			assertThat(second.bidClseDt()).isEmpty();
			assertThat(second.bidBeginDt()).isEmpty();
			// 원문 공백도 그대로 둔다
			assertThat(second.bidNtceNm()).isEqualTo("2026년도 수산물 외식업 경영실태 조사사업 ");
		}

		@Test
		void 원문과_해시와_호출_메타데이터를_결과에_담는다() throws IOException {
			String json = sample("service-notice-list-multiple.json");
			expectCall().andRespond(withSuccess(json, MediaType.APPLICATION_JSON));

			ServiceNoticeListResult result = client.fetchServiceNotices(request(1, 2));

			assertThat(result.rawResponse()).isEqualTo(json);
			assertThat(result.rawResponseHashAlgorithm()).isEqualTo("SHA-256");
			assertThat(result.rawResponseHash()).isEqualTo(BidNoticeApiClient.hash(json)).hasSize(64);
			assertThat(result.serviceName()).isEqualTo("BidPublicInfoService");
			assertThat(result.operationName()).isEqualTo("getBidPblancListInfoServc");
			assertThat(result.responseFormat()).isEqualTo("json");
			assertThat(result.requestedAt()).isNotNull();
			assertThat(result.completedAt()).isAfterOrEqualTo(result.requestedAt());
			assertThat(result.elapsed().isNegative()).isFalse();
		}

		@Test
		void 정상_1건도_원소_1개짜리_배열로_매핑한다() throws IOException {
			expectCall().andRespond(withSuccess(sample("service-notice-list-single.json"), MediaType.APPLICATION_JSON));

			ServiceNoticeListResult result = client.fetchServiceNotices(request(1, 1));

			assertThat(result.outcome()).isEqualTo(ServiceNoticeListOutcome.WITH_DATA);
			assertThat(result.items()).singleElement()
					.satisfies(item -> {
						assertThat(item.bidNtceNo()).isEqualTo("R26BK01789810");
						assertThat(item.bidNtceOrd()).isEqualTo("000");
						assertThat(item.bidClseDt()).isEmpty();
					});
		}

		@Test
		void totalCount가_0이고_items가_빈_배열이면_조건에_맞는_공고_없음이다() throws IOException {
			expectCall().andRespond(withSuccess(sample("service-notice-list-empty.json"), MediaType.APPLICATION_JSON));

			ServiceNoticeListResult result = client.fetchServiceNotices(request(1, 5));

			assertThat(result.outcome()).isEqualTo(ServiceNoticeListOutcome.NO_MATCHING_NOTICES);
			assertThat(result.outcome().isEmpty()).isTrue();
			assertThat(result.totalCount()).isZero();
			assertThat(result.items()).isEmpty();
		}

		@Test
		void totalCount가_0이고_items_키가_없어도_조건에_맞는_공고_없음이다() {
			expectCall().andRespond(withSuccess(body(0, 5, 1, null), MediaType.APPLICATION_JSON));

			ServiceNoticeListResult result = client.fetchServiceNotices(request(1, 5));

			assertThat(result.outcome()).isEqualTo(ServiceNoticeListOutcome.NO_MATCHING_NOTICES);
			assertThat(result.items()).isEmpty();
		}

		@Test
		void 요청_페이지가_전체_범위를_벗어난_빈_페이지는_범위_밖_페이지로_구분한다() {
			// totalCount=10, numOfRows=5 → 1~2페이지만 존재
			expectCall().andRespond(withSuccess(body(10, 5, 3, "[]"), MediaType.APPLICATION_JSON));

			ServiceNoticeListResult result = client.fetchServiceNotices(request(3, 5));

			assertThat(result.outcome()).isEqualTo(ServiceNoticeListOutcome.PAGE_OUT_OF_RANGE);
			assertThat(result.outcome().isEmpty()).isTrue();
			assertThat(result.totalCount()).isEqualTo(10);
		}

		@Test
		void 마지막_페이지의_일부_건수는_정상이다() throws IOException {
			String item = "{\"bidNtceNo\":\"R26BK00000001\",\"bidNtceOrd\":\"000\"}";
			expectCall().andRespond(withSuccess(body(6, 5, 2, "[" + item + "]"), MediaType.APPLICATION_JSON));

			ServiceNoticeListResult result = client.fetchServiceNotices(request(2, 5));

			assertThat(result.outcome()).isEqualTo(ServiceNoticeListOutcome.WITH_DATA);
			assertThat(result.returnedCount()).isEqualTo(1);
		}
	}

	@Nested
	class 요청 {

		@Test
		void 조회_파라미터를_한국시간_분단위로_보내고_서비스키는_엄격하게_인코딩한다() throws IOException {
			expectCall()
					.andExpect(req -> {
						String query = req.getURI().getRawQuery();
						assertThat(query).contains("serviceKey=" + ENCODED_SERVICE_KEY);
						assertThat(query).contains("pageNo=1", "numOfRows=5", "type=json", "inqryDiv=1",
								"inqryBgnDt=202610260000", "inqryEndDt=202610261114");
					})
					.andRespond(withSuccess(sample("service-notice-list-empty.json"), MediaType.APPLICATION_JSON));

			ServiceNoticeListResult result = client.fetchServiceNotices(request(1, 5));

			server.verify();
			assertThat(result.requestParams())
					.containsEntry("inqryBgnDt", "202610260000")
					.containsEntry("inqryEndDt", "202610261114")
					.containsEntry("inqryDiv", "1")
					.doesNotContainKey("serviceKey")
					.doesNotContainKey("ServiceKey");
			assertThat(result.requestParams().values()).noneMatch(v -> v.contains(SERVICE_KEY));
		}

		@Test
		void 서비스키가_없으면_호출하지_않고_실패한다() {
			BidNoticeApiClient noKeyClient = clientWithKey("");

			assertThatThrownBy(() -> noKeyClient.fetchServiceNotices(request(1, 5)))
					.isInstanceOf(IllegalStateException.class)
					.hasMessageContaining("서비스키");
			server.verify();
		}

		@Test
		void 요청이_null이면_실패한다() {
			assertThatThrownBy(() -> client.fetchServiceNotices(null))
					.isInstanceOf(IllegalArgumentException.class);
		}
	}

	@Nested
	class 비정상_응답 {

		@Test
		void totalCount가_양수인데_범위_안_페이지의_items가_비어_있으면_정상_0건이_아니다() {
			expectCall().andRespond(withSuccess(body(203, 5, 1, "[]"), MediaType.APPLICATION_JSON));

			BidNoticeApiException e = failure(request(1, 5));

			assertThat(e.failureType()).isEqualTo(BidNoticeApiFailureType.INCONSISTENT_RESPONSE);
			assertThat(e.retryable()).isFalse();
			assertThat(e.resultCode()).isEqualTo("00");
			assertThat(e.rawResponse()).contains("\"totalCount\":203");
			assertThat(e.rawResponseHash()).hasSize(64);
		}

		@Test
		void totalCount가_양수인데_items_키가_없어도_정상_0건이_아니다() {
			expectCall().andRespond(withSuccess(body(203, 5, 1, null), MediaType.APPLICATION_JSON));

			assertThat(failure(request(1, 5)).failureType()).isEqualTo(BidNoticeApiFailureType.INCONSISTENT_RESPONSE);
		}

		@Test
		void totalCount가_0인데_items가_있으면_비정상이다() {
			expectCall().andRespond(withSuccess(body(0, 5, 1, "[{\"bidNtceNo\":\"R26BK00000001\"}]"),
					MediaType.APPLICATION_JSON));

			assertThat(failure(request(1, 5)).failureType()).isEqualTo(BidNoticeApiFailureType.INCONSISTENT_RESPONSE);
		}

		@Test
		void items가_요청_건수보다_많으면_비정상이다() {
			String item = "{\"bidNtceNo\":\"R26BK00000001\"}";
			expectCall().andRespond(withSuccess(body(10, 1, 1, "[" + item + "," + item + "]"),
					MediaType.APPLICATION_JSON));

			assertThat(failure(request(1, 1)).failureType()).isEqualTo(BidNoticeApiFailureType.INCONSISTENT_RESPONSE);
		}

		@Test
		void items가_배열이_아닌_단일_객체면_파싱_오류다() {
			expectCall().andRespond(withSuccess(body(1, 5, 1, "{\"bidNtceNo\":\"R26BK00000001\"}"),
					MediaType.APPLICATION_JSON));

			BidNoticeApiException e = failure(request(1, 5));

			assertThat(e.failureType()).isEqualTo(BidNoticeApiFailureType.PARSING_ERROR);
			assertThat(e.retryable()).isFalse();
		}

		@Test
		void XML형_items_item_래퍼는_빈_공고로_매핑하지_않고_파싱_오류다() {
			expectCall().andRespond(withSuccess(body(1, 5, 1, "{\"item\":[{\"bidNtceNo\":\"R26BK00000001\"}]}"),
					MediaType.APPLICATION_JSON));

			assertThat(failure(request(1, 5)).failureType()).isEqualTo(BidNoticeApiFailureType.PARSING_ERROR);
		}

		@Test
		void response_래퍼가_없으면_파싱_오류다() {
			expectCall().andRespond(withSuccess("{\"someOtherRootKey\":\"value\"}", MediaType.APPLICATION_JSON));

			assertThat(failure(request(1, 5)).failureType()).isEqualTo(BidNoticeApiFailureType.PARSING_ERROR);
		}

		@Test
		void body_totalCount가_없으면_파싱_오류다() {
			expectCall().andRespond(withSuccess(
					"{\"response\":{\"header\":{\"resultCode\":\"00\",\"resultMsg\":\"정상\"},\"body\":{\"items\":[]}}}",
					MediaType.APPLICATION_JSON));

			BidNoticeApiException e = failure(request(1, 5));

			assertThat(e.failureType()).isEqualTo(BidNoticeApiFailureType.PARSING_ERROR);
			assertThat(e.resultCode()).isEqualTo("00");
		}

		@Test
		void JSON이_깨졌으면_파싱_오류다() {
			expectCall().andRespond(withSuccess("{ not-valid-json ", MediaType.APPLICATION_JSON));

			BidNoticeApiException e = failure(request(1, 5));

			assertThat(e.failureType()).isEqualTo(BidNoticeApiFailureType.PARSING_ERROR);
			assertThat(e.httpStatus()).isEqualTo(200);
			assertThat(e.rawResponse()).isEqualTo("{ not-valid-json ");
		}

		@Test
		void 정상_HTTP_상태로_XML이_오면_파싱_오류다() {
			expectCall().andRespond(withSuccess("<OpenAPI_ServiceResponse><cmmMsgHeader/></OpenAPI_ServiceResponse>",
					MediaType.TEXT_XML));

			assertThat(failure(request(1, 5)).failureType()).isEqualTo(BidNoticeApiFailureType.PARSING_ERROR);
		}

		@Test
		void 본문이_비어_있으면_파싱_오류다() {
			expectCall().andRespond(withSuccess("", MediaType.APPLICATION_JSON));

			assertThat(failure(request(1, 5)).failureType()).isEqualTo(BidNoticeApiFailureType.PARSING_ERROR);
		}
	}

	@Nested
	class 호출_실패 {

		@Test
		void 결과코드가_00이_아니면_제공기관_오류이고_재시도_불가다() {
			expectCall().andRespond(withSuccess(
					"{\"response\":{\"header\":{\"resultCode\":\"30\",\"resultMsg\":\"SERVICE_KEY_IS_NOT_REGISTERED_ERROR\"},"
							+ "\"body\":{\"items\":[],\"numOfRows\":0,\"pageNo\":1,\"totalCount\":0}}}",
					MediaType.APPLICATION_JSON));

			BidNoticeApiException e = failure(request(1, 5));

			assertThat(e.failureType()).isEqualTo(BidNoticeApiFailureType.PROVIDER_ERROR);
			assertThat(e.retryable()).isFalse();
			assertThat(e.resultCode()).isEqualTo("30");
			assertThat(e.resultMessage()).isEqualTo("SERVICE_KEY_IS_NOT_REGISTERED_ERROR");
			assertThat(e.httpStatus()).isEqualTo(200);
			assertThat(e.getMessage()).contains("resultCode=30");
		}

		@ParameterizedTest(name = "HTTP {0} → retryable={1}")
		@CsvSource({"500, true", "502, true", "503, true", "429, true", "408, true", "400, false", "401, false",
				"404, false"})
		void HTTP_오류는_상태코드에_따라_재시도_가능_여부를_구분한다(int status, boolean retryable) {
			expectCall().andRespond(withStatus(HttpStatus.valueOf(status)));

			BidNoticeApiException e = failure(request(1, 5));

			assertThat(e.failureType()).isEqualTo(BidNoticeApiFailureType.HTTP_ERROR);
			assertThat(e.httpStatus()).isEqualTo(status);
			assertThat(e.retryable()).isEqualTo(retryable);
		}

		@Test
		void 타임아웃은_전송_오류이고_재시도_가능하다() {
			expectCall().andRespond(req -> {
				throw new SocketTimeoutException("Read timed out");
			});

			BidNoticeApiException e = failure(request(1, 5));

			assertThat(e.failureType()).isEqualTo(BidNoticeApiFailureType.TRANSPORT_ERROR);
			assertThat(e.timeout()).isTrue();
			assertThat(e.retryable()).isTrue();
			assertThat(e.httpStatus()).isNull();
			assertThat(e.rawResponse()).isNull();
		}

		@Test
		void 타임아웃이_아닌_연결_실패는_타임아웃으로_표시하지_않는다() {
			expectCall().andRespond(req -> {
				throw new ConnectException("Connection refused");
			});

			BidNoticeApiException e = failure(request(1, 5));

			assertThat(e.failureType()).isEqualTo(BidNoticeApiFailureType.TRANSPORT_ERROR);
			assertThat(e.timeout()).isFalse();
			assertThat(e.retryable()).isTrue();
		}

		@Test
		void 실패에도_서비스키를_뺀_요청_파라미터와_소요시간을_담는다() {
			expectCall().andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

			BidNoticeApiException e = failure(request(1, 5));

			assertThat(e.operationName()).isEqualTo("getBidPblancListInfoServc");
			assertThat(e.requestParams()).containsEntry("inqryBgnDt", "202610260000").doesNotContainKey("serviceKey");
			assertThat(e.requestedAt()).isNotNull();
			assertThat(e.elapsed().isNegative()).isFalse();
		}
	}

	@Nested
	class 민감값_노출_방지 {

		private void assertNoSecret(String text) {
			assertThat(text).doesNotContain(SERVICE_KEY).doesNotContain(ENCODED_SERVICE_KEY);
		}

		private static String stackTrace(Throwable throwable) {
			StringWriter writer = new StringWriter();
			throwable.printStackTrace(new PrintWriter(writer));
			return writer.toString();
		}

		private void assertExceptionHasNoSecret(Consumer<ResponseActions> responder) {
			responder.accept(expectCall());

			BidNoticeApiException e = failure(request(1, 5));

			assertNoSecret(e.getMessage());
			assertNoSecret(String.valueOf(e.resultMessage()));
			assertNoSecret(String.valueOf(e.rawResponse()));
			assertNoSecret(e.requestParams().toString());
			assertNoSecret(stackTrace(e));
			for (Throwable cause = e.getCause(); cause != null; cause = cause.getCause()) {
				assertThat(cause).isInstanceOf(SensitiveValueMasker.MaskedCause.class);
				assertNoSecret(String.valueOf(cause.getMessage()));
			}
			logAppender.list.forEach(event -> assertNoSecret(event.getFormattedMessage()));
			server.reset();
		}

		@Test
		void 예외_원인_메시지에_키가_담긴_요청_URI가_있어도_가린다() {
			// Spring이 URL의 쿼리스트링을 빼 주는 동작에 의존하지 않는지 확인하기 위해 원인 메시지에 전체 URI를 넣는다.
			assertExceptionHasNoSecret(actions -> actions.andRespond(req -> {
				throw new ConnectException("Connection refused: " + req.getURI());
			}));
		}

		@Test
		void 원인_체인_깊은_곳의_키도_가린다() {
			assertExceptionHasNoSecret(actions -> actions.andRespond(req -> {
				throw new SocketTimeoutException("timed out") {
					@Override
					public synchronized Throwable getCause() {
						return new IllegalStateException("inner serviceKey=" + SERVICE_KEY + "&pageNo=1");
					}
				};
			}));
		}

		@Test
		void HTTP_오류_본문에_키가_되돌아와도_원문에서_가린다() {
			assertExceptionHasNoSecret(actions -> actions.andRespond(
					withStatus(HttpStatus.BAD_REQUEST).body("invalid serviceKey=" + SERVICE_KEY)));
		}

		@Test
		void 제공기관_오류_메시지와_원문에_키가_있어도_가린다() {
			assertExceptionHasNoSecret(actions -> actions.andRespond(withSuccess(
					"{\"response\":{\"header\":{\"resultCode\":\"30\",\"resultMsg\":\"bad key " + SERVICE_KEY + "\"}}}",
					MediaType.APPLICATION_JSON)));
		}

		@Test
		void 파싱_오류의_원인_메시지에_키가_있어도_가린다() {
			assertExceptionHasNoSecret(actions -> actions.andRespond(withSuccess(
					"{ broken " + ENCODED_SERVICE_KEY, MediaType.APPLICATION_JSON)));
		}

		@Test
		void 로그에는_원문과_공고_목록과_키를_남기지_않는다() throws IOException {
			String json = sample("service-notice-list-multiple.json");
			expectCall().andRespond(withSuccess(json, MediaType.APPLICATION_JSON));

			ServiceNoticeListResult result = client.fetchServiceNotices(request(1, 2));

			List<String> messages = logAppender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
			assertThat(messages).isNotEmpty();
			assertThat(messages).allSatisfy(message -> {
				assertNoSecret(message);
				assertThat(message).doesNotContain("someUnmappedFutureField", "R26BK01779921", "개인정보보호위원회");
			});
			assertThat(result.toString()).doesNotContain("someUnmappedFutureField", "R26BK01779921");
			assertThat(logAppender.list).allSatisfy(event -> assertThat(event.getThrowableProxy()).isNull());
		}

		@Test
		void 설정_객체의_toString은_키를_가린다() {
			BidNoticeApiProperties properties = new BidNoticeApiProperties(
					BASE_URL, SERVICE_KEY, Duration.ofSeconds(3), Duration.ofSeconds(10));

			assertNoSecret(properties.toString());
			assertThat(properties.toString()).contains("serviceKey=****");
		}
	}
}

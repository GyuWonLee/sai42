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
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.ResponseActions;
import org.springframework.web.client.RestClient;

import a509.sai42.integration.procurement.notice.dto.LicenseLimitItem;
import a509.sai42.integration.procurement.notice.dto.NoticeConditionSearchRequest;
import a509.sai42.integration.procurement.notice.dto.NoticeConditionSearchRequest.ByNotice;
import a509.sai42.integration.procurement.notice.dto.NoticeConditionSearchRequest.ByPeriod;
import a509.sai42.integration.procurement.notice.dto.ParticipableRegionItem;
import a509.sai42.integration.procurement.notice.dto.ServiceBaseAmountItem;
import a509.sai42.notice.collection.input.LookupApplicability;
import a509.sai42.notice.collection.input.LookupCallRecord;
import a509.sai42.notice.collection.input.LookupInputJudgment;
import a509.sai42.notice.collection.input.LookupInputJudgment.State;
import a509.sai42.notice.collection.input.NoticeLookupInput;
import a509.sai42.notice.collection.input.NoticeLookupInputJudge;
import tools.jackson.databind.json.JsonMapper;

/**
 * 공식 참고자료 1.2(오퍼레이션 7·15·16)의 응답 예제를 고정 자료로 써서 NoticeConditionApiClient의 요청 파라미터·매핑·결과 구분·오류
 * 처리를 검증한다. 실제 네트워크·Spring 컨텍스트·DB 없이 MockRestServiceServer만 쓴다.
 */
class NoticeConditionApiClientTest {

	private static final String BASE_URL = "https://apis.data.go.kr/1230000/ad/BidPublicInfoService";
	private static final String SERVICE_KEY = "Test+Key/Value=99%";
	private static final String ENCODED_SERVICE_KEY = "Test%2BKey%2FValue%3D99%25";
	private static final MediaType XML = MediaType.parseMediaType("application/xml;charset=UTF-8");

	private MockRestServiceServer server;
	private NoticeConditionApiClient client;

	@BeforeEach
	void setUp() {
		client = clientWithKey(SERVICE_KEY);
	}

	@Test
	void 운영계정_02_버전은_URL_경로에만_접미사를_붙이고_기록하는_오퍼레이션명은_그대로다() throws IOException {
		BidNoticeApiProperties properties = new BidNoticeApiProperties(
				BASE_URL + "02", SERVICE_KEY, Duration.ofSeconds(3), Duration.ofSeconds(10), "02");
		RestClient.Builder builder = BidNoticeApiClientConfig.restClientBuilder(properties);
		MockRestServiceServer v2 = MockRestServiceServer.bindTo(builder).build();
		NoticeConditionApiClient v2Client = new NoticeConditionApiClient(builder.build(), properties);
		v2.expect(requestTo(Matchers.startsWith(BASE_URL + "02/" + NoticeConditionApiClient.LICENSE_LIMIT_OPERATION + "02?")))
				.andRespond(withSuccess(sample("license-limit-official-example.xml"), XML));

		var result = v2Client.fetchLicenseLimits(byNotice("R25BK00934251", "000"));

		v2.verify();
		assertThat(result.operationName()).isEqualTo(NoticeConditionApiClient.LICENSE_LIMIT_OPERATION);
	}

	private NoticeConditionApiClient clientWithKey(String serviceKey) {
		BidNoticeApiProperties properties = new BidNoticeApiProperties(
				BASE_URL, serviceKey, Duration.ofSeconds(3), Duration.ofSeconds(10));
		RestClient.Builder builder = BidNoticeApiClientConfig.restClientBuilder(properties);
		server = MockRestServiceServer.bindTo(builder).build();
		return new NoticeConditionApiClient(builder.build(), properties);
	}

	@Test
	void 기초금액_공식_예제의_필드를_원천_문자열_그대로_매핑한다() throws IOException {
		expect(NoticeConditionApiClient.SERVICE_BASE_AMOUNT_OPERATION)
				.andRespond(withSuccess(sample("service-base-amount-official-example.xml"), XML));

		var result = client.fetchServiceBaseAmounts(byNotice("R25BK01057292", null));

		server.verify();
		assertThat(result.outcome()).isEqualTo(ServiceNoticeListOutcome.WITH_DATA);
		assertThat(result.totalCount()).isEqualTo(1);
		ServiceBaseAmountItem item = result.items().getFirst();
		assertThat(item.bidNtceNo()).isEqualTo("R25BK01057292");
		assertThat(item.bidNtceOrd()).isEqualTo("000");
		assertThat(item.bidClsfcNo()).isEqualTo("0");
		assertThat(item.bssamt()).isEqualTo("109352720");
		assertThat(item.bssamtOpenDt()).isEqualTo("2025-09-23 09:41:50");
		assertThat(item.rsrvtnPrceRngBgnRate()).isEqualTo("-3");
		assertThat(item.rsrvtnPrceRngEndRate()).isEqualTo("+3");
		assertThat(item.dfcltydgrCfcnt()).isEmpty();
		assertThat(item.rmrk1()).isEmpty();
		assertThat(item.inptDt()).isEqualTo("2025-09-23 09:41:50");
		assertThat(result.responseFormat()).isEqualTo("xml");
		assertThat(result.rawResponseHash()).hasSize(64);
	}

	@Test
	void 면허제한_공식_예제_2건을_그룹번호와_목록_문자열을_쪼개지_않고_매핑한다() throws IOException {
		expect(NoticeConditionApiClient.LICENSE_LIMIT_OPERATION)
				.andRespond(withSuccess(sample("license-limit-official-example.xml"), XML));

		var result = client.fetchLicenseLimits(byNotice("R25BK00934251", "000"));

		assertThat(result.items()).extracting(LicenseLimitItem::lmtGrpNo).containsExactly("2", "1");
		LicenseLimitItem second = result.items().get(1);
		assertThat(second.lcnsLmtNm()).isEqualTo("액화석유가스판매사업/4617");
		assertThat(second.permsnIndstrytyList()).isEqualTo("[액화석유가스충전사업/4615]");
		assertThat(second.indstrytyMfrcFldList()).isEmpty();
		assertThat(second.rgstDt()).isEqualTo("2025-07-01 08:33:52");
		assertThat(second.bsnsDivNm()).isEqualTo("물품");
		assertThat(result.items().getFirst().permsnIndstrytyList()).isEmpty();
	}

	@Test
	void 참가가능지역_공식_예제를_매핑한다() throws IOException {
		expect(NoticeConditionApiClient.PARTICIPABLE_REGION_OPERATION)
				.andRespond(withSuccess(sample("participable-region-official-example.xml"), XML));

		var result = client.fetchParticipableRegions(byNotice("R25BK00932003", "000"));

		ParticipableRegionItem item = result.items().getFirst();
		assertThat(item.lmtSno()).isEqualTo("1");
		assertThat(item.prtcptPsblRgnNm()).isEqualTo("광주광역시");
		assertThat(item.bsnsDivNm()).isEqualTo("공사");
	}

	// 아래 세 응답은 2026-10-30 읽기 전용 실호출(공고 R26BK01779921, 각 1회)에서 받은 원문이다(서비스키 없음).
	@Test
	void 실호출_빈_결과는_결과코드_00과_totalCount_0이고_items가_빈_요소이거나_없어도_정상_0건이다() throws IOException {
		expect(NoticeConditionApiClient.SERVICE_BASE_AMOUNT_OPERATION)
				.andRespond(withSuccess(sample("service-base-amount-live-empty-items-element.xml"), XML));
		var baseAmount = client.fetchServiceBaseAmounts(byNotice("R26BK01779921", null));
		assertThat(baseAmount.outcome()).isEqualTo(ServiceNoticeListOutcome.NO_MATCHING_NOTICES);
		assertThat(baseAmount.items()).isEmpty();

		server.reset();
		expect(NoticeConditionApiClient.PARTICIPABLE_REGION_OPERATION)
				.andRespond(withSuccess(sample("participable-region-live-no-items-element.xml"), XML));
		var region = client.fetchParticipableRegions(byNotice("R26BK01779921", "000"));
		assertThat(region.outcome()).isEqualTo(ServiceNoticeListOutcome.NO_MATCHING_NOTICES);
		assertThat(region.resultCode()).isEqualTo("00");
	}

	@Test
	void 실호출_면허제한_응답을_공식_명세_필드로_매핑한다() throws IOException {
		expect(NoticeConditionApiClient.LICENSE_LIMIT_OPERATION)
				.andRespond(withSuccess(sample("license-limit-live-single.xml"), XML));

		var result = client.fetchLicenseLimits(byNotice("R26BK01779921", "000"));

		LicenseLimitItem item = result.items().getFirst();
		assertThat(item.lcnsLmtNm()).isEqualTo("기타자유업종/9999");
		assertThat(item.lmtGrpNo()).isEqualTo("1");
		assertThat(item.permsnIndstrytyList()).isEmpty();
		assertThat(item.rgstDt()).isEqualTo("2026-10-26 08:56:32");
		assertThat(item.bsnsDivNm()).isEqualTo("용역");
	}

	/**
	 * 같은 공고(R26BK01779921)의 목록 고정 자료와 조건 조회 실호출 자료를 맞대어, 목록 필드로 비적용을 정할 수 없음과
	 * 입력별 상태 판정(정상 0건·수집됨)을 확인한다. 041 call_status는 ApiCallOutcome.Success 규칙(받은 건수 0 → SUCCESS_EMPTY)으로 만든다.
	 */
	@Test
	void 실호출_자료로_보면_목록_필드로_비적용을_정할_수_없고_입력별_상태는_정상_0건과_수집됨이다() throws IOException {
		var listItem = JsonMapper.builder().build().readTree(sample("service-notice-list-multiple.json"))
				.path("response").path("body").path("items").get(0);
		assertThat(listItem.path("bidNtceNo").asString()).isEqualTo("R26BK01779921");
		assertThat(listItem.path("indstrytyLmtYn").asString()).isEqualTo("N");
		assertThat(listItem.path("presmptPrce").asString()).isNotEmpty();
		assertThat(listItem.path("asignBdgtAmt").asString()).isNotEmpty();

		expect(NoticeConditionApiClient.LICENSE_LIMIT_OPERATION)
				.andRespond(withSuccess(sample("license-limit-live-single.xml"), XML));
		var license = client.fetchLicenseLimits(byNotice("R26BK01779921", "000"));
		server.reset();
		expect(NoticeConditionApiClient.SERVICE_BASE_AMOUNT_OPERATION)
				.andRespond(withSuccess(sample("service-base-amount-live-empty-items-element.xml"), XML));
		var baseAmount = client.fetchServiceBaseAmounts(byNotice("R26BK01779921", null));
		server.reset();
		expect(NoticeConditionApiClient.PARTICIPABLE_REGION_OPERATION)
				.andRespond(withSuccess(sample("participable-region-live-no-items-element.xml"), XML));
		var region = client.fetchParticipableRegions(byNotice("R26BK01779921", "000"));

		// indstrytyLmtYn=N인데 면허제한이 있고, 추정가격·배정예산이 있는데 기초금액은 0건이다
		assertThat(license.returnedCount()).isEqualTo(1);
		assertThat(baseAmount.returnedCount()).isZero();
		assertThat(judge(NoticeLookupInput.LICENSE_LIMIT, license).state()).isEqualTo(State.COLLECTED);
		assertThat(judge(NoticeLookupInput.BASIS_AMOUNT, baseAmount).state()).isEqualTo(State.EMPTY);
		assertThat(judge(NoticeLookupInput.PARTICIPATION_REGION, region).state()).isEqualTo(State.EMPTY);
	}

	private static LookupInputJudgment judge(NoticeLookupInput input, NoticeConditionListResult<?> result) {
		LookupCallRecord record = new LookupCallRecord(UUID.randomUUID(), result.operationName(),
				result.returnedCount() == 0 ? "SUCCESS_EMPTY" : "SUCCESS_WITH_DATA", result.totalCount(),
				(long) result.returnedCount(), result.requestedAt());
		return NoticeLookupInputJudge.judge(input, LookupApplicability.v1(input), List.of(record), null);
	}

	@Test
	void 공고번호_조회는_문서대로_차수를_보내고_기초금액은_차수를_보내지_않는다() throws IOException {
		expect(NoticeConditionApiClient.LICENSE_LIMIT_OPERATION)
				.andExpect(req -> assertThat(req.getURI().getRawQuery())
						.contains("serviceKey=" + ENCODED_SERVICE_KEY, "inqryDiv=2", "bidNtceNo=R25BK00934251",
								"bidNtceOrd=000", "pageNo=1", "numOfRows=10")
						.doesNotContain("type="))
				.andRespond(withSuccess(sample("license-limit-official-example.xml"), XML));
		var license = client.fetchLicenseLimits(byNotice("R25BK00934251", "000"));
		assertThat(license.requestParams()).doesNotContainKey("serviceKey").containsEntry("bidNtceOrd", "000");

		server.reset();
		expect(NoticeConditionApiClient.SERVICE_BASE_AMOUNT_OPERATION)
				.andExpect(req -> assertThat(req.getURI().getRawQuery())
						.contains("inqryDiv=2", "bidNtceNo=R25BK01057292").doesNotContain("bidNtceOrd"))
				.andRespond(withSuccess(sample("service-base-amount-official-example.xml"), XML));
		client.fetchServiceBaseAmounts(byNotice("R25BK01057292", null));
		server.verify();
	}

	@Test
	void 기간_조회는_한국시간_분단위로_보낸다() {
		expect(NoticeConditionApiClient.PARTICIPABLE_REGION_OPERATION)
				.andExpect(req -> assertThat(req.getURI().getRawQuery())
						.contains("inqryDiv=1", "inqryBgnDt=202507010000", "inqryEndDt=202507012359")
						.doesNotContain("bidNtceNo"))
				.andRespond(withSuccess(envelope("00", "<items></items>", 10, 1, 0), XML));

		var result = client.fetchParticipableRegions(new NoticeConditionSearchRequest(1, 10, new ByPeriod(
				Instant.parse("2025-06-30T15:00:00Z"), Instant.parse("2025-07-01T14:59:59Z"))));

		server.verify();
		assertThat(result.outcome()).isEqualTo(ServiceNoticeListOutcome.NO_MATCHING_NOTICES);
	}

	@Test
	void 공고번호_조회의_차수_규칙을_어기면_호출하지_않는다() {
		assertThatThrownBy(() -> client.fetchLicenseLimits(byNotice("R25BK00934251", null)))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("차수가 필요");
		assertThatThrownBy(() -> client.fetchServiceBaseAmounts(byNotice("R25BK01057292", "000")))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("차수 파라미터가 없습니다");
		server.verify();
	}

	@Test
	void 결과코드가_00이_아니면_제공기관_오류이고_재시도하지_않는다() {
		expect(NoticeConditionApiClient.LICENSE_LIMIT_OPERATION)
				.andRespond(withSuccess(envelope("03", "", 10, 1, 0).replace("<resultMsg>정상</resultMsg>",
						"<resultMsg>NO_DATA</resultMsg>"), XML));

		BidNoticeApiException e = failure(() -> client.fetchLicenseLimits(byNotice("R25BK00934251", "000")));

		assertThat(e.failureType()).isEqualTo(BidNoticeApiFailureType.PROVIDER_ERROR);
		assertThat(e.resultCode()).isEqualTo("03");
		assertThat(e.retryable()).isFalse();
		assertThat(e.operationName()).isEqualTo(NoticeConditionApiClient.LICENSE_LIMIT_OPERATION);
	}

	@Test
	void response_header_형태가_아니면_파싱_오류다() {
		String gatewayError = "<OpenAPI_ServiceResponse><cmmMsgHeader><returnReasonCode>30</returnReasonCode>"
				+ "</cmmMsgHeader></OpenAPI_ServiceResponse>";
		for (String body : new String[] {gatewayError, "{\"response\":{}}", "", "<response><body/></response>"}) {
			server.reset();
			expect(NoticeConditionApiClient.PARTICIPABLE_REGION_OPERATION).andRespond(withSuccess(body, XML));

			BidNoticeApiException e = failure(() -> client.fetchParticipableRegions(byNotice("R25BK00932003", "000")));

			assertThat(e.failureType()).isEqualTo(BidNoticeApiFailureType.PARSING_ERROR);
		}
	}

	@Test
	void DOCTYPE이_있는_응답은_읽지_않는다() {
		String xxe = "<?xml version=\"1.0\"?><!DOCTYPE r [<!ENTITY x SYSTEM \"file:///etc/passwd\">]>"
				+ "<response><header><resultCode>&x;</resultCode></header></response>";
		expect(NoticeConditionApiClient.PARTICIPABLE_REGION_OPERATION).andRespond(withSuccess(xxe, XML));

		BidNoticeApiException e = failure(() -> client.fetchParticipableRegions(byNotice("R25BK00932003", "000")));

		assertThat(e.failureType()).isEqualTo(BidNoticeApiFailureType.PARSING_ERROR);
	}

	@Test
	void totalCount가_없거나_숫자가_아니면_파싱_오류다() {
		expect(NoticeConditionApiClient.LICENSE_LIMIT_OPERATION)
				.andRespond(withSuccess(envelope("00", "<items></items>", 10, 1, 0)
						.replace("<totalCount>0</totalCount>", "<totalCount>N/A</totalCount>"), XML));

		BidNoticeApiException e = failure(() -> client.fetchLicenseLimits(byNotice("R25BK00934251", "000")));

		assertThat(e.failureType()).isEqualTo(BidNoticeApiFailureType.PARSING_ERROR);
	}

	@Test
	void totalCount가_양수인데_범위_안_페이지가_비면_정상_0건이_아니고_범위_밖이면_정상이다() {
		expect(NoticeConditionApiClient.LICENSE_LIMIT_OPERATION)
				.andRespond(withSuccess(envelope("00", "<items/>", 10, 1, 3), XML));
		BidNoticeApiException e = failure(() -> client.fetchLicenseLimits(byNotice("R25BK00934251", "000")));
		assertThat(e.failureType()).isEqualTo(BidNoticeApiFailureType.INCONSISTENT_RESPONSE);

		server.reset();
		expect(NoticeConditionApiClient.LICENSE_LIMIT_OPERATION)
				.andRespond(withSuccess(envelope("00", "<items/>", 10, 2, 3), XML));
		var outOfRange = client.fetchLicenseLimits(new NoticeConditionSearchRequest(2, 10,
				new ByNotice("R25BK00934251", "000")));
		assertThat(outOfRange.outcome()).isEqualTo(ServiceNoticeListOutcome.PAGE_OUT_OF_RANGE);
	}

	@Test
	void HTTP_5xx는_재시도_가능_실패이고_서비스키를_남기지_않는다() {
		expect(NoticeConditionApiClient.SERVICE_BASE_AMOUNT_OPERATION)
				.andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE).body("error serviceKey=" + SERVICE_KEY));

		BidNoticeApiException e = failure(() -> client.fetchServiceBaseAmounts(byNotice("R25BK01057292", null)));

		assertThat(e.failureType()).isEqualTo(BidNoticeApiFailureType.HTTP_ERROR);
		assertThat(e.retryable()).isTrue();
		assertThat(e.getMessage()).doesNotContain(SERVICE_KEY);
		assertThat(e.rawResponse()).doesNotContain(SERVICE_KEY);
	}

	@Test
	void 서비스키가_없으면_호출하지_않는다() {
		NoticeConditionApiClient noKey = clientWithKey("");

		assertThatThrownBy(() -> noKey.fetchParticipableRegions(byNotice("R25BK00932003", "000")))
				.isInstanceOf(IllegalStateException.class);
		server.verify();
	}

	private ResponseActions expect(String operation) {
		return server.expect(requestTo(Matchers.startsWith(BASE_URL + "/" + operation + "?")))
				.andExpect(method(HttpMethod.GET));
	}

	private static NoticeConditionSearchRequest byNotice(String no, String ord) {
		return new NoticeConditionSearchRequest(1, 10, new ByNotice(no, ord));
	}

	private static BidNoticeApiException failure(Runnable call) {
		Throwable thrown = catchThrowable(call::run);
		assertThat(thrown).isInstanceOf(BidNoticeApiException.class);
		return (BidNoticeApiException) thrown;
	}

	private static String envelope(String resultCode, String items, int numOfRows, int pageNo, long totalCount) {
		return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><response><header><resultCode>" + resultCode
				+ "</resultCode><resultMsg>정상</resultMsg></header><body>" + items + "<numOfRows>" + numOfRows
				+ "</numOfRows><pageNo>" + pageNo + "</pageNo><totalCount>" + totalCount + "</totalCount></body></response>";
	}

	private static String sample(String fileName) throws IOException {
		try (InputStream in = NoticeConditionApiClientTest.class.getResourceAsStream("/procurement/notice/" + fileName)) {
			assertThat(in).as(fileName).isNotNull();
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}
}

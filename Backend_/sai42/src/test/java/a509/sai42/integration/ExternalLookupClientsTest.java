package a509.sai42.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import a509.sai42.common.logging.SensitiveDataMasker;
import a509.sai42.integration.fsc.FscCorpOutlineClient;
import a509.sai42.integration.nts.NtsBusinessStatusClient;
import a509.sai42.integration.procurement.vendor.G2bVendorClient;
import a509.sai42.integration.support.ApiCallOutcome;
import a509.sai42.integration.support.ApiCallOutcome.Failure;
import a509.sai42.integration.support.ApiCallOutcome.FailureType;
import a509.sai42.integration.support.ApiCallOutcome.Success;
import a509.sai42.integration.support.ApiCallRecorder;
import a509.sai42.integration.support.ExternalApiFailures;
import a509.sai42.integration.support.ExternalLookupConfig.ExternalLookupProperties;
import a509.sai42.integration.support.ExternalLookupConfig.Lookup;
import a509.sai42.integration.support.ExternalLookupConfig.LookupRestClientFactory;
import a509.sai42.integration.support.ExternalLookupException;
import a509.sai42.integration.support.RecordedLookup;

/**
 * 가입 중 외부 조회 클라이언트의 요청 형식·응답 해석·실패 분류·api_call 기록.
 * 응답 예시는 2026-10-28 실호출 응답을 줄여 쓴 것이다.
 */
class ExternalLookupClientsTest {

	// 공공데이터포털 Decoding 키처럼 +·/·= 가 들어 있어도 한 번만 인코딩해 보내야 한다.
	private static final String SERVICE_KEY = "ab+c/d==";
	private static final String ENCODED_KEY = "ab%2Bc%2Fd%3D%3D";
	private static final String BRN = "1248100998";

	private final ApiCallRecorder recorder = mock(ApiCallRecorder.class);
	private final UUID callId = UUID.randomUUID();
	private RecordedLookup recordedLookup;
	private ExternalLookupProperties properties;

	@BeforeEach
	void setUp() {
		when(recorder.start(any())).thenReturn(callId);
		SensitiveDataMasker masker = SensitiveDataMasker.defaults();
		recordedLookup = new RecordedLookup(recorder, new ExternalApiFailures(masker), masker);
		properties = new ExternalLookupProperties(SERVICE_KEY, new Lookup(null, null, null,
			"https://nts.test/v1", "https://fsc.test/svc", "https://g2b.test/svc", null, "https://nps.test/svc",
			"https://g2b-award.test/svc", "https://g2b-contract.test/svc", "https://ntis.test/api",
			"https://kipris.test/rest"), null, null);
	}

	// 국세청

	@Test
	void 국세청은_POST_본문으로_조회하고_계속사업자를_판정한다() {
		RestClient.Builder builder = RestClient.builder();
		MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
		server.expect(requestTo("https://nts.test/v1/status?serviceKey=" + ENCODED_KEY))
			.andExpect(method(HttpMethod.POST))
			.andExpect(content().json("{\"b_no\":[\"" + BRN + "\"]}"))
			.andRespond(withSuccess("""
				{"request_cnt":1,"match_cnt":1,"status_code":"OK","data":[{"b_no":"1248100998","b_stt":"계속사업자",
				 "b_stt_cd":"01","tax_type":"부가가치세 일반과세자"}]}
				""", MediaType.APPLICATION_JSON));

		var status = new NtsBusinessStatusClient(LookupRestClientFactory.using(builder), properties, recordedLookup).lookup(BRN);

		assertThat(status.isActive()).isTrue();
		assertThat(status.statusCode()).isEqualTo("01");
		assertThat(completed()).isInstanceOf(Success.class);
	}

	@Test
	void 국세청_미등록_사업자는_등록되지_않은_상태다() {
		RestClient.Builder builder = RestClient.builder();
		MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
		server.expect(method(HttpMethod.POST)).andRespond(withSuccess("""
			{"status_code":"OK","data":[{"b_no":"1248100998","b_stt":"","b_stt_cd":"",
			 "tax_type":"국세청에 등록되지 않은 사업자등록번호입니다."}]}
			""", MediaType.APPLICATION_JSON));

		var status = new NtsBusinessStatusClient(LookupRestClientFactory.using(builder), properties, recordedLookup).lookup(BRN);

		assertThat(status.isRegistered()).isFalse();
		assertThat(status.isActive()).isFalse();
		assertThat(((Success) completed()).returnedCount()).isZero();
	}

	@Test
	void 국세청_서버_오류는_조회_실패로_기록한다() {
		RestClient.Builder builder = RestClient.builder();
		MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
		server.expect(method(HttpMethod.POST)).andRespond(withServerError());

		assertThatThrownBy(() -> new NtsBusinessStatusClient(LookupRestClientFactory.using(builder), properties, recordedLookup).lookup(BRN))
			.isInstanceOf(ExternalLookupException.class);
		assertThat(((Failure) completed()).type()).isEqualTo(FailureType.HTTP_ERROR);
	}

	// 금융위

	@Test
	void 금융위는_같은_사업자번호_중_최종_처리일이_가장_늦은_이력을_쓴다() {
		RestClient.Builder builder = RestClient.builder();
		MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
		server.expect(requestTo("https://fsc.test/svc/getCorpOutline_V2?serviceKey=" + ENCODED_KEY
				+ "&pageNo=1&numOfRows=100&resultType=json&bzno=" + BRN))
			.andRespond(withSuccess("""
				{"response":{"header":{"resultCode":"00","resultMsg":"NORMAL SERVICE."},"body":{"totalCount":3,
				 "items":{"item":[
				  {"bzno":"1248100998","corpNm":"삼성전자(주) 옛","enpHmpgUrl":"old.samsung.com","fssCorpUnqNo":"00126380","lastOpegDt":"20200101"},
				  {"bzno":"1248100998","corpNm":"삼성전자(주)","enpHmpgUrl":"www.samsung.com/sec","fssCorpUnqNo":"00126380","lastOpegDt":"20261027"},
				  {"bzno":"9999999999","corpNm":"다른회사","enpHmpgUrl":"other.com","lastOpegDt":"20261028"}]}}}}
				""", MediaType.APPLICATION_JSON));

		var outline = new FscCorpOutlineClient(LookupRestClientFactory.using(builder), properties, recordedLookup).lookup(BRN).orElseThrow();

		assertThat(outline.corpName()).isEqualTo("삼성전자(주)");
		assertThat(outline.homepageUrl()).isEqualTo("www.samsung.com/sec");
		assertThat(outline.fssCorpUnqNo()).isEqualTo("00126380");
	}

	@Test
	void 금융위에_없는_기업은_빈_값이고_정상_0건으로_기록한다() {
		RestClient.Builder builder = RestClient.builder();
		MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
		server.expect(method(HttpMethod.GET)).andRespond(withSuccess("""
			{"response":{"header":{"resultCode":"00","resultMsg":"NORMAL SERVICE."},
			 "body":{"totalCount":0,"items":""}}}
			""", MediaType.APPLICATION_JSON));

		assertThat(new FscCorpOutlineClient(LookupRestClientFactory.using(builder), properties, recordedLookup).lookup(BRN)).isEmpty();
		assertThat(((Success) completed()).returnedCount()).isZero();
	}

	@Test
	void 공공데이터포털_게이트웨이_오류는_원천_오류로_기록한다() {
		RestClient.Builder builder = RestClient.builder();
		MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
		server.expect(method(HttpMethod.GET)).andRespond(withSuccess("""
			{"OpenAPI_ServiceResponse":{"cmmMsgHeader":{"errMsg":"SERVICE ERROR",
			 "returnAuthMsg":"SERVICE_KEY_IS_NOT_REGISTERED_ERROR","returnReasonCode":"30"}}}
			""", MediaType.APPLICATION_JSON));

		assertThatThrownBy(() -> new FscCorpOutlineClient(LookupRestClientFactory.using(builder), properties, recordedLookup).lookup(BRN))
			.isInstanceOf(ExternalLookupException.class);
		Failure failure = (Failure) completed();
		assertThat(failure.type()).isEqualTo(FailureType.PROVIDER_ERROR);
		assertThat(failure.apiResultCode()).isEqualTo("30");
	}

	// 나라장터

	@Test
	void 나라장터는_사업자번호로_조달업체_홈페이지와_상호를_읽는다() {
		RestClient.Builder builder = RestClient.builder();
		MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
		server.expect(requestTo("https://g2b.test/svc/getPrcrmntCorpBasicInfo02?serviceKey=" + ENCODED_KEY
				+ "&pageNo=1&numOfRows=10&inqryDiv=3&bizno=" + BRN + "&type=json"))
			.andRespond(withSuccess("""
				{"response":{"header":{"resultCode":"00","resultMsg":"정상"},"body":{"items":[
				 {"bizno":"1248100998","corpNm":"삼성전자 주식회사","hmpgAdrs":"http://samsung.aiibook.net/b2b/"}],
				 "totalCount":1}}}
				""", MediaType.APPLICATION_JSON));

		var vendor = new G2bVendorClient(LookupRestClientFactory.using(builder), properties, recordedLookup).lookup(BRN).orElseThrow();

		assertThat(vendor.corpName()).isEqualTo("삼성전자 주식회사");
		assertThat(vendor.homepageUrl()).isEqualTo("http://samsung.aiibook.net/b2b/");
	}

	private ApiCallOutcome completed() {
		ArgumentCaptor<ApiCallOutcome> outcome = ArgumentCaptor.forClass(ApiCallOutcome.class);
		verify(recorder, atLeastOnce()).complete(eq(callId), outcome.capture());
		return outcome.getValue();
	}
}

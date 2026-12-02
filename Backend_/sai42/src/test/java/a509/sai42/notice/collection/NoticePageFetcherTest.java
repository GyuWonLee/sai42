package a509.sai42.notice.collection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.queryParam;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.DefaultUriBuilderFactory;

import a509.sai42.integration.procurement.notice.BidNoticeApiClient;
import a509.sai42.integration.procurement.notice.BidNoticeApiException;
import a509.sai42.integration.procurement.notice.BidNoticeApiFailureType;
import a509.sai42.integration.procurement.notice.BidNoticeApiProperties;
import a509.sai42.integration.support.ApiCallRecorder;
import a509.sai42.notice.collection.NoticeCollectionCriteria.StopRule;
import a509.sai42.notice.collection.NoticeSyncJobService.EnqueueCommand;
import a509.sai42.support.IntegrationTest;
import a509.sai42.support.MutableClock;

/**
 * 외부 API는 MockRestServiceServer 대역으로 바꾸고, 041 기록·047 연결은 실제 DB로 검증한다.
 */
@IntegrationTest
@Import(MutableClock.Config.class)
class NoticePageFetcherTest {

	private static final String BASE_URL = "https://apis.data.go.kr/1230000/ad/BidPublicInfoService";
	private static final Duration LEASE = Duration.ofMinutes(5);

	@Autowired
	NoticeSyncJobService jobs;

	@Autowired
	ApiCallRecorder recorder;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	MutableClock clock;

	MockRestServiceServer server;
	NoticePageFetcher fetcher;
	String domain;

	@BeforeEach
	void setUp() {
		clock.reset();
		domain = "NOTICE_TEST_" + UUID.randomUUID();
		BidNoticeApiProperties properties = new BidNoticeApiProperties(BASE_URL, "test-service-key",
			Duration.ofSeconds(3), Duration.ofSeconds(10));
		DefaultUriBuilderFactory uriBuilderFactory = new DefaultUriBuilderFactory(BASE_URL);
		uriBuilderFactory.setEncodingMode(DefaultUriBuilderFactory.EncodingMode.VALUES_ONLY);
		RestClient.Builder builder = RestClient.builder().uriBuilderFactory(uriBuilderFactory)
			.requestFactory(new SimpleClientHttpRequestFactory());
		server = MockRestServiceServer.bindTo(builder).build();
		fetcher = new NoticePageFetcher(new BidNoticeApiClient(builder.build(), properties), recorder, clock,
			Duration.ofDays(30));
	}

	@Test
	void 다음_페이지를_받아_작업_ID와_명시한_버전으로_호출을_기록하고_작업은_바꾸지_않는다() throws IOException {
		NoticeSyncJob job = claim(criteria("v1"));
		String before = jobState(job.id());
		server.expect(requestTo(Matchers.startsWith(BASE_URL + "/getBidPblancListInfoServc")))
			.andExpect(queryParam("pageNo", "1")).andExpect(queryParam("numOfRows", "10"))
			.andRespond(withSuccess(fixture("service-notice-list-single.json"), MediaType.APPLICATION_JSON));

		NoticePageFetcher.PageFetch page = fetcher.fetchNextPage(job, 10);

		server.verify();
		assertThat(page.pageNo()).isEqualTo(1);
		assertThat(page.result().returnedCount()).isEqualTo(1);
		Map<String, Object> call = call(page.apiCallId());
		assertThat(call.get("external_api_sync_job_id")).isEqualTo(job.id());
		assertThat(call.get("source_system")).isEqualTo("G2B");
		assertThat(call.get("service_name")).isEqualTo("BidPublicInfoService");
		assertThat(call.get("operation_name")).isEqualTo("getBidPblancListInfoServc");
		assertThat(call.get("schema_version")).isEqualTo(NoticePageFetcher.RESPONSE_SCHEMA_VERSION);
		assertThat(call.get("adapter_version")).isEqualTo("v1");
		assertThat(call.get("mapping_version")).isEqualTo(NoticePageFetcher.MAPPING_VERSION);
		assertThat(call.get("policy_version")).isEqualTo("test-policy");
		assertThat(call.get("call_status")).isEqualTo("SUCCESS_WITH_DATA");
		assertThat(call.get("total_count")).isEqualTo(188L);
		assertThat(call.get("returned_count")).isEqualTo(1L);
		assertThat(call.get("request_params_json").toString()).contains("\"pageNo\"").doesNotContain("serviceKey")
			.doesNotContain("test-service-key");
		assertThat(call.get("request_scope_json").toString()).contains(job.id().toString());
		// 최종화 직전 첨부 목록 대조가 원문을 다시 읽으므로 보관 기한과 함께 저장한다
		assertThat(call.get("response_availability")).isEqualTo("AVAILABLE");
		assertThat(call.get("response_format")).isEqualTo("json");
		assertThat((String) call.get("response_text")).contains("\"items\"").doesNotContain("test-service-key");
		assertThat(call.get("response_hash")).isNotNull();
		assertThat(((java.sql.Timestamp) call.get("retention_until")).toInstant())
			.isEqualTo(clock.instant().plus(Duration.ofDays(30)));
		// 적재·outbox가 없으므로 진행 위치·완료·작업 상태는 그대로다
		assertThat(jobState(job.id())).isEqualTo(before);
	}

	@Test
	void 정상_빈_페이지는_SUCCESS_EMPTY로_기록하고_완료로_표시하지_않는다() throws IOException {
		NoticeSyncJob job = claim(criteria("v1"));
		String before = jobState(job.id());
		server.expect(requestTo(Matchers.startsWith(BASE_URL)))
			.andRespond(withSuccess(fixture("service-notice-list-empty.json"), MediaType.APPLICATION_JSON));

		NoticePageFetcher.PageFetch page = fetcher.fetchNextPage(job, 5);

		assertThat(call(page.apiCallId()).get("call_status")).isEqualTo("SUCCESS_EMPTY");
		assertThat(jobState(job.id())).isEqualTo(before);
	}

	@Test
	void 호출_실패는_실패로_기록하고_작업은_바꾸지_않는다() {
		NoticeSyncJob job = claim(criteria("v1"));
		String before = jobState(job.id());
		server.expect(requestTo(Matchers.startsWith(BASE_URL))).andRespond(withServerError());

		assertThatThrownBy(() -> fetcher.fetchNextPage(job, 10)).isInstanceOf(BidNoticeApiException.class)
			.extracting(e -> ((BidNoticeApiException) e).failureType()).isEqualTo(BidNoticeApiFailureType.HTTP_ERROR);

		Map<String, Object> call = jdbc.queryForMap(
			"SELECT * FROM api_call WHERE external_api_sync_job_id = ?", job.id());
		assertThat(call.get("call_status")).isEqualTo("HTTP_ERROR");
		assertThat(call.get("http_status")).isEqualTo(500);
		assertThat(call.get("error_code")).isEqualTo("HTTP_ERROR");
		assertThat(jobState(job.id())).isEqualTo(before);
	}

	@Test
	void 원천_오류_결과코드는_정상_0건이_아니라_PROVIDER_ERROR다() {
		NoticeSyncJob job = claim(criteria("v1"));
		server.expect(requestTo(Matchers.startsWith(BASE_URL))).andRespond(withSuccess(
			"{\"response\":{\"header\":{\"resultCode\":\"22\",\"resultMsg\":\"LIMITED NUMBER OF SERVICE REQUESTS\"}}}",
			MediaType.APPLICATION_JSON));

		assertThatThrownBy(() -> fetcher.fetchNextPage(job, 10)).isInstanceOf(BidNoticeApiException.class);

		Map<String, Object> call = jdbc.queryForMap(
			"SELECT * FROM api_call WHERE external_api_sync_job_id = ?", job.id());
		assertThat(call.get("call_status")).isEqualTo("PROVIDER_ERROR");
		assertThat(call.get("api_result_code")).isEqualTo("22");
	}

	@Test
	void 작업의_어댑터_버전이_현재_어댑터와_다르면_호출하지_않는다() {
		NoticeSyncJob job = claim(criteria("v0"));

		assertThatThrownBy(() -> fetcher.fetchNextPage(job, 10)).isInstanceOf(IllegalStateException.class);

		server.verify();
		assertThat(jdbc.queryForObject("SELECT count(*) FROM api_call WHERE external_api_sync_job_id = ?",
			Integer.class, job.id())).isZero();
	}

	private NoticeSyncJob claim(NoticeCollectionCriteria criteria) {
		jobs.enqueue(new EnqueueCommand(domain, Map.of("kind", "service-notice-list"), criteria,
			"key-" + UUID.randomUUID(), 3));
		return jobs.claim(domain, "worker", 1, LEASE).getFirst();
	}

	private static NoticeCollectionCriteria criteria(String adapterVersion) {
		return new NoticeCollectionCriteria("test-policy", "G2B", BidNoticeApiClient.SERVICE_NAME,
			BidNoticeApiClient.SERVICE_NOTICE_LIST_OPERATION, adapterVersion, Instant.parse("2026-10-25T15:00:00Z"),
			Instant.parse("2026-10-26T02:14:59Z"), "test-partition", StopRule.DOCUMENTED_EMPTY_PAGE);
	}

	private Map<String, Object> call(UUID id) {
		return jdbc.queryForMap("SELECT * FROM api_call WHERE id = ?", id);
	}

	private String jobState(UUID id) {
		return jdbc.queryForObject("""
				SELECT concat_ws('|', job_status, attempt_count, collection_complete, checkpoint_json::text,
				                 completion_evidence_json::text, lease_token, completed_at)
				FROM external_api_sync_jobs WHERE id = ?
				""", String.class, id);
	}

	private static String fixture(String name) throws IOException {
		return new ClassPathResource("procurement/notice/" + name).getContentAsString(StandardCharsets.UTF_8);
	}
}

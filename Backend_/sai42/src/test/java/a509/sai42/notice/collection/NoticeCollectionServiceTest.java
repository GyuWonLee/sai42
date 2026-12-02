package a509.sai42.notice.collection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.queryParam;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.DefaultUriBuilderFactory;

import a509.sai42.integration.procurement.notice.BidNoticeApiClient;
import a509.sai42.integration.procurement.notice.BidNoticeApiProperties;
import a509.sai42.integration.procurement.notice.NoticeConditionApiClient;
import a509.sai42.integration.support.ApiCallRecorder;
import a509.sai42.notice.collection.NoticeCollectionService.CollectionWindow;
import a509.sai42.notice.collection.NoticeCollectionService.Counts;
import a509.sai42.notice.collection.NoticeCollectionService.JobRun;
import a509.sai42.notice.collection.NoticeCollectionService.RunReport;
import a509.sai42.notice.attachment.NoticeDocumentRegistrar;
import a509.sai42.notice.basic.NoticeBasicDataWriter;
import a509.sai42.notice.version.NoticeRevisionWriter;
import a509.sai42.notice.version.OpportunityRegistry;
import a509.sai42.support.IntegrationTest;
import a509.sai42.support.MutableClock;
import tools.jackson.databind.json.JsonMapper;

/**
 * 나라장터 목록 API는 MockRestServiceServer 대역으로 바꾸고, 047 작업·041 기록·002 등록은 실제 PostgreSQL로 검증한다.
 * 실행기는 스케줄러가 부르는 것과 같은 {@link NoticeCollectionService#collect}를 직접 부른다. 운영 외부 API는 호출하지 않는다.
 */
@IntegrationTest
@Import(MutableClock.Config.class)
class NoticeCollectionServiceTest {

	private static final String BASE_URL = "https://apis.data.go.kr/1230000/ad/BidPublicInfoService";
	private static final Instant FROM = Instant.parse("2026-11-02T18:00:00Z");
	private static final Instant TO = Instant.parse("2026-11-03T18:00:00Z");
	private static final Duration RETRY = Duration.ofMinutes(10);

	@Autowired
	NoticeSyncJobService jobs;

	@Autowired
	ApiCallRecorder recorder;

	@Autowired
	OpportunityRegistry registry;

	@Autowired
	NoticeRevisionWriter revisions;

	@Autowired
	NoticeDocumentRegistrar documents;

	@Autowired
	NoticeBasicDataWriter basicData;

	@Autowired
	PlatformTransactionManager transactionManager;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	JsonMapper jsonMapper;

	@Autowired
	MutableClock clock;

	@Autowired
	ApplicationContext context;

	MockRestServiceServer server;
	NoticeCollectionService service;

	@BeforeEach
	void setUp() {
		clock.reset();
		// 실행기는 도메인의 대기 작업을 모두 선점하므로, 이전 테스트가 남긴 같은 도메인 작업을 지운다
		jdbc.update("""
			DELETE FROM api_call WHERE external_api_sync_job_id IN (
			    SELECT id FROM external_api_sync_jobs WHERE job_type = 'NOTICE' AND domain_code = ?)
			""", NoticeCollectionService.DOMAIN_CODE);
		jdbc.update("DELETE FROM external_api_sync_jobs WHERE job_type = 'NOTICE' AND domain_code = ?",
			NoticeCollectionService.DOMAIN_CODE);
		RestClient client = mockedClient();
		service = newService(client, properties(2, 5), "test-service-key");
	}

	@Test
	void 두_페이지_이상_조회해_정상_공고를_등록하고_관측_완료를_수집_완료로_표시하지_않는다() {
		String a = no();
		String b = no();
		String c = no();
		expectPage(1, body(3, 1, item(a, "등록공고"), item(b, "변경공고")));
		expectLookups(a, b);
		expectPage(2, body(3, 2, item(c, "재공고")));
		expectLookups(c);
		expectPage(3, body(3, 3));
		CollectionWindow window = window();

		RunReport report = service.collect(window);

		server.verify();
		assertThat(report.skipped()).isFalse();
		assertThat(report.enqueued().created()).isTrue();
		assertThat(report.runs()).hasSize(1);
		JobRun run = report.runs().getFirst();
		assertThat(run.status()).isEqualTo(JobRun.Status.COMPLETED);
		assertThat(run.counts()).isEqualTo(new Counts(3, 3, 0, 0, 0, 0, 0));
		assertThat(run.errorCode()).isNull();
		for (String no : List.of(a, b, c)) {
			assertThat(status(no)).isEqualTo("ACTIVE");
		}

		// 미처리 기록 0 → 047 SUCCEEDED·collection_complete·완료 증거
		Map<String, Object> job = job(run.jobId());
		assertThat(job.get("job_status")).isEqualTo("SUCCEEDED");
		assertThat(job.get("collection_complete")).isEqualTo(true);
		assertThat(job.get("error_code")).isNull();
		assertThat(job.get("completed_at")).isNotNull();
		assertThat(job.get("lease_token")).isNull();
		Map<String, Object> checkpoint = json(job.get("checkpoint_json"));
		assertThat(checkpoint).containsEntry("committed_pages", 3).containsEntry("committed_records", 3)
			.containsEntry("unresolved_records", 0)
			.containsEntry("position", Map.of("mode", "PAGE", "next_page_no", 4));
		Map<String, Object> evidence = json(job.get("completion_evidence_json"));
		assertThat(evidence).containsEntry("terminal_reason", "DOCUMENTED_EMPTY_PAGE").containsEntry("committed_pages", 3)
			.containsEntry("committed_records", 3).containsEntry("unresolved_record_count", 0)
			.containsEntry("pending_db_write_count", 0).containsEntry("required_outbox_registered", true)
			.containsEntry("source_total_count", 3).containsEntry("schema_version", 1);
		assertThat(checkpoint.get("committed_at")).isEqualTo(clock.instant().toString());
		List<Map<String, Object>> calls = jdbc.queryForList(
			"SELECT id, call_status, external_api_sync_job_id FROM api_call WHERE external_api_sync_job_id = ? "
				// 같은 시각의 행은 id(UUIDv7) 순서가 보장되지 않으므로 요청 페이지 번호로 정렬한다
				+ "AND operation_name = 'getBidPblancListInfoServc' "
				+ "ORDER BY CAST(request_params_json ->> 'pageNo' AS integer), requested_at, id", run.jobId());
		assertThat(calls).hasSize(3);
		assertThat(calls).extracting(call -> call.get("call_status"))
			.containsExactly("SUCCESS_WITH_DATA", "SUCCESS_WITH_DATA", "SUCCESS_EMPTY");
		assertThat(checkpoint.get("last_committed_api_call_id")).isEqualTo(calls.getLast().get("id").toString());
		assertThat(evidence.get("terminal_api_call_id")).isEqualTo(calls.getLast().get("id").toString());
		Map<String, Object> criteria = json(job.get("completion_criteria_json"));
		assertThat(criteria).containsEntry("inquiry_from", FROM.toString()).containsEntry("inquiry_to", TO.toString())
			.containsEntry("stop_rule", "DOCUMENTED_EMPTY_PAGE").containsEntry("adapter_version", "v1");

		// 같은 범위(같은 멱등 키)를 다시 실행하면 기존 작업을 돌려주고 호출·실행이 없다
		RunReport again = service.collect(window);
		server.verify();
		assertThat(again.enqueued().created()).isFalse();
		assertThat(again.enqueued().jobId()).isEqualTo(run.jobId());
		assertThat(again.runs()).isEmpty();
		assertThat(count(a)).isEqualTo(1);
	}

	@Test
	void 겹치는_범위를_다시_수집해도_같은_공고는_한_행이고_관측_갱신으로_센다() {
		String a = no();
		expectPage(1, body(1, 1, item(a, "등록공고")));
		expectLookups(a);
		expectPage(2, body(1, 2));
		service.collect(window());
		Timestamp firstSeen = (Timestamp) row(a).get("first_seen_at");
		clock.advance(Duration.ofHours(1));
		server.reset();

		expectPage(1, body(1, 1, item(a, "등록공고")), "202611030400", "202611040400");
		expectLookups(a);
		expectPage(2, body(1, 2), "202611030400", "202611040400");
		RunReport report = service.collect(new CollectionWindow(FROM.plus(Duration.ofHours(1)),
			TO.plus(Duration.ofHours(1)), "test:" + UUID.randomUUID()));

		server.verify();
		assertThat(report.runs().getFirst().counts()).isEqualTo(new Counts(2, 0, 1, 0, 0, 0, 0));
		assertThat(count(a)).isEqualTo(1);
		Map<String, Object> row = row(a);
		assertThat(row.get("first_seen_at")).isEqualTo(firstSeen);
		assertThat(((Timestamp) row.get("last_seen_at")).toInstant()).isEqualTo(clock.instant());
	}

	@Test
	void 최초_취소_공고와_미지_값과_누락_값은_ACTIVE로_등록하지_않는다() {
		String cancelled = no();
		String unknown = no();
		String missing = no();
		String normal = no();
		expectPage(1, body(4, 1, item(cancelled, "취소공고"), item(unknown, "재입찰")));
		expectPage(2, body(4, 2, item(missing, null), item(normal, "등록공고")));
		expectLookups(normal);
		expectPage(3, body(4, 3));

		RunReport report = service.collect(window());

		server.verify();
		JobRun run = report.runs().getFirst();
		assertThat(run.status()).isEqualTo(JobRun.Status.OBSERVED);
		assertThat(run.counts()).isEqualTo(new Counts(3, 1, 0, 1, 2, 0, 0));
		assertThat(count(cancelled)).isZero();
		assertThat(count(unknown)).isZero();
		assertThat(count(missing)).isZero();
		assertThat(status(normal)).isEqualTo("ACTIVE");
		Map<String, Object> job = job(run.jobId());
		assertThat(json(job.get("checkpoint_json"))).containsEntry("committed_records", 1);
		assertThat(job.get("error_message").toString()).contains("취소 1").contains("보류 2").contains("미처리 기록 3건");
		// 보류 2 + 반영 안 된 취소 1(취소 반영 없이 만든 서비스라 확인 불가 → 미처리) → 수집 완료 아님
		assertThat(job.get("job_status")).isEqualTo("FAILED");
		assertThat(job.get("error_code")).isEqualTo(NoticeCollectionService.COMPLETION_CRITERIA_UNMET);
		assertThat(job.get("collection_complete")).isEqualTo(false);
		assertThat(json(job.get("checkpoint_json"))).containsEntry("unresolved_records", 3);
	}

	@Test
	void 중간_페이지_실패는_완료로_표시하지_않고_진행_위치를_전진시키지_않으며_재시도_때_그_페이지부터_재개한다() {
		String a = no();
		String b = no();
		String c = no();
		expectPage(1, body(3, 1, item(a, "등록공고"), item(b, "등록공고")));
		expectLookups(a, b);
		server.expect(requestTo(Matchers.startsWith(BASE_URL))).andExpect(queryParam("pageNo", "2"))
			.andRespond(withServerError());
		CollectionWindow window = window();

		RunReport first = service.collect(window);

		server.verify();
		JobRun run = first.runs().getFirst();
		assertThat(run.status()).isEqualTo(JobRun.Status.REQUEUED);
		assertThat(run.errorCode()).isEqualTo("HTTP_ERROR");
		assertThat(run.counts()).isEqualTo(new Counts(1, 2, 0, 0, 0, 0, 0));
		Map<String, Object> job = job(run.jobId());
		assertThat(job.get("job_status")).isEqualTo("QUEUED");
		assertThat(job.get("collection_complete")).isEqualTo(false);
		assertThat(job.get("completion_evidence_json")).isNull();
		assertThat(job.get("next_retry_at")).isEqualTo(Timestamp.from(clock.instant().plus(RETRY)));
		Map<String, Object> checkpoint = json(job.get("checkpoint_json"));
		assertThat(checkpoint).containsEntry("committed_pages", 1).containsEntry("committed_records", 2)
			.containsEntry("position", Map.of("mode", "PAGE", "next_page_no", 2));
		assertThat(status(a)).isEqualTo("ACTIVE");
		assertThat(count(c)).isZero();

		// 재시도 시각 전에는 선점하지 않는다
		RunReport tooEarly = service.collect(window);
		server.verify();
		assertThat(tooEarly.runs()).isEmpty();

		// 재시도 시각 뒤 같은 작업을 2페이지부터 이어서 한다(1페이지 재호출 없음)
		clock.advance(RETRY);
		server.reset();
		expectPage(2, body(3, 2, item(c, "등록공고")));
		expectLookups(c);
		expectPage(3, body(3, 3));
		RunReport retried = service.collect(window);

		server.verify();
		assertThat(retried.enqueued().jobId()).isEqualTo(run.jobId());
		JobRun resumed = retried.runs().getFirst();
		assertThat(resumed.jobId()).isEqualTo(run.jobId());
		assertThat(resumed.status()).isEqualTo(JobRun.Status.COMPLETED);
		assertThat(resumed.counts()).isEqualTo(new Counts(2, 1, 0, 0, 0, 0, 0));
		Map<String, Object> done = job(run.jobId());
		assertThat(done.get("attempt_count")).isEqualTo(2);
		// 재시도로 이어 받아 끝까지 커밋했고 미처리 기록이 없으므로 수집 완료
		assertThat(done.get("collection_complete")).isEqualTo(true);
		assertThat(json(done.get("checkpoint_json"))).containsEntry("committed_pages", 3)
			.containsEntry("committed_records", 3);
		assertThat(status(c)).isEqualTo("ACTIVE");
		assertThat(count(a)).isEqualTo(1);
	}

	@Test
	void 재시도_불가_원천_오류는_FAILED로_닫고_진행_위치와_등록_결과를_보존한다() {
		String a = no();
		expectPage(1, body(2, 1, item(a, "등록공고")));
		expectLookups(a);
		server.expect(requestTo(Matchers.startsWith(BASE_URL))).andExpect(queryParam("pageNo", "2")).andRespond(
			withSuccess("{\"response\":{\"header\":{\"resultCode\":\"22\",\"resultMsg\":\"LIMITED\"}}}",
				MediaType.APPLICATION_JSON));

		JobRun run = service.collect(window()).runs().getFirst();

		server.verify();
		assertThat(run.status()).isEqualTo(JobRun.Status.FAILED);
		assertThat(run.errorCode()).isEqualTo("PROVIDER_ERROR");
		Map<String, Object> job = job(run.jobId());
		assertThat(job.get("job_status")).isEqualTo("FAILED");
		assertThat(job.get("collection_complete")).isEqualTo(false);
		assertThat(json(job.get("checkpoint_json"))).containsEntry("committed_pages", 1)
			.containsEntry("position", Map.of("mode", "PAGE", "next_page_no", 2));
		assertThat(status(a)).isEqualTo("ACTIVE");
	}

	@Test
	void 페이지_상한을_넘으면_완료가_아니라_PAGE_LIMIT_EXCEEDED로_실패_기록한다() {
		service = newService(mockedClient(), properties(2, 2), "test-service-key");
		String p1 = no();
		String p2 = no();
		String p3 = no();
		String p4 = no();
		expectPage(1, body(100, 1, item(p1, "등록공고"), item(p2, "등록공고")));
		expectLookups(p1, p2);
		expectPage(2, body(100, 2, item(p3, "등록공고"), item(p4, "등록공고")));
		expectLookups(p3, p4);

		JobRun run = service.collect(window()).runs().getFirst();

		server.verify();
		assertThat(run.status()).isEqualTo(JobRun.Status.FAILED);
		assertThat(run.errorCode()).isEqualTo(NoticeCollectionService.PAGE_LIMIT_EXCEEDED);
		assertThat(run.counts().pages()).isEqualTo(2);
		Map<String, Object> job = job(run.jobId());
		assertThat(job.get("job_status")).isEqualTo("FAILED");
		assertThat(job.get("collection_complete")).isEqualTo(false);
		assertThat(json(job.get("checkpoint_json"))).containsEntry("committed_pages", 2)
			.containsEntry("position", Map.of("mode", "PAGE", "next_page_no", 3));
	}

	@Test
	void 동시에_실행해도_같은_범위의_작업은_하나이고_한_실행자만_페이지를_받는다() throws Exception {
		RestClient shared = mockedClient();
		NoticeCollectionService first = newService(shared, properties(2, 5), "test-service-key");
		NoticeCollectionService second = newService(shared, properties(2, 5), "test-service-key");
		String a = no();
		expectPage(1, body(1, 1, item(a, "등록공고")));
		expectLookups(a);
		expectPage(2, body(1, 2));
		CollectionWindow window = window();
		CountDownLatch ready = new CountDownLatch(2);
		CountDownLatch go = new CountDownLatch(1);
		ExecutorService pool = Executors.newFixedThreadPool(2);
		List<Future<RunReport>> results = new ArrayList<>();
		try {
			for (NoticeCollectionService runner : List.of(first, second)) {
				results.add(pool.submit((Callable<RunReport>) () -> {
					ready.countDown();
					go.await();
					return runner.collect(window);
				}));
			}
			ready.await();
			go.countDown();
			List<RunReport> reports = new ArrayList<>();
			for (Future<RunReport> result : results) {
				reports.add(result.get());
			}
			server.verify();
			assertThat(reports).extracting(report -> report.enqueued().jobId()).containsOnly(
				reports.getFirst().enqueued().jobId());
			assertThat(reports.stream().filter(report -> report.enqueued().created()).count()).isEqualTo(1);
			List<JobRun> runs = reports.stream().flatMap(report -> report.runs().stream()).toList();
			assertThat(runs).hasSize(1);
			assertThat(runs.getFirst().status()).isEqualTo(JobRun.Status.COMPLETED);
		} finally {
			pool.shutdownNow();
		}
		assertThat(jdbc.queryForObject("SELECT count(*) FROM external_api_sync_jobs WHERE idempotency_key = ?",
			Integer.class, window.idempotencyKey())).isEqualTo(1);
		assertThat(job(reports(results).getFirst().enqueued().jobId()).get("attempt_count")).isEqualTo(1);
		assertThat(count(a)).isEqualTo(1);
	}

	@Test
	void 보충_범위가_길면_24시간_단위로_나눠_오래된_구간부터_받고_원천_오류_구간에서_멈춘다() {
		// 첫 수집: 직전 24시간
		Instant t0 = clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
		expectPage(1, body(0, 1), key(t0.minus(Duration.ofHours(24))), key(t0));
		assertThat(service.collectDaily().runs().getFirst().status()).isEqualTo(JobRun.Status.COMPLETED);
		server.verify();
		server.reset();

		// 60시간 동안 수집이 빠짐: 한 번에 60시간을 조회하지 않고 24·24·12시간으로 나눈다(나라장터 07 입력범위값 초과, 11-12 운영)
		clock.advance(Duration.ofHours(60));
		Instant later = t0.plus(Duration.ofHours(60));
		List<CollectionWindow> windows = service.dailyWindows(later);
		assertThat(windows).extracting(CollectionWindow::inquiryFrom)
			.containsExactly(t0, t0.plus(Duration.ofHours(24)), t0.plus(Duration.ofHours(48)));
		assertThat(windows).extracting(CollectionWindow::inquiryTo)
			.containsExactly(t0.plus(Duration.ofHours(24)), t0.plus(Duration.ofHours(48)), later);

		// 첫 구간은 성공, 둘째 구간은 원천이 오류 봉투(response가 아님)로 07을 준다 → 셋째 구간은 부르지 않는다
		expectPage(1, body(0, 1), key(t0), key(t0.plus(Duration.ofHours(24))));
		server.expect(requestTo(Matchers.startsWith(BASE_URL)))
			.andExpect(queryParam("inqryBgnDt", key(t0.plus(Duration.ofHours(24)))))
			.andRespond(withSuccess("{\"nkoneps.com.response.ResponseError\":{\"header\":{\"resultCode\":\"07\","
				+ "\"resultMsg\":\"입력범위값 초과 에러\"}}}", MediaType.APPLICATION_JSON));

		NoticeCollectionService.RunReport report = service.collectDaily();

		server.verify();
		assertThat(report.runs()).extracting(JobRun::status).containsExactly(JobRun.Status.COMPLETED, JobRun.Status.FAILED);
		JobRun failed = report.runs().getLast();
		// 오류 봉투의 결과코드를 읽어 원천 오류로 남긴다(전에는 PARSING_ERROR, 코드 없음)
		assertThat(failed.errorCode()).isEqualTo("PROVIDER_ERROR");
		assertThat(jdbc.queryForObject("""
			SELECT api_result_code FROM api_call WHERE external_api_sync_job_id = ? ORDER BY requested_at DESC LIMIT 1
			""", String.class, failed.jobId())).isEqualTo("07");
		// 다음 실행은 실패한 둘째 구간부터 다시 받는다(첫 구간은 덮었고, 셋째 구간을 먼저 덮지 않았다)
		assertThat(service.dailyWindows(later).getFirst().inquiryFrom()).isEqualTo(t0.plus(Duration.ofHours(24)));
	}

	@Test
	void 일일_수집은_마지막_관측_범위_끝부터_이어_받되_최대_보충_기간을_넘지_않는다() {
		Instant t0 = clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
		// 이전 관측 없음: 직전 24시간
		CollectionWindow first = service.dailyWindow(t0);
		assertThat(first.inquiryFrom()).isEqualTo(t0.minus(Duration.ofHours(24)));
		assertThat(first.inquiryTo()).isEqualTo(t0);
		expectPage(1, body(0, 1), key(first.inquiryFrom()), key(first.inquiryTo()));
		assertThat(service.collect(first).runs().getFirst().status()).isEqualTo(JobRun.Status.COMPLETED);
		server.verify();

		// 이틀 반 뒤(그 사이 cron이 빠짐): 기본 24시간이 아니라 마지막 관측 끝 t0부터
		Instant later = t0.plus(Duration.ofHours(60));
		CollectionWindow resumed = service.dailyWindow(later);
		assertThat(resumed.inquiryFrom()).isEqualTo(t0);
		assertThat(resumed.inquiryTo()).isEqualTo(later);
		assertThat(resumed.idempotencyKey()).isNotEqualTo(first.idempotencyKey());

		// 최종 실패 작업은 범위를 덮은 것으로 세지 않는다
		server.reset();
		server.expect(requestTo(Matchers.startsWith(BASE_URL))).andRespond(withSuccess(
			"{\"response\":{\"header\":{\"resultCode\":\"22\",\"resultMsg\":\"LIMITED\"}}}", MediaType.APPLICATION_JSON));
		assertThat(service.collect(resumed).runs().getFirst().status()).isEqualTo(JobRun.Status.FAILED);
		assertThat(service.dailyWindow(later.plus(Duration.ofHours(24))).inquiryFrom()).isEqualTo(t0);

		// 공백이 최대 보충 기간(7일)보다 길면 거기까지만
		Instant muchLater = t0.plus(Duration.ofDays(10));
		assertThat(service.dailyWindow(muchLater).inquiryFrom()).isEqualTo(muchLater.minus(Duration.ofDays(7)));
	}

	@Test
	void 서비스키가_없으면_작업을_만들지_않고_호출하지_않는다() {
		service = newService(mockedClient(), properties(2, 5), "");
		CollectionWindow window = window();

		RunReport report = service.collect(window);

		server.verify();
		assertThat(report.skipped()).isTrue();
		assertThat(report.skippedReason()).isEqualTo(NoticeCollectionService.SKIPPED_NO_SERVICE_KEY);
		assertThat(report.enqueued()).isNull();
		assertThat(jdbc.queryForObject("SELECT count(*) FROM external_api_sync_jobs WHERE idempotency_key = ?",
			Integer.class, window.idempotencyKey())).isZero();
	}

	@Test
	void 실행기_빈은_있고_정기_수집_스케줄_빈은_기본_설정에서_만들어지지_않는다() {
		assertThat(context.getBean(NoticeCollectionService.class)).isNotNull();
		assertThat(context.getBeanProvider(NoticeCollectionScheduler.class).getIfAvailable()).isNull();
		NoticeCollectionProperties properties = context.getBean(NoticeCollectionProperties.class);
		assertThat(properties.enabled()).isFalse();
		assertThat(properties.cron()).isEqualTo("0 0 3 * * *");
		assertThat(properties.zone()).isEqualTo("Asia/Seoul");
		assertThat(properties.window()).isEqualTo(Duration.ofHours(24));
	}

	private static List<RunReport> reports(List<Future<RunReport>> results) throws Exception {
		List<RunReport> reports = new ArrayList<>();
		for (Future<RunReport> result : results) {
			reports.add(result.get());
		}
		return reports;
	}

	private RestClient mockedClient() {
		DefaultUriBuilderFactory uriBuilderFactory = new DefaultUriBuilderFactory(BASE_URL);
		uriBuilderFactory.setEncodingMode(DefaultUriBuilderFactory.EncodingMode.VALUES_ONLY);
		RestClient.Builder builder = RestClient.builder().uriBuilderFactory(uriBuilderFactory)
			.requestFactory(new SimpleClientHttpRequestFactory());
		server = MockRestServiceServer.bindTo(builder).build();
		return builder.build();
	}

	@Test
	void 취소_반영이_꺼져_있어도_저장된_적_없는_취소_공고는_수집_완료를_막지_않고_ACTIVE로_남은_취소_공고는_막는다() {
		NoticeCollectionService withCancellation = newServiceWithCancellation(mockedClient(), properties(2, 5));
		String stored = no();
		String neverStored = no();
		expectPage(1, body(2, 1, item(stored, "등록공고"), item(neverStored, "취소공고")));
		expectLookups(stored);
		expectPage(2, body(2, 2));

		JobRun first = withCancellation.collect(window()).runs().getFirst();

		server.verify();
		assertThat(first.status()).as("저장된 적 없는 취소 공고는 반영할 것이 없음").isEqualTo(JobRun.Status.COMPLETED);
		assertThat(count(neverStored)).isZero();

		// 이미 ACTIVE로 저장된 공고가 취소로 바뀌었는데 취소 반영이 꺼져 있으면 ACTIVE로 남는다 → 미처리
		clock.advance(Duration.ofHours(1));
		server.reset();
		expectPage(1, body(1, 1, item(stored, "취소공고")), "202611030400", "202611040400");
		expectPage(2, body(1, 2), "202611030400", "202611040400");
		JobRun second = withCancellation.collect(new CollectionWindow(FROM.plus(Duration.ofHours(1)),
			TO.plus(Duration.ofHours(1)), "test:" + UUID.randomUUID())).runs().getFirst();

		server.verify();
		assertThat(second.status()).isEqualTo(JobRun.Status.OBSERVED);
		assertThat(status(stored)).isEqualTo("ACTIVE");
		Map<String, Object> job = job(second.jobId());
		assertThat(json(job.get("checkpoint_json"))).containsEntry("unresolved_records", 1);
		assertThat(job.get("collection_complete")).isEqualTo(false);
	}

	private NoticeCollectionService newServiceWithCancellation(RestClient client, NoticeCollectionProperties properties) {
		BidNoticeApiProperties apiProperties = new BidNoticeApiProperties(BASE_URL, "test-service-key",
			Duration.ofSeconds(3), Duration.ofSeconds(10));
		NoticePageFetcher fetcher = new NoticePageFetcher(new BidNoticeApiClient(client, apiProperties), recorder);
		NoticeLookupFetcher lookupFetcher = new NoticeLookupFetcher(new NoticeConditionApiClient(client, apiProperties),
			recorder);
		return new NoticeCollectionService(jobs, fetcher, lookupFetcher, registry, revisions, basicData, documents, jsonMapper,
			apiProperties, properties, transactionManager, clock, cancellation);
	}

	@Autowired
	a509.sai42.notice.version.NoticeCancellationService cancellation;

	private NoticeCollectionService newService(RestClient client, NoticeCollectionProperties properties,
		String serviceKey) {
		BidNoticeApiProperties apiProperties = new BidNoticeApiProperties(BASE_URL, serviceKey,
			Duration.ofSeconds(3), Duration.ofSeconds(10));
		NoticePageFetcher fetcher = new NoticePageFetcher(new BidNoticeApiClient(client, apiProperties), recorder);
		NoticeLookupFetcher lookupFetcher = new NoticeLookupFetcher(new NoticeConditionApiClient(client, apiProperties),
			recorder);
		return new NoticeCollectionService(jobs, fetcher, lookupFetcher, registry, revisions, basicData, documents, jsonMapper,
			apiProperties, properties, transactionManager, clock);
	}

	/**
	 * 정상 판정 공고마다 실행기가 목록 페이지 다음에 순서대로 부르는 조건 조회 3종(기초금액·면허제한·참가가능지역)을 정상 0건으로 응답한다.
	 * 조건 조회 자체의 검증은 NoticeCollectionLookupTest가 맡는다.
	 */
	private void expectLookups(String... noticeNos) {
		for (String noticeNo : noticeNos) {
			for (String operation : List.of("getBidPblancListInfoServcBsisAmount", "getBidPblancListInfoLicenseLimit",
				"getBidPblancListInfoPrtcptPsblRgn")) {
				server.expect(requestTo(Matchers.startsWith(BASE_URL + "/" + operation + "?")))
					.andExpect(queryParam("bidNtceNo", noticeNo)).andExpect(queryParam("pageNo", "1"))
					.andRespond(withSuccess("<response><header><resultCode>00</resultCode><resultMsg>정상</resultMsg>"
						+ "</header><body><items/><numOfRows>2</numOfRows><pageNo>1</pageNo><totalCount>0</totalCount>"
						+ "</body></response>", MediaType.APPLICATION_XML));
			}
		}
	}

	private static NoticeCollectionProperties properties(int pageSize, int maxPages) {
		return new NoticeCollectionProperties(false, null, null, Duration.ofHours(24), Duration.ofDays(7), pageSize,
			maxPages, Duration.ofMinutes(10), 2, RETRY);
	}

	private void expectPage(int pageNo, String body) {
		expectPage(pageNo, body, "202611030300", "202611040300");
	}

	// 모든 페이지가 작업에 고정한 같은 조회 범위(Asia/Seoul 분 단위)를 보내는지 함께 확인한다
	private void expectPage(int pageNo, String body, String inquiryBegin, String inquiryEnd) {
		server.expect(requestTo(Matchers.startsWith(BASE_URL + "/getBidPblancListInfoServc")))
			.andExpect(queryParam("pageNo", String.valueOf(pageNo))).andExpect(queryParam("numOfRows", "2"))
			.andExpect(queryParam("inqryBgnDt", inquiryBegin)).andExpect(queryParam("inqryEndDt", inquiryEnd))
			.andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
	}

	private static String key(Instant instant) {
		return java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmm")
			.format(instant.atZone(java.time.ZoneId.of("Asia/Seoul")));
	}

	private static CollectionWindow window() {
		return new CollectionWindow(FROM, TO, "test:" + UUID.randomUUID());
	}

	private static String no() {
		return "R26TEST" + UUID.randomUUID().toString().substring(0, 8);
	}

	private static String body(long totalCount, int pageNo, String... items) {
		return "{\"response\":{\"header\":{\"resultCode\":\"00\",\"resultMsg\":\"정상\"},\"body\":{\"items\":["
			+ String.join(",", items) + "],\"numOfRows\":2,\"pageNo\":" + pageNo + ",\"totalCount\":" + totalCount
			+ "}}}";
	}

	private static String item(String noticeNo, String kind) {
		String kindField = kind == null ? "" : ",\"ntceKindNm\":\"" + kind + "\"";
		return "{\"bidNtceNo\":\"" + noticeNo + "\",\"bidNtceOrd\":\"000\"" + kindField + ",\"bidNtceNm\":\"공고 "
			+ noticeNo + "\",\"srvceDivNm\":\"일반용역\"}";
	}

	private Map<String, Object> job(UUID id) {
		return jdbc.queryForMap("SELECT * FROM external_api_sync_jobs WHERE id = ?", id);
	}

	private Map<String, Object> row(String noticeNo) {
		return jdbc.queryForMap("SELECT * FROM opportunity WHERE source_system = 'G2B' AND source_record_key = ?",
			noticeNo);
	}

	private String status(String noticeNo) {
		return (String) row(noticeNo).get("record_status");
	}

	private int count(String noticeNo) {
		return jdbc.queryForObject(
			"SELECT count(*) FROM opportunity WHERE source_system = 'G2B' AND source_record_key = ?", Integer.class,
			noticeNo);
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> json(Object pgObject) {
		return jsonMapper.readValue(pgObject.toString(), Map.class);
	}
}

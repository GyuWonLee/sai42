package a509.sai42.notice.collection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.queryParam;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.DefaultUriBuilderFactory;

import a509.sai42.integration.procurement.notice.BidNoticeApiClient;
import a509.sai42.integration.procurement.notice.BidNoticeApiProperties;
import a509.sai42.integration.procurement.notice.NoticeConditionApiClient;
import a509.sai42.integration.support.ApiCallRecorder;
import a509.sai42.notice.attachment.NoticeAttachmentInventory;
import a509.sai42.notice.attachment.NoticeDocumentRegistrar;
import a509.sai42.notice.basic.NoticeBasicDataWriter;
import a509.sai42.notice.collection.NoticeCollectionService.CollectionWindow;
import a509.sai42.notice.collection.NoticeCollectionService.JobRun;
import a509.sai42.notice.version.NoticeCanonicalJson;
import a509.sai42.notice.version.NoticeCanonicalPayload;
import a509.sai42.notice.version.NoticeInputComponents;
import a509.sai42.notice.version.NoticeRevisionWriter;
import a509.sai42.notice.version.OpportunityRegistry;
import a509.sai42.support.IntegrationTest;
import a509.sai42.support.MutableClock;
import tools.jackson.databind.json.JsonMapper;

/**
 * 실제 수집 서비스({@link NoticeCollectionService})로 정상 판정 → 조건 조회 3종(트랜잭션 밖) → 002 → 003 DRAFT·015 seq=1 →
 * 024·025 저장을 검증한다. 원천 API는 MockRestServiceServer(목록 JSON·조건 조회 XML), DB는 실제 PostgreSQL. 실제 원천 호출 없음.
 * 목록 항목은 실호출 고정 자료 첫 공고(공고번호만 바꿈), 조건 조회는 75 공식 예제·실호출 고정 자료다.
 */
@IntegrationTest
@Import(MutableClock.Config.class)
class NoticeCollectionRevisionStorageTest {

	private static final String BASE_URL = "https://apis.data.go.kr/1230000/ad/BidPublicInfoService";
	private static final Instant FROM = Instant.parse("2026-11-03T18:00:00Z");
	private static final Instant TO = Instant.parse("2026-11-04T18:00:00Z");
	private static final String BASIS = "getBidPblancListInfoServcBsisAmount";
	private static final String LICENSE = "getBidPblancListInfoLicenseLimit";
	private static final String REGION = "getBidPblancListInfoPrtcptPsblRgn";
	private static final String EMPTY_XML = lookupXml(0, 1);

	@MockitoSpyBean
	NoticeBasicDataWriter basicData;

	@Autowired
	NoticeSyncJobService jobs;

	@Autowired
	ApiCallRecorder recorder;

	@Autowired
	OpportunityRegistry registry;

	@Autowired
	NoticeRevisionWriter revisions;

	@MockitoSpyBean
	NoticeDocumentRegistrar documents;

	@Autowired
	PlatformTransactionManager transactionManager;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	JsonMapper jsonMapper;

	@Autowired
	MutableClock clock;

	@Autowired
	NoticeAttachmentInventory inventory;

	@Autowired
	org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate namedJdbc;

	@Autowired
	a509.sai42.notice.basic.NoticeRestrictionWriter restrictionWriter;

	MockRestServiceServer server;
	NoticeCollectionService service;
	a509.sai42.notice.basic.NoticeRestrictionBackfillRunner backfill;

	@BeforeEach
	void setUp() {
		clock.reset();
		jdbc.update("""
			DELETE FROM api_call WHERE external_api_sync_job_id IN (
			    SELECT id FROM external_api_sync_jobs WHERE job_type = 'NOTICE' AND domain_code = ?)
			""", NoticeCollectionService.DOMAIN_CODE);
		jdbc.update("DELETE FROM external_api_sync_jobs WHERE job_type = 'NOTICE' AND domain_code = ?",
			NoticeCollectionService.DOMAIN_CODE);
		DefaultUriBuilderFactory uriBuilderFactory = new DefaultUriBuilderFactory(BASE_URL);
		uriBuilderFactory.setEncodingMode(DefaultUriBuilderFactory.EncodingMode.VALUES_ONLY);
		RestClient.Builder builder = RestClient.builder().uriBuilderFactory(uriBuilderFactory)
			.requestFactory(new SimpleClientHttpRequestFactory());
		server = MockRestServiceServer.bindTo(builder).build();
		RestClient client = builder.build();
		BidNoticeApiProperties apiProperties = new BidNoticeApiProperties(BASE_URL, "test-service-key",
			Duration.ofSeconds(3), Duration.ofSeconds(10));
		NoticePageFetcher fetcher = new NoticePageFetcher(new BidNoticeApiClient(client, apiProperties), recorder, clock,
			Duration.ofDays(30));
		NoticeLookupFetcher lookupFetcher = new NoticeLookupFetcher(new NoticeConditionApiClient(client, apiProperties),
			recorder);
		// 목록·조건 조회 페이지 크기 2, 최대 5페이지
		NoticeCollectionProperties properties = new NoticeCollectionProperties(false, null, null, Duration.ofHours(24),
			Duration.ofDays(7), 2, 5, Duration.ofMinutes(10), 2, Duration.ofMinutes(10));
		service = new NoticeCollectionService(jobs, fetcher, lookupFetcher, registry, revisions, basicData, documents, jsonMapper,
			apiProperties, properties, transactionManager, clock);
		backfill = new a509.sai42.notice.basic.NoticeRestrictionBackfillRunner(namedJdbc, lookupFetcher, restrictionWriter,
			transactionManager);
	}

	@AfterEach
	void tearDown() {
		reset(basicData, documents);
	}

	@Test
	void 세_조회가_모두_정상이면_COLLECTED_해시와_원천_위치로_저장되고_기관_금액은_원문_그대로다() throws Exception {
		Map<String, Object> item = fixtureItem();
		String noticeNo = (String) item.get("bidNtceNo");
		String basis = sample("service-base-amount-official-example.xml");
		String license = sample("license-limit-official-example.xml");
		String region = sample("participable-region-official-example.xml");

		JobRun run = collect(item, basis, license, region);

		assertThat(run.status()).isEqualTo(JobRun.Status.COMPLETED);
		assertCounts(noticeNo, 1, 1, 2, 3);
		Map<String, Object> revision = revisions(noticeNo).getFirst();
		assertThat(revision.get("revision_status")).isEqualTo("DRAFT");
		assertThat(revision.get("notice_title")).isEqualTo(item.get("bidNtceNm"));
		assertThat(revision.get("schema_version")).isEqualTo(NoticeInputComponents.SCHEMA_G2B_SERVC_V1);
		assertThat(revision.get("structure_version")).isEqualTo(NoticeCanonicalPayload.STRUCTURE_G2B_SERVC_V2);
		assertThat(revision.get("collection_status")).isEqualTo("RUNNING");

		Map<String, Object> components = json(revision.get("input_components_json"));
		assertThat(revision.get("input_hash")).isEqualTo(NoticeCanonicalJson.sha256Hex(components));
		Map<String, Object> parts = parts(components);
		assertThat(parts.get("list_item")).isEqualTo(collected(NoticeInputComponents.listItemSha256(item)));
		assertThat(parts.get("basis_amount")).isEqualTo(collected(NoticeInputComponents.lookupSha256(xmlItems(basis))));
		assertThat(parts.get("license_limit")).isEqualTo(collected(NoticeInputComponents.lookupSha256(xmlItems(license))));
		assertThat(parts.get("participation_region"))
			.isEqualTo(collected(NoticeInputComponents.lookupSha256(xmlItems(region))));

		// 원천 위치: 목록 항목 식별 필드 2개 + 조건 조회 페이지 호출 3개(각 041 성공 행)
		List<Map<String, Object>> refs = jsonList(revision.get("input_source_refs_json"));
		assertThat(refs).hasSize(5);
		for (String operation : List.of(BASIS, LICENSE, REGION)) {
			Map<String, Object> ref = refs.stream().filter(r -> operation.equals(r.get("operation_name"))).findFirst()
				.orElseThrow();
			assertThat(ref).containsEntry("record_locator", "/response/body").containsEntry("page_no", 1);
			assertThat(jdbc.queryForObject("SELECT call_status FROM api_call WHERE id = ?::uuid", String.class,
				ref.get("api_call_id"))).isEqualTo("SUCCESS_WITH_DATA");
		}
		UUID revisionId = (UUID) revision.get("id");
		assertThat(organizationName(revisionId, "NOTICE_AGENCY")).isEqualTo(item.get("ntceInsttNm"));
		assertThat(organizationName(revisionId, "DEMAND_AGENCY")).isEqualTo(item.get("dminsttNm"));
		assertThat(amountRaw(revisionId, "ESTIMATED_PRICE")).isEqualTo(item.get("presmptPrce"));
		assertThat(amountRaw(revisionId, "ALLOCATED_BUDGET")).isEqualTo(item.get("asignBdgtAmt"));
		assertThat(amountRaw(revisionId, "VAT")).isEqualTo(item.get("VAT"));
		assertThat(outboxCount(noticeNo)).as("DRAFT 단계 139 없음").isZero();
	}

	@Test
	void 정상_0건은_EMPTY이고_실호출_빈_응답_형태도_같다() throws Exception {
		Map<String, Object> item = fixtureItem();
		String noticeNo = (String) item.get("bidNtceNo");

		collect(item, sample("service-base-amount-live-empty-items-element.xml"), EMPTY_XML,
			sample("participable-region-live-no-items-element.xml"));

		Map<String, Object> parts = parts(json(revisions(noticeNo).getFirst().get("input_components_json")));
		for (String key : List.of("basis_amount", "license_limit", "participation_region")) {
			assertThat(parts.get(key)).as(key).isEqualTo(status("EMPTY"));
		}
		assertCounts(noticeNo, 1, 1, 2, 3);
	}

	@Test
	void 재시도_불가_조회_실패는_정상_0건으로_저장하지_않고_페이지를_롤백하며_041은_남긴다() throws Exception {
		Map<String, Object> item = fixtureItem();
		String noticeNo = (String) item.get("bidNtceNo");
		expectList(item);
		expectLookup(BASIS, noticeNo, 1, EMPTY_XML);
		// 결과코드 03(No Data)은 75 클라이언트가 재시도 불가 PROVIDER_ERROR로 분류한다
		expectLookup(LICENSE, noticeNo, 1, "<response><header><resultCode>03</resultCode><resultMsg>No Data</resultMsg>"
			+ "</header></response>");

		JobRun run = service.collect(window()).runs().getFirst();

		server.verify();
		assertThat(run.status()).isEqualTo(JobRun.Status.FAILED);
		assertThat(run.errorCode()).isEqualTo("PROVIDER_ERROR");
		assertNothingStored(noticeNo, run.jobId());
		// 041이 남는지가 검증 대상이다. 같은 시각에 기록된 행은 id(UUIDv7)가 같은 밀리초 안에서 단조 증가하지 않아
		// requested_at·id 정렬 순서가 실행마다 달라질 수 있으므로 순서와 무관하게 비교한다
		assertThat(jdbc.queryForList("SELECT operation_name, call_status FROM api_call WHERE external_api_sync_job_id = ?",
			run.jobId())).extracting(r -> r.get("operation_name") + ":" + r.get("call_status"))
			.containsExactlyInAnyOrder("getBidPblancListInfoServc:SUCCESS_WITH_DATA", BASIS + ":SUCCESS_EMPTY",
				LICENSE + ":PROVIDER_ERROR");
	}

	@Test
	void 재시도_가능_조회_실패는_작업을_재대기로_두고_재시도하면_같은_페이지부터_한_번만_저장한다() throws Exception {
		Map<String, Object> item = fixtureItem();
		String noticeNo = (String) item.get("bidNtceNo");
		CollectionWindow window = window();
		expectList(item);
		server.expect(requestTo(Matchers.startsWith(BASE_URL + "/" + BASIS + "?"))).andRespond(withServerError());

		JobRun first = service.collect(window).runs().getFirst();

		server.verify();
		assertThat(first.status()).isEqualTo(JobRun.Status.REQUEUED);
		assertNothingStored(noticeNo, first.jobId());

		clock.advance(Duration.ofMinutes(11));
		server.reset();
		expectList(item);
		expectLookups(noticeNo, EMPTY_XML, EMPTY_XML, EMPTY_XML);
		expectEmptyPage(2);
		JobRun retried = service.collect(window).runs().getFirst();

		server.verify();
		assertThat(retried.jobId()).isEqualTo(first.jobId());
		assertThat(retried.status()).isEqualTo(JobRun.Status.COMPLETED);
		assertCounts(noticeNo, 1, 1, 2, 3);
	}

	@Test
	void 조건_조회가_여러_페이지면_모두_받아_한_해시로_묶고_페이지마다_원천_위치를_남긴다() throws Exception {
		Map<String, Object> item = fixtureItem();
		String noticeNo = (String) item.get("bidNtceNo");
		Map<String, String> l1 = license(noticeNo, "1", "업종A/0001");
		Map<String, String> l2 = license(noticeNo, "2", "업종B/0002");
		Map<String, String> l3 = license(noticeNo, "3", "업종A/0001");
		expectList(item);
		expectLookup(BASIS, noticeNo, 1, EMPTY_XML);
		expectLookup(LICENSE, noticeNo, 1, lookupXml(3, 1, l1, l2));
		expectLookup(LICENSE, noticeNo, 2, lookupXml(3, 2, l3));
		expectLookup(REGION, noticeNo, 1, EMPTY_XML);
		expectEmptyPage(2);

		service.collect(window());

		server.verify();
		Map<String, Object> revision = revisions(noticeNo).getFirst();
		// 페이지·응답 순서와 무관하게 모든 item을 정렬해 해시한다
		assertThat(parts(json(revision.get("input_components_json"))).get("license_limit"))
			.isEqualTo(collected(NoticeInputComponents.lookupSha256(List.of(l3, l2, l1))));
		assertThat(jsonList(revision.get("input_source_refs_json"))).filteredOn(r -> LICENSE.equals(r.get("operation_name")))
			.extracting(r -> r.get("page_no")).containsExactly(1, 2);
	}

	@Test
	void 페이지_사이에_전체_건수가_바뀌면_재시도_가능으로_닫고_재시도에서_한_번만_저장한다() throws Exception {
		Map<String, Object> item = fixtureItem();
		String noticeNo = (String) item.get("bidNtceNo");
		CollectionWindow window = window();
		expectList(item);
		expectLookup(BASIS, noticeNo, 1, EMPTY_XML);
		expectLookup(LICENSE, noticeNo, 1, lookupXml(3, 1, license(noticeNo, "1", "A"), license(noticeNo, "2", "B")));
		expectLookup(LICENSE, noticeNo, 2, lookupXml(2, 2, license(noticeNo, "3", "C")));

		JobRun first = service.collect(window).runs().getFirst();

		server.verify();
		assertThat(first.status()).isEqualTo(JobRun.Status.REQUEUED);
		assertThat(first.errorCode()).isEqualTo(NoticeLookupFetcher.LookupIncompleteException.COUNT_CHANGED);
		assertNothingStored(noticeNo, first.jobId());

		clock.advance(Duration.ofMinutes(11));
		server.reset();
		expectList(item);
		expectLookup(BASIS, noticeNo, 1, EMPTY_XML);
		expectLookup(LICENSE, noticeNo, 1, lookupXml(2, 1, license(noticeNo, "1", "A"), license(noticeNo, "2", "B")));
		expectLookup(REGION, noticeNo, 1, EMPTY_XML);
		expectEmptyPage(2);
		JobRun retried = service.collect(window).runs().getFirst();

		server.verify();
		assertThat(retried.jobId()).isEqualTo(first.jobId());
		assertThat(retried.status()).isEqualTo(JobRun.Status.COMPLETED);
		assertCounts(noticeNo, 1, 1, 2, 3);
		assertThat(documentCounts(noticeNo)).containsExactly(2, 2);
	}

	@Test
	void 최대_페이지까지_받아도_전체_건수에_못_미치면_재시도_불가로_닫고_저장하지_않는다() throws Exception {
		Map<String, Object> item = fixtureItem();
		String noticeNo = (String) item.get("bidNtceNo");
		expectList(item);
		expectLookup(BASIS, noticeNo, 1, EMPTY_XML);
		for (int page = 1; page <= 5; page++) {
			expectLookup(LICENSE, noticeNo, page, lookupXml(11, page, license(noticeNo, page + "a", "A"),
				license(noticeNo, page + "b", "B")));
		}

		JobRun run = service.collect(window()).runs().getFirst();

		server.verify();
		assertThat(run.status()).isEqualTo(JobRun.Status.FAILED);
		assertThat(run.errorCode()).isEqualTo(NoticeLookupFetcher.LookupIncompleteException.PAGE_LIMIT_EXCEEDED);
		assertNothingStored(noticeNo, run.jobId());
		assertThat(jdbc.queryForObject("SELECT count(*) FROM api_call WHERE external_api_sync_job_id = ? AND operation_name = ?",
			Integer.class, run.jobId(), LICENSE)).isEqualTo(5);
	}

	@Test
	void 파일명과_URL이_모두_있는_규격서만_006_PENDING과_032_연결로_원문_그대로_등록한다() throws Exception {
		Map<String, Object> item = fixtureItem();
		String noticeNo = (String) item.get("bidNtceNo");
		item.put("ntceSpecFileNm3", "  공백 포함 이름.pdf ");
		item.put("ntceSpecDocUrl3", " https://www.g2b.go.kr/file?seq=3 ");
		item.put("ntceSpecFileNm4", "파일명만.hwp");
		item.put("ntceSpecDocUrl5", "https://www.g2b.go.kr/file?seq=5");

		collect(item, EMPTY_XML, EMPTY_XML, EMPTY_XML);

		UUID revisionId = (UUID) revisions(noticeNo).getFirst().get("id");
		String listCall = (String) jsonList(revisions(noticeNo).getFirst().get("input_source_refs_json")).stream()
			.filter(r -> "getBidPblancListInfoServc".equals(r.get("operation_name"))).findFirst().orElseThrow()
			.get("api_call_id");
		List<Map<String, Object>> docs = jdbc.queryForList(
			"SELECT * FROM document WHERE opportunity_revision_id = ? ORDER BY source_document_key", revisionId);
		// 파일명만(4)·URL만(5)은 등록하지 않는다. 표준 공고서는 대체 이름으로 등록한다(2026-11-05)
		assertThat(docs).extracting(d -> d.get("source_document_key")).containsExactly("ntceSpecDocUrl1", "ntceSpecDocUrl3", "stdNtceDocUrl");
		Map<String, Object> first = docs.get(0);
		assertThat(first.get("document_role")).isEqualTo("SPECIFICATION_ATTACHMENT");
		assertThat(first.get("original_name")).isEqualTo(item.get("ntceSpecFileNm1"));
		assertThat(first.get("source_url")).isEqualTo(item.get("ntceSpecDocUrl1"));
		assertThat(first.get("download_status")).isEqualTo("PENDING");
		assertThat(first.get("extraction_status")).isEqualTo("NOT_STARTED");
		assertThat(first.get("document_status")).isEqualTo("ACTIVE");
		assertThat(first.get("stored_object_id")).isNull();
		List<Map<String, Object>> refs = jsonList(first.get("source_refs_json"));
		assertThat(refs).extracting(r -> r.get("source_field_path")).containsExactly("/ntceSpecDocUrl1", "/ntceSpecFileNm1");
		assertThat(refs).allSatisfy(r -> {
			assertThat(r.get("api_call_id")).isEqualTo(listCall);
			assertThat(r.get("record_locator")).isEqualTo("/response/body/items/0");
		});
		// 앞뒤 공백까지 원문 그대로
		Map<String, Object> third = docs.get(1);
		assertThat(third.get("original_name")).isEqualTo("  공백 포함 이름.pdf ");
		assertThat(third.get("source_url")).isEqualTo(" https://www.g2b.go.kr/file?seq=3 ");

		List<Map<String, Object>> links = jdbc.queryForList(
			"SELECT * FROM notice_attachment WHERE opportunity_revision_id = ? ORDER BY canonical_item_id", revisionId);
		assertThat(links).extracting(l -> l.get("canonical_item_id"))
			.containsExactly("attachment/SPECIFICATION_ATTACHMENT/1", "attachment/SPECIFICATION_ATTACHMENT/3",
				"attachment/STANDARD_NOTICE/0");
		assertThat(links.get(0)).containsEntry("document_id", first.get("id")).containsEntry("source_attachment_no", "1")
			.containsEntry("attachment_role", "SPECIFICATION_ATTACHMENT")
			.containsEntry("original_name", item.get("ntceSpecFileNm1")).containsEntry("source_url", item.get("ntceSpecDocUrl1"));
		assertThat(links.get(0).get("source_document_division")).isNull();
		assertThat(links.get(1)).containsEntry("document_id", third.get("id")).containsEntry("source_attachment_no", "3")
			.containsEntry("original_name", "  공백 포함 이름.pdf ");

		// 같은 입력 재수집: 006·032 중복 없음, 같은 행 유지
		collect(item, EMPTY_XML, EMPTY_XML, EMPTY_XML);
		assertThat(documentCounts(noticeNo)).containsExactly(3, 3);
		assertThat(jdbc.queryForList("SELECT id FROM document WHERE opportunity_revision_id = ? ORDER BY source_document_key",
			UUID.class, revisionId)).containsExactly((UUID) first.get("id"), (UUID) third.get("id"), (UUID) docs.get(2).get("id"));
	}

	@Test
	void 수집한_목록_원문이_041에_남아_손대지_않아도_첨부_목록_대조가_완료로_판정된다() throws Exception {
		// 회귀(2026-11-05 로컬 실호출): 원문을 NOT_STORED로 두면 대조가 RAW_ITEM_MISSING이 되어 어떤 공고도 FINALIZED가 못 된다
		Map<String, Object> item = fixtureItem();
		String noticeNo = (String) item.get("bidNtceNo");

		collect(item, EMPTY_XML, EMPTY_XML, EMPTY_XML);

		UUID revisionId = (UUID) revisions(noticeNo).getFirst().get("id");
		String listCall = (String) jsonList(revisions(noticeNo).getFirst().get("input_source_refs_json")).stream()
			.filter(r -> "getBidPblancListInfoServc".equals(r.get("operation_name"))).findFirst().orElseThrow()
			.get("api_call_id");
		Map<String, Object> call = jdbc.queryForMap("""
			SELECT response_availability, response_format, response_text IS NOT NULL AS has_text, response_hash,
			       retention_until FROM api_call WHERE id = ?::uuid
			""", listCall);
		assertThat(call).containsEntry("response_availability", "AVAILABLE").containsEntry("response_format", "json")
			.containsEntry("has_text", true);
		assertThat(call.get("response_hash")).isNotNull();
		assertThat(((Timestamp) call.get("retention_until")).toInstant()).isAfter(clock.instant());

		NoticeAttachmentInventory.Result result = inventory.check(revisionId);
		assertThat(result.issues()).isEmpty();
		assertThat(result.complete()).isTrue();
	}

	@Test
	void 문서_등록이_실패하면_002_003_015_기관_금액_006_032와_checkpoint가_모두_롤백된다() throws Exception {
		Map<String, Object> item = fixtureItem();
		String noticeNo = (String) item.get("bidNtceNo");
		new TransactionTemplate(transactionManager).executeWithoutResult(status ->
			doThrow(new IllegalStateException("문서 등록 실패")).when(documents).register(any(), any(), any(), anyInt()));
		expectList(item);
		expectLookups(noticeNo, EMPTY_XML, EMPTY_XML, EMPTY_XML);

		JobRun run = service.collect(window()).runs().getFirst();

		server.verify();
		assertThat(run.status()).isEqualTo(JobRun.Status.REQUEUED);
		assertThat(run.errorCode()).isEqualTo(NoticeCollectionService.COLLECTOR_ERROR);
		assertNothingStored(noticeNo, run.jobId());
		assertThat(documentCounts(noticeNo)).containsExactly(0, 0);
	}

	@Test
	void 같은_입력을_다시_수집하면_어떤_행도_늘거나_바뀌지_않는다() throws Exception {
		Map<String, Object> item = fixtureItem();
		String noticeNo = (String) item.get("bidNtceNo");
		String license = sample("license-limit-live-single.xml");
		collect(item, EMPTY_XML, license, EMPTY_XML);
		Map<String, Object> before = revisions(noticeNo).getFirst();

		JobRun again = collect(item, EMPTY_XML, license, EMPTY_XML);

		assertThat(again.counts().registeredUpdated()).isEqualTo(1);
		assertCounts(noticeNo, 1, 1, 2, 3);
		Map<String, Object> after = revisions(noticeNo).getFirst();
		assertThat(after.get("id")).isEqualTo(before.get("id"));
		assertThat(after.get("input_hash")).isEqualTo(before.get("input_hash"));
		assertThat(after.get("input_source_refs_json").toString()).isEqualTo(before.get("input_source_refs_json").toString());
	}

	@Test
	void 조건_조회_결과만_바뀌면_최신_DRAFT의_입력_구성_input_hash_원천_위치를_같은_TX에서_갱신한다() throws Exception {
		Map<String, Object> item = fixtureItem();
		String noticeNo = (String) item.get("bidNtceNo");
		collect(item, EMPTY_XML, EMPTY_XML, EMPTY_XML);
		Map<String, Object> before = revisions(noticeNo).getFirst();

		String license = sample("license-limit-live-single.xml");
		JobRun changed = collect(item, EMPTY_XML, license, EMPTY_XML);

		assertThat(changed.status()).isEqualTo(JobRun.Status.COMPLETED);
		List<Map<String, Object>> versions = revisions(noticeNo);
		assertThat(versions).hasSize(1);
		Map<String, Object> after = versions.getFirst();
		assertThat(after.get("id")).isEqualTo(before.get("id"));
		assertThat(after.get("input_hash")).isNotEqualTo(before.get("input_hash"));
		Map<String, Object> components = json(after.get("input_components_json"));
		assertThat(after.get("input_hash")).isEqualTo(NoticeCanonicalJson.sha256Hex(components));
		assertThat(parts(components).get("license_limit"))
			.isEqualTo(collected(NoticeInputComponents.lookupSha256(xmlItems(license))));
		assertThat(after.get("input_source_refs_json").toString())
			.isNotEqualTo(before.get("input_source_refs_json").toString());
		// canonical·하위 행·초기 품질 기록은 그대로
		assertThat(after.get("canonical_hash")).isEqualTo(before.get("canonical_hash"));
		assertCounts(noticeNo, 1, 1, 2, 3);
		assertThat(documentCounts(noticeNo)).containsExactly(2, 2);
		assertThat(outboxCount(noticeNo)).isZero();
	}

	@Test
	void 최신_버전이_FINALIZED면_조건_조회_결과가_바뀌어도_고치지_않고_새_DRAFT를_만든다() throws Exception {
		Map<String, Object> item = fixtureItem();
		String noticeNo = (String) item.get("bidNtceNo");
		collect(item, EMPTY_XML, EMPTY_XML, EMPTY_XML);
		Map<String, Object> finalized = revisions(noticeNo).getFirst();
		// 테스트 준비: 최종화 조건은 미합의라 상태만 직접 바꾼다(139·최종화 경로 아님)
		jdbc.update("UPDATE opportunity_revision SET revision_status = 'FINALIZED', finalized_at = ? WHERE id = ?",
			Timestamp.from(TO), finalized.get("id"));

		collect(item, EMPTY_XML, sample("license-limit-live-single.xml"), EMPTY_XML);

		List<Map<String, Object>> versions = revisions(noticeNo);
		assertThat(versions).hasSize(2);
		assertThat(versions.get(0).get("revision_status")).isEqualTo("FINALIZED");
		assertThat(versions.get(0).get("input_hash")).isEqualTo(finalized.get("input_hash"));
		assertThat(versions.get(0).get("input_components_json").toString())
			.isEqualTo(finalized.get("input_components_json").toString());
		assertThat(versions.get(1).get("revision_status")).isEqualTo("DRAFT");
		assertThat(versions.get(1).get("revision_no")).isEqualTo(2L);
		assertCounts(noticeNo, 2, 2, 4, 6);
		// 새 DRAFT는 자기 문서 행을 갖고, FINALIZED 버전의 문서 행은 그대로다
		assertThat(documentCounts(noticeNo)).containsExactly(4, 4);
	}

	@Test
	void 목록_원문이_바뀌면_새_DRAFT를_만들고_이전_DRAFT는_그대로_둔다() throws Exception {
		Map<String, Object> item = fixtureItem();
		String noticeNo = (String) item.get("bidNtceNo");
		collect(item, EMPTY_XML, EMPTY_XML, EMPTY_XML);
		Map<String, Object> changed = new LinkedHashMap<>(item);
		changed.put("presmptPrce", "190000000");

		collect(changed, EMPTY_XML, EMPTY_XML, EMPTY_XML);

		List<Map<String, Object>> versions = revisions(noticeNo);
		assertThat(versions).extracting(row -> row.get("revision_no")).containsExactly(1L, 2L);
		assertThat(amountRaw((UUID) versions.get(0).get("id"), "ESTIMATED_PRICE")).isEqualTo(item.get("presmptPrce"));
		assertThat(amountRaw((UUID) versions.get(1).get("id"), "ESTIMATED_PRICE")).isEqualTo("190000000");
		assertCounts(noticeNo, 2, 2, 4, 6);
	}

	@Test
	void 정정_차수_없이_등록_마감만_바뀌어도_새_버전에_새_등록_마감이_남고_이전_버전_값은_그대로다() throws Exception {
		// BE3 리뷰: 등록 마감은 canonical_hash에서 빠지지만 버전 식별(input_hash)은 목록 항목 원문 전체 해시라 바뀐다
		Map<String, Object> item = fixtureItem();
		item.put("bidQlfctRgstDt", "2026-11-20 18:00:00");
		String noticeNo = (String) item.get("bidNtceNo");
		collect(item, EMPTY_XML, EMPTY_XML, EMPTY_XML);
		Map<String, Object> first = revisions(noticeNo).getFirst();
		jdbc.update("UPDATE opportunity_revision SET revision_status = 'FINALIZED', finalized_at = ? WHERE id = ?",
			Timestamp.from(TO), first.get("id"));
		Map<String, Object> changed = new LinkedHashMap<>(item);
		changed.put("bidQlfctRgstDt", "2026-11-25 18:00:00");

		collect(changed, EMPTY_XML, EMPTY_XML, EMPTY_XML);

		List<Map<String, Object>> versions = revisions(noticeNo);
		assertThat(versions).extracting(row -> row.get("revision_no")).containsExactly(1L, 2L);
		assertThat(versions.get(1).get("source_notice_order")).isEqualTo(versions.get(0).get("source_notice_order"));
		assertThat(versions.get(1).get("canonical_hash")).isEqualTo(versions.get(0).get("canonical_hash"));
		assertThat(versions.get(1).get("input_hash")).isNotEqualTo(versions.get(0).get("input_hash"));
		assertThat(registrationRaw((UUID) versions.get(0).get("id"))).isEqualTo("2026-11-20 18:00:00");
		assertThat(registrationRaw((UUID) versions.get(1).get("id"))).isEqualTo("2026-11-25 18:00:00");
		// 게시일(bidNtceDt)은 버전마다 003 notice_published_at에 고정된다(원문 보관 만료와 무관)
		Instant published = a509.sai42.notice.basic.NoticeBasicDataWriter.parseG2bDateTime((String) item.get("bidNtceDt"))
			.orElseThrow();
		assertThat(versions).extracting(row -> ((Timestamp) row.get("notice_published_at")).toInstant())
			.containsExactly(published, published);
	}

	@Autowired
	a509.sai42.notice.version.NoticePublishedAtBackfillRunner publishedAtBackfill;

	@Test
	void 게시일_고정_전_버전은_봉인된_목록_원문으로_채우고_있는_값은_바꾸지_않는다() throws Exception {
		Map<String, Object> item = fixtureItem();
		String noticeNo = (String) item.get("bidNtceNo");
		collect(item, EMPTY_XML, EMPTY_XML, EMPTY_XML);
		Map<String, Object> version = revisions(noticeNo).getFirst();
		UUID id = (UUID) version.get("id");
		Instant expected = ((Timestamp) version.get("notice_published_at")).toInstant();
		// 고정 전에 만든 확정 버전을 흉내: 확정하고 게시일을 비운다
		jdbc.update("""
			UPDATE opportunity_revision SET revision_status = 'FINALIZED', finalized_at = ?, notice_published_at = NULL
			WHERE id = ?""", Timestamp.from(TO), id);
		String inputHash = (String) version.get("input_hash");

		var summary = publishedAtBackfill.runOnce(500, 100_000);

		Map<String, Object> after = revisions(noticeNo).getFirst();
		assertThat(((Timestamp) after.get("notice_published_at")).toInstant()).isEqualTo(expected);
		assertThat(after.get("input_hash")).isEqualTo(inputHash);
		assertThat(after.get("canonical_hash")).isEqualTo(version.get("canonical_hash"));
		assertThat(summary.filled()).isGreaterThanOrEqualTo(1);

		// 이미 있는 값은 다시 돌려도 그대로
		// 원문을 찾을 수 없으면(보관 만료) 채우지 않는다
		String listCall = (String) jsonList(version.get("input_source_refs_json")).stream()
			.filter(r -> "getBidPblancListInfoServc".equals(r.get("operation_name"))).findFirst().orElseThrow()
			.get("api_call_id");
		jdbc.update("UPDATE opportunity_revision SET notice_published_at = NULL WHERE id = ?", id);
		assertThat(recorder.discardResponse(UUID.fromString(listCall))).isTrue();
		assertThat(publishedAtBackfill.runOnce(500, 100_000).unavailable()).isGreaterThanOrEqualTo(1);
		assertThat(revisions(noticeNo).getFirst().get("notice_published_at")).isNull();
		jdbc.update("UPDATE opportunity_revision SET notice_published_at = ? WHERE id = ?",
			Timestamp.from(Instant.parse("2020-01-01T00:00:00Z")), id);
		publishedAtBackfill.runOnce(500, 100_000);
		assertThat(((Timestamp) revisions(noticeNo).getFirst().get("notice_published_at")).toInstant())
			.isEqualTo(Instant.parse("2020-01-01T00:00:00Z"));
	}

	@Test
	void 게시일_채우기는_앞쪽의_채울_수_없는_행에_막히지_않고_실행_간_커서로_뒤쪽까지_간다() throws Exception {
		// BE3 재리뷰 P2: 한도가 작아도 채울 수 없는 행(원문 없음)을 지나 뒤쪽의 채울 수 있는 버전에 도달해야 한다
		for (int i = 0; i < 3; i++) {
			// 원문이 없는 버전(목록 항목 위치 없음) — 채울 수 없다
			UUID notice = a509.sai42.common.entity.IdGenerator.newId();
			String key = "R26PB" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
			jdbc.update("""
				INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
				                         opportunity_kind, unit_type, source_record_key, source_unit_key)
				VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
				""", notice, key, Timestamp.from(TO), Timestamp.from(TO), key);
			UUID rev = a509.sai42.common.entity.IdGenerator.newId();
			jdbc.update("""
				INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
				    schema_version, structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
				    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
				    revision_status)
				VALUES (?, ?, 1, '000', '원문 없음', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
				        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
				        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
				        'NOT_READY', 1, 'UNKNOWN', 'DRAFT')
				""", rev, notice, "in-" + rev, "cn-" + rev);
		}
		// 채울 수 있는 버전(가장 나중에 만들어 id 순서상 뒤쪽)
		Map<String, Object> item = fixtureItem();
		String noticeNo = (String) item.get("bidNtceNo");
		collect(item, EMPTY_XML, EMPTY_XML, EMPTY_XML);
		UUID target = (UUID) revisions(noticeNo).getFirst().get("id");
		jdbc.update("UPDATE opportunity_revision SET notice_published_at = NULL WHERE id = ?", target);
		Integer pending = jdbc.queryForObject("SELECT count(*) FROM opportunity_revision WHERE notice_published_at IS NULL",
			Integer.class);
		assertThat(pending).isGreaterThan(3);

		// 한 번에 1건만 보는 작은 한도로 반복: 비어 있는 행 수만큼 돌면 반드시 target에 도달한다
		boolean filled = false;
		for (int run = 0; run <= pending && !filled; run++) {
			publishedAtBackfill.runOnce(1, 1);
			filled = jdbc.queryForObject("SELECT notice_published_at IS NOT NULL FROM opportunity_revision WHERE id = ?",
				Boolean.class, target);
		}
		assertThat(filled).as("작은 한도에서도 뒤쪽 버전을 채운다").isTrue();

		// 남은 바퀴를 끝내 커서를 처음으로 돌려 둔다(같은 빈을 쓰는 다른 시험이 처음부터 보게)
		for (int run = 0; run <= pending + 1; run++) {
			if (publishedAtBackfill.runOnce(500, 100_000).passCompleted()) {
				break;
			}
		}
	}

	private String registrationRaw(UUID revisionId) {
		return jdbc.queryForObject("""
			SELECT schedule_raw FROM opportunity_deadlines
			WHERE opportunity_revision_id = ? AND source_schedule_key = 'bidQlfctRgstDt'""", String.class, revisionId);
	}

	@Test
	@SuppressWarnings("unchecked")
	void 면허_제한은_그룹_항목_허용_업종으로_지역은_순번별로_DRAFT에_저장한다() throws Exception {
		Map<String, Object> item = fixtureItem();
		String noticeNo = (String) item.get("bidNtceNo");

		collect(item, EMPTY_XML, sample("license-limit-official-example.xml"),
			sample("participable-region-official-example.xml"));

		UUID revisionId = (UUID) revisions(noticeNo).getFirst().get("id");
		// 028: lmtGrpNo 1·2, 그룹 안 OR, 그룹 번호가 있어 확인 불필요
		assertThat(jdbc.queryForList("""
			SELECT source_group_no, logical_operator, review_required, canonical_item_id FROM notice_license_limit_group
			WHERE opportunity_revision_id = ? ORDER BY source_group_no
			""", revisionId)).containsExactly(
			Map.of("source_group_no", "1", "logical_operator", "OR", "review_required", false, "canonical_item_id",
				"license/1"),
			Map.of("source_group_no", "2", "logical_operator", "OR", "review_required", false, "canonical_item_id",
				"license/2"));
		// 029: lmtSno마다 1행, 원문 이름·등록일시·원천 필드 보존
		List<Map<String, Object>> limits = jdbc.queryForList("""
			SELECT g.source_group_no, l.source_limit_no, l.license_limit_name, l.source_registered_at, l.canonical_item_id,
			       l.raw_values_json::text AS raw
			FROM notice_license_limit l JOIN notice_license_limit_group g ON g.id = l.notice_license_limit_group_id
			WHERE g.opportunity_revision_id = ? ORDER BY g.source_group_no
			""", revisionId);
		assertThat(limits).extracting(r -> r.get("license_limit_name"))
			.containsExactly("액화석유가스판매사업/4617", "액화석유가스충전사업/4615");
		assertThat(limits).extracting(r -> r.get("canonical_item_id")).containsExactly("license/1/1", "license/2/2");
		assertThat(limits.getFirst().get("source_registered_at")).isNotNull();
		Map<String, Object> raw = json(limits.getFirst().get("raw"));
		assertThat(raw).containsEntry("schema_version", 1).containsEntry("parse_status", "SUCCEEDED");
		assertThat((Map<String, Object>) raw.get("values")).containsEntry("lmtGrpNo", "1")
			.containsEntry("permsnIndstrytyList", "[액화석유가스충전사업/4615]")
			.doesNotContainKey("indstrytyMfrcFldList");
		// 030: 제한 업종(순서 0) + 허용 업종 목록(순서 1~), 이름·코드 분리
		assertThat(industries(revisionId)).containsExactly(
			List.of("1", 0, "액화석유가스판매사업", "4617", "SUCCEEDED", "액화석유가스판매사업/4617"),
			List.of("1", 1, "액화석유가스충전사업", "4615", "SUCCEEDED", "액화석유가스충전사업/4615"),
			List.of("2", 0, "액화석유가스충전사업", "4615", "SUCCEEDED", "액화석유가스충전사업/4615"));
		// 020: 지역 1행, 코드 없음
		assertThat(jdbc.queryForList("""
			SELECT source_limit_no, region_code, region_name, business_division_name, parse_status, canonical_item_id
			FROM notice_region_limit WHERE opportunity_revision_id = ?
			""", revisionId)).singleElement().satisfies(row -> assertThat(row)
			.containsEntry("source_limit_no", "1").containsEntry("region_name", "광주광역시")
			.containsEntry("business_division_name", "공사").containsEntry("parse_status", "SUCCEEDED")
			.containsEntry("canonical_item_id", "region/1").containsEntry("region_code", null));
	}

	@Test
	void 기초금액은_입찰_분류마다_017에_원문과_숫자로_저장하고_조회가_비면_지운다() throws Exception {
		Map<String, Object> item = fixtureItem();
		String noticeNo = (String) item.get("bidNtceNo");
		collect(item, sample("service-base-amount-official-example.xml"), EMPTY_XML, EMPTY_XML);
		UUID revisionId = (UUID) revisions(noticeNo).getFirst().get("id");

		Map<String, Object> row = jdbc.queryForMap("""
			SELECT bid_classification_no, base_amount, base_amount_raw, opened_at, evaluation_base_amount, available_amount,
			       reserve_rate_min, reserve_rate_max, currency, insurance_json::text AS insurance,
			       standard_rates_json::text AS rates, safety_cost_json::text AS safety, canonical_item_id
			FROM notice_base_amount WHERE opportunity_revision_id = ?
			""", revisionId);
		assertThat(row).containsEntry("bid_classification_no", "0").containsEntry("base_amount_raw", "109352720")
			.containsEntry("canonical_item_id", "base_amount/0").containsEntry("currency", null)
			.containsEntry("rates", null);
		assertThat((java.math.BigDecimal) row.get("base_amount")).isEqualByComparingTo("109352720");
		assertThat((java.math.BigDecimal) row.get("reserve_rate_min")).isEqualByComparingTo("-3");
		assertThat((java.math.BigDecimal) row.get("reserve_rate_max")).isEqualByComparingTo("3");
		assertThat((java.math.BigDecimal) row.get("evaluation_base_amount")).isEqualByComparingTo("0");
		assertThat(row.get("opened_at")).isNotNull();
		assertThat(json(row.get("insurance"))).containsEntry("mrfnHealthInsrprm", "0").containsEntry("npnInsrprm", "0");
		assertThat(json(row.get("safety"))).containsEntry("sftyMngcst", "0");

		// 같은 입력 재수집: 행 그대로 / 조회가 정상 0건으로 바뀌면 DRAFT 행을 지운다
		Object id = jdbc.queryForObject("SELECT id FROM notice_base_amount WHERE opportunity_revision_id = ?", Object.class,
			revisionId);
		collect(item, sample("service-base-amount-official-example.xml"), EMPTY_XML, EMPTY_XML);
		assertThat(jdbc.queryForObject("SELECT id FROM notice_base_amount WHERE opportunity_revision_id = ?", Object.class,
			revisionId)).isEqualTo(id);
		collect(item, EMPTY_XML, EMPTY_XML, EMPTY_XML);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_base_amount WHERE opportunity_revision_id = ?",
			Integer.class, revisionId)).isZero();
	}

	@Test
	void 같은_제한_조건을_다시_수집하면_제한_행은_그대로고_조건만_바뀌면_DRAFT_행을_갱신_삭제한다() throws Exception {
		Map<String, Object> item = fixtureItem();
		String noticeNo = (String) item.get("bidNtceNo");
		String official = sample("license-limit-official-example.xml");
		String region = sample("participable-region-official-example.xml");
		collect(item, EMPTY_XML, official, region);
		UUID revisionId = (UUID) revisions(noticeNo).getFirst().get("id");
		List<Map<String, Object>> before = restrictionRows(revisionId);

		collect(item, EMPTY_XML, official, region);
		assertThat(restrictionRows(revisionId)).as("같은 입력: id·값 모두 그대로").isEqualTo(before);

		// 그룹 1 항목 1의 이름만 바뀌고(허용 업종 목록 없음), 그룹 2와 지역은 사라짐
		collect(item, EMPTY_XML, sample("license-limit-live-single.xml"), EMPTY_XML);

		assertThat(revisions(noticeNo)).hasSize(1);
		assertThat(jdbc.queryForList("""
			SELECT canonical_item_id FROM notice_license_limit_group WHERE opportunity_revision_id = ?
			""", String.class, revisionId)).containsExactly("license/1");
		assertThat(industries(revisionId)).containsExactly(
			List.of("1", 0, "기타자유업종", "9999", "SUCCEEDED", "기타자유업종/9999"));
		// 같은 키(license/1, license/1/1)의 행은 id를 유지한 채 값만 바뀐다
		Object groupId = before.stream().filter(r -> "license/1".equals(r.get("group_key"))).findFirst().orElseThrow()
			.get("group_id");
		assertThat(restrictionRows(revisionId)).allSatisfy(r -> assertThat(r.get("group_id")).isEqualTo(groupId));
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_region_limit WHERE opportunity_revision_id = ?",
			Integer.class, revisionId)).isZero();
	}

	@Test
	void 그룹_번호가_없거나_업종_형식이_다르면_원문만_두고_확인_필요로_남긴다() throws Exception {
		Map<String, Object> item = fixtureItem();
		String noticeNo = (String) item.get("bidNtceNo");
		Map<String, String> noGroup = license(noticeNo, "1", "코드없는업종");
		noGroup.put("lmtGrpNo", "");
		Map<String, String> region = new LinkedHashMap<>();
		region.put("bidNtceNo", noticeNo);
		region.put("lmtSno", "1");
		region.put("prtcptPsblRgnNm", " ");

		collect(item, EMPTY_XML, lookupXml(1, 1, noGroup), lookupXml(1, 1, region));

		UUID revisionId = (UUID) revisions(noticeNo).getFirst().get("id");
		assertThat(jdbc.queryForList("""
			SELECT source_group_no, review_required FROM notice_license_limit_group WHERE opportunity_revision_id = ?
			""", revisionId)).containsExactly(Map.of("source_group_no", "UNKNOWN", "review_required", true));
		List<Object> nullName = new ArrayList<>(List.of("UNKNOWN", 0));
		nullName.add(null);
		nullName.add(null);
		nullName.addAll(List.of("FAILED", "코드없는업종"));
		assertThat(industries(revisionId)).containsExactly(nullName);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_region_limit WHERE opportunity_revision_id = ?",
			Integer.class, revisionId)).as("빈 지역명은 행을 만들지 않음").isZero();
	}

	@Test
	void FINALIZED_버전의_제한_행은_새_DRAFT가_생겨도_그대로다() throws Exception {
		Map<String, Object> item = fixtureItem();
		String noticeNo = (String) item.get("bidNtceNo");
		collect(item, EMPTY_XML, sample("license-limit-official-example.xml"), EMPTY_XML);
		UUID finalized = (UUID) revisions(noticeNo).getFirst().get("id");
		jdbc.update("UPDATE opportunity_revision SET revision_status = 'FINALIZED', finalized_at = ? WHERE id = ?",
			Timestamp.from(TO), finalized);
		List<Map<String, Object>> before = restrictionRows(finalized);

		collect(item, EMPTY_XML, sample("license-limit-live-single.xml"), EMPTY_XML);

		assertThat(restrictionRows(finalized)).isEqualTo(before);
		UUID draft = (UUID) revisions(noticeNo).get(1).get("id");
		assertThat(industries(draft)).containsExactly(
			List.of("1", 0, "기타자유업종", "9999", "SUCCEEDED", "기타자유업종/9999"));
	}

	@Test
	void 제한_행_없이_확정된_버전은_원천을_다시_받아_봉인_해시와_같을_때만_채운다() throws Exception {
		Map<String, Object> item = fixtureItem();
		String noticeNo = (String) item.get("bidNtceNo");
		String license = sample("license-limit-official-example.xml");
		String region = sample("participable-region-official-example.xml");
		collect(item, EMPTY_XML, license, region);
		UUID revisionId = (UUID) revisions(noticeNo).getFirst().get("id");
		List<List<Object>> expectedIndustries = industries(revisionId);
		Map<String, Object> sealed = revisions(noticeNo).getFirst();
		finalizeWithoutRestrictions(revisionId);

		assertThat(candidateIds()).contains(revisionId);
		server.reset();
		expectLookup(LICENSE, noticeNo, 1, license);
		expectLookup(REGION, noticeNo, 1, region);
		var outcome = backfill.backfill(candidate(revisionId), 100, 10);
		server.verify();

		assertThat(outcome.name()).isEqualTo("FILLED");
		assertThat(industries(revisionId)).isEqualTo(expectedIndustries);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_region_limit WHERE opportunity_revision_id = ?",
			Integer.class, revisionId)).isEqualTo(1);
		// 봉인 값은 그대로, 041에는 작업 없이 목적·대상 버전으로 남는다
		Map<String, Object> after = revisions(noticeNo).getFirst();
		assertThat(after.get("input_hash")).isEqualTo(sealed.get("input_hash"));
		assertThat(after.get("revision_status")).isEqualTo("FINALIZED");
		assertThat(jdbc.queryForList("""
			SELECT operation_name FROM api_call WHERE external_api_sync_job_id IS NULL
			  AND request_scope_json->>'opportunity_revision_id' = ? AND request_scope_json->>'purpose' = 'RESTRICTION_BACKFILL'
			""", String.class, revisionId.toString())).containsExactlyInAnyOrder(LICENSE, REGION);
		assertThat(candidateIds()).doesNotContain(revisionId);
	}

	@Test
	void 원천이_봉인_뒤에_바뀐_종류는_채우지_않고_같은_종류만_채운다() throws Exception {
		Map<String, Object> item = fixtureItem();
		String noticeNo = (String) item.get("bidNtceNo");
		String region = sample("participable-region-official-example.xml");
		collect(item, EMPTY_XML, sample("license-limit-official-example.xml"), region);
		UUID revisionId = (UUID) revisions(noticeNo).getFirst().get("id");
		finalizeWithoutRestrictions(revisionId);

		server.reset();
		expectLookup(LICENSE, noticeNo, 1, sample("license-limit-live-single.xml"));
		expectLookup(REGION, noticeNo, 1, region);
		var outcome = backfill.backfill(candidate(revisionId), 100, 10);
		server.verify();

		assertThat(outcome.name()).isEqualTo("MISMATCHED");
		assertThat(industries(revisionId)).as("면허는 원천이 바뀌어 채우지 않음").isEmpty();
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_region_limit WHERE opportunity_revision_id = ?",
			Integer.class, revisionId)).isEqualTo(1);
		assertThat(candidateIds()).as("면허가 비어 있어 다음 실행에도 대상").contains(revisionId);
	}

	@Test
	void 채우기_대상은_행이_없는_최신_확정_버전의_COLLECTED_종류뿐이다() throws Exception {
		Map<String, Object> item = fixtureItem();
		String noticeNo = (String) item.get("bidNtceNo");
		collect(item, EMPTY_XML, sample("license-limit-official-example.xml"), EMPTY_XML);
		UUID draft = (UUID) revisions(noticeNo).getFirst().get("id");
		assertThat(candidateIds()).as("DRAFT는 대상 아님").doesNotContain(draft);

		jdbc.update("UPDATE opportunity_revision SET revision_status = 'FINALIZED', finalized_at = ? WHERE id = ?",
			Timestamp.from(TO), draft);
		assertThat(candidateIds()).as("행이 이미 있으면 대상 아님").doesNotContain(draft);

		Map<String, Object> emptyItem = fixtureItem();
		collect(emptyItem, EMPTY_XML, EMPTY_XML, EMPTY_XML);
		UUID empty = (UUID) revisions((String) emptyItem.get("bidNtceNo")).getFirst().get("id");
		jdbc.update("UPDATE opportunity_revision SET revision_status = 'FINALIZED', finalized_at = ? WHERE id = ?",
			Timestamp.from(TO), empty);
		assertThat(candidateIds()).as("EMPTY는 채울 것이 없음").doesNotContain(empty);

		// 확정 쓰기는 DRAFT를 거부한다
		Map<String, Object> other = fixtureItem();
		collect(other, EMPTY_XML, EMPTY_XML, EMPTY_XML);
		UUID otherDraft = (UUID) revisions((String) other.get("bidNtceNo")).getFirst().get("id");
		org.assertj.core.api.Assertions.assertThatThrownBy(() -> new TransactionTemplate(transactionManager)
				.executeWithoutResult(s -> restrictionWriter.fillSealed(otherDraft, List.of(), List.of())))
			.isInstanceOf(IllegalStateException.class);
	}

	@Test
	void 기초금액이_COLLECTED인데_017_행이_없는_확정_버전은_같은_해시일_때만_채우고_이미_있는_종류는_다시_부르지_않는다() throws Exception {
		// 운영 46행 중 신청 단위를 만들지 못한 1개 버전과 같은 상태(봉인 basis_amount COLLECTED, 017 행 0)
		String basisOp = BASIS;
		Map<String, Object> item = fixtureItem();
		String noticeNo = (String) item.get("bidNtceNo");
		String basis = sample("service-base-amount-official-example.xml");
		collect(item, basis, EMPTY_XML, EMPTY_XML);
		UUID revisionId = (UUID) revisions(noticeNo).getFirst().get("id");
		int expected = jdbc.queryForObject("SELECT count(*) FROM notice_base_amount WHERE opportunity_revision_id = ?",
			Integer.class, revisionId);
		assertThat(expected).isPositive();
		jdbc.update("DELETE FROM notice_base_amount WHERE opportunity_revision_id = ?", revisionId);
		finalizeWithoutRestrictions(revisionId);

		assertThat(candidateIds()).contains(revisionId);
		server.reset();
		expectLookup(basisOp, noticeNo, 1, basis); // 면허·지역은 EMPTY라 부르지 않는다
		var outcome = backfill.backfill(candidate(revisionId), 100, 10);
		server.verify();

		assertThat(outcome.name()).isEqualTo("FILLED");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_base_amount WHERE opportunity_revision_id = ?",
			Integer.class, revisionId)).isEqualTo(expected);
		assertThat(candidateIds()).doesNotContain(revisionId);
	}

	@Test
	void 기초금액_원천이_봉인_뒤에_바뀌었으면_채우지_않고_다음에도_대상으로_남는다() throws Exception {
		String basisOp = BASIS;
		Map<String, Object> item = fixtureItem();
		String noticeNo = (String) item.get("bidNtceNo");
		collect(item, sample("service-base-amount-official-example.xml"), EMPTY_XML, EMPTY_XML);
		UUID revisionId = (UUID) revisions(noticeNo).getFirst().get("id");
		jdbc.update("DELETE FROM notice_base_amount WHERE opportunity_revision_id = ?", revisionId);
		finalizeWithoutRestrictions(revisionId);

		server.reset();
		expectLookup(basisOp, noticeNo, 1, EMPTY_XML);
		var outcome = backfill.backfill(candidate(revisionId), 100, 10);
		server.verify();

		assertThat(outcome.name()).isEqualTo("MISMATCHED");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_base_amount WHERE opportunity_revision_id = ?",
			Integer.class, revisionId)).isZero();
		assertThat(candidateIds()).contains(revisionId);
	}

	/** 제한 저장 전에 확정된 버전처럼 만든다: 제한 행을 지우고 FINALIZED로 바꾼다(테스트 준비). */
	private void finalizeWithoutRestrictions(UUID revisionId) {
		jdbc.update("""
			DELETE FROM notice_allowed_industry WHERE notice_license_limit_id IN (
			    SELECT l.id FROM notice_license_limit l JOIN notice_license_limit_group g ON g.id = l.notice_license_limit_group_id
			    WHERE g.opportunity_revision_id = ?)
			""", revisionId);
		jdbc.update("""
			DELETE FROM notice_license_limit WHERE notice_license_limit_group_id IN (
			    SELECT id FROM notice_license_limit_group WHERE opportunity_revision_id = ?)
			""", revisionId);
		jdbc.update("DELETE FROM notice_license_limit_group WHERE opportunity_revision_id = ?", revisionId);
		jdbc.update("DELETE FROM notice_region_limit WHERE opportunity_revision_id = ?", revisionId);
		jdbc.update("UPDATE opportunity_revision SET revision_status = 'FINALIZED', finalized_at = ? WHERE id = ?",
			Timestamp.from(TO), revisionId);
	}

	private List<UUID> candidateIds() {
		return backfill.candidates(100_000).stream()
			.map(a509.sai42.notice.basic.NoticeRestrictionBackfillRunner.Candidate::revisionId).toList();
	}

	private a509.sai42.notice.basic.NoticeRestrictionBackfillRunner.Candidate candidate(UUID revisionId) {
		return backfill.candidates(100_000).stream().filter(c -> revisionId.equals(c.revisionId())).findFirst()
			.orElseThrow();
	}

	@Test
	void 기관_금액_저장이_실패하면_페이지_전체가_롤백되고_checkpoint는_전진하지_않는다() throws Exception {
		Map<String, Object> item = fixtureItem();
		String noticeNo = (String) item.get("bidNtceNo");
		new TransactionTemplate(transactionManager).executeWithoutResult(status ->
			doThrow(new IllegalStateException("기관·금액 저장 실패")).when(basicData).write(any(), any(), any()));
		expectList(item);
		expectLookups(noticeNo, EMPTY_XML, EMPTY_XML, EMPTY_XML);

		JobRun run = service.collect(window()).runs().getFirst();

		server.verify();
		assertThat(run.status()).isEqualTo(JobRun.Status.REQUEUED);
		assertThat(run.errorCode()).isEqualTo(NoticeCollectionService.COLLECTOR_ERROR);
		assertNothingStored(noticeNo, run.jobId());
		assertThat(documentCounts(noticeNo)).containsExactly(0, 0);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM api_call WHERE external_api_sync_job_id = ?",
			Integer.class, run.jobId())).isEqualTo(4);
	}

	// --- 준비·확인 도우미 ---

	private JobRun collect(Map<String, Object> item, String basis, String license, String region) throws Exception {
		server.reset();
		String noticeNo = (String) item.get("bidNtceNo");
		expectList(item);
		expectLookups(noticeNo, basis, license, region);
		expectEmptyPage(2);
		JobRun run = service.collect(window()).runs().getFirst();
		server.verify();
		return run;
	}

	private void expectList(Map<String, Object> item) {
		server.expect(requestTo(Matchers.startsWith(BASE_URL + "/getBidPblancListInfoServc?")))
			.andExpect(queryParam("pageNo", "1"))
			.andRespond(withSuccess(listBody(1, 1, item), MediaType.APPLICATION_JSON));
	}

	private void expectEmptyPage(int pageNo) {
		server.expect(requestTo(Matchers.startsWith(BASE_URL + "/getBidPblancListInfoServc?")))
			.andExpect(queryParam("pageNo", String.valueOf(pageNo)))
			.andRespond(withSuccess(listBody(1, pageNo), MediaType.APPLICATION_JSON));
	}

	private void expectLookups(String noticeNo, String basis, String license, String region) {
		expectLookup(BASIS, noticeNo, 1, basis);
		expectLookup(LICENSE, noticeNo, 1, license);
		expectLookup(REGION, noticeNo, 1, region);
	}

	private void expectLookup(String operation, String noticeNo, int pageNo, String xml) {
		server.expect(requestTo(Matchers.startsWith(BASE_URL + "/" + operation + "?")))
			.andExpect(queryParam("bidNtceNo", noticeNo)).andExpect(queryParam("pageNo", String.valueOf(pageNo)))
			.andRespond(withSuccess(xml, MediaType.APPLICATION_XML));
	}

	@SafeVarargs
	private String listBody(long totalCount, int pageNo, Map<String, Object>... items) {
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("items", List.of(items));
		body.put("numOfRows", 2);
		body.put("pageNo", pageNo);
		body.put("totalCount", totalCount);
		return jsonMapper.writeValueAsString(Map.of("response",
			Map.of("header", Map.of("resultCode", "00", "resultMsg", "정상"), "body", body)));
	}

	@SafeVarargs
	private static String lookupXml(long totalCount, int pageNo, Map<String, String>... items) {
		StringBuilder xml = new StringBuilder("<response><header><resultCode>00</resultCode><resultMsg>정상</resultMsg>"
			+ "</header><body><items>");
		for (Map<String, String> item : items) {
			xml.append("<item>");
			item.forEach((key, value) -> xml.append('<').append(key).append('>').append(value).append("</").append(key)
				.append('>'));
			xml.append("</item>");
		}
		return xml.append("</items><numOfRows>2</numOfRows><pageNo>").append(pageNo).append("</pageNo><totalCount>")
			.append(totalCount).append("</totalCount></body></response>").toString();
	}

	private static Map<String, String> license(String noticeNo, String serial, String name) {
		Map<String, String> item = new LinkedHashMap<>();
		item.put("bidNtceNo", noticeNo);
		item.put("bidNtceOrd", "000");
		item.put("lmtGrpNo", "1");
		item.put("lmtSno", serial);
		item.put("lcnsLmtNm", name);
		return item;
	}

	/** 조건 조회 XML의 item 직계 자식 {요소명: 텍스트}(기대값 계산용, 실행 코드와 별개로 DOM으로 읽는다). */
	private static List<Map<String, String>> xmlItems(String xml) throws Exception {
		var factory = javax.xml.parsers.DocumentBuilderFactory.newInstance();
		var document = factory.newDocumentBuilder().parse(new java.io.ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
		var nodes = document.getElementsByTagName("item");
		List<Map<String, String>> items = new ArrayList<>();
		for (int i = 0; i < nodes.getLength(); i++) {
			Map<String, String> fields = new LinkedHashMap<>();
			for (var child = nodes.item(i).getFirstChild(); child != null; child = child.getNextSibling()) {
				if (child instanceof org.w3c.dom.Element element) {
					fields.put(element.getTagName(), element.getTextContent());
				}
			}
			items.add(fields);
		}
		return items;
	}

	private static String sample(String fileName) throws Exception {
		try (InputStream in = NoticeCollectionRevisionStorageTest.class.getResourceAsStream("/procurement/notice/" + fileName)) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> fixtureItem() throws Exception {
		try (InputStream in = getClass().getResourceAsStream("/procurement/notice/service-notice-list-multiple.json")) {
			Map<String, Object> root = jsonMapper.readValue(in, Map.class);
			Map<String, Object> body = (Map<String, Object>) ((Map<String, Object>) root.get("response")).get("body");
			Map<String, Object> item = new LinkedHashMap<>(((List<Map<String, Object>>) body.get("items")).getFirst());
			item.put("bidNtceNo", "C26" + UUID.randomUUID().toString().replace("-", "").substring(0, 10).toUpperCase());
			return item;
		}
	}

	private static CollectionWindow window() {
		return new CollectionWindow(FROM, TO, "test:" + UUID.randomUUID());
	}

	private static Map<String, Object> collected(String sha) {
		return Map.of("status", "COLLECTED", "content_sha256", sha);
	}

	private static Map<String, Object> status(String status) {
		Map<String, Object> value = new LinkedHashMap<>();
		value.put("status", status);
		value.put("content_sha256", null);
		return value;
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> parts(Map<String, Object> components) {
		return (Map<String, Object>) components.get("components");
	}

	private void assertNothingStored(String noticeNo, UUID jobId) {
		assertThat(jdbc.queryForObject("SELECT count(*) FROM opportunity WHERE notice_no = ?", Integer.class, noticeNo))
			.isZero();
		assertCounts(noticeNo, 0, 0, 0, 0);
		Map<String, Object> checkpoint = json(jdbc.queryForObject(
			"SELECT checkpoint_json FROM external_api_sync_jobs WHERE id = ?", Object.class, jobId));
		assertThat(checkpoint).containsEntry("committed_pages", 0).containsEntry("committed_records", 0)
			.containsEntry("position", Map.of("mode", "PAGE", "next_page_no", 1));
	}

	private List<Map<String, Object>> revisions(String noticeNo) {
		return jdbc.queryForList("""
			SELECT v.*, v.quality_state_json->>'collection_status' AS collection_status
			FROM opportunity_revision v JOIN opportunity o ON o.id = v.opportunity_id
			WHERE o.notice_no = ? ORDER BY v.revision_no
			""", noticeNo);
	}

	private void assertCounts(String noticeNo, int revisionCount, int transitions, int organizations, int amounts) {
		assertThat(revisions(noticeNo)).as("003").hasSize(revisionCount);
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM processing_run r JOIN opportunity_revision v ON v.id = r.opportunity_revision_id
			JOIN opportunity o ON o.id = v.opportunity_id WHERE o.notice_no = ?
			""", Integer.class, noticeNo)).as("015").isEqualTo(transitions);
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM notice_organization n JOIN opportunity_revision v ON v.id = n.opportunity_revision_id
			JOIN opportunity o ON o.id = v.opportunity_id WHERE o.notice_no = ?
			""", Integer.class, noticeNo)).as("024").isEqualTo(organizations);
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM notice_amount n JOIN opportunity_revision v ON v.id = n.opportunity_revision_id
			JOIN opportunity o ON o.id = v.opportunity_id WHERE o.notice_no = ?
			""", Integer.class, noticeNo)).as("025").isEqualTo(amounts);
	}

	/** [006 행 수, 032 행 수] (이 공고의 모든 버전). */
	private List<Integer> documentCounts(String noticeNo) {
		return List.of(jdbc.queryForObject("""
			SELECT count(*) FROM document d JOIN opportunity_revision v ON v.id = d.opportunity_revision_id
			JOIN opportunity o ON o.id = v.opportunity_id WHERE o.notice_no = ?
			""", Integer.class, noticeNo), jdbc.queryForObject("""
			SELECT count(*) FROM notice_attachment a JOIN opportunity_revision v ON v.id = a.opportunity_revision_id
			JOIN opportunity o ON o.id = v.opportunity_id WHERE o.notice_no = ?
			""", Integer.class, noticeNo));
	}

	/** 030 행: [그룹 번호, 순서, 이름, 코드, 해석 상태, 원문] — 그룹·항목·순서 순. */
	private List<List<Object>> industries(UUID revisionId) {
		return jdbc.query("""
			SELECT g.source_group_no, i.item_order, i.industry_name, i.industry_code, i.parse_status, i.source_token
			FROM notice_allowed_industry i
			JOIN notice_license_limit l ON l.id = i.notice_license_limit_id
			JOIN notice_license_limit_group g ON g.id = l.notice_license_limit_group_id
			WHERE g.opportunity_revision_id = ? ORDER BY g.source_group_no, l.source_limit_no, i.item_order
			""", (rs, n) -> {
			List<Object> row = new ArrayList<>();
			row.add(rs.getString(1));
			row.add(rs.getInt(2));
			row.add(rs.getString(3));
			row.add(rs.getString(4));
			row.add(rs.getString(5));
			row.add(rs.getString(6));
			return row;
		}, revisionId);
	}

	/** 028·029·030·020 행 id와 값(재수집 전후 비교용). */
	private List<Map<String, Object>> restrictionRows(UUID revisionId) {
		List<Map<String, Object>> rows = new ArrayList<>(jdbc.queryForList("""
			SELECT g.id AS group_id, g.canonical_item_id AS group_key, g.review_required, l.id AS limit_id,
			       l.license_limit_name, l.raw_values_json::text AS raw, i.id AS industry_id, i.item_order, i.source_token
			FROM notice_license_limit_group g
			LEFT JOIN notice_license_limit l ON l.notice_license_limit_group_id = g.id
			LEFT JOIN notice_allowed_industry i ON i.notice_license_limit_id = l.id
			WHERE g.opportunity_revision_id = ? ORDER BY g.canonical_item_id, l.canonical_item_id, i.item_order
			""", revisionId));
		rows.addAll(jdbc.queryForList("""
			SELECT id AS region_id, canonical_item_id, region_name, source_registered_at FROM notice_region_limit
			WHERE opportunity_revision_id = ? ORDER BY canonical_item_id
			""", revisionId));
		return rows;
	}

	private int outboxCount(String noticeNo) {
		return jdbc.queryForObject("""
			SELECT count(*) FROM notice_outbox_events e JOIN opportunity o ON o.id = e.opportunity_id WHERE o.notice_no = ?
			""", Integer.class, noticeNo);
	}

	private String organizationName(UUID revisionId, String role) {
		return jdbc.queryForObject("""
			SELECT source_organization_name FROM notice_organization WHERE opportunity_revision_id = ? AND role = ?
			""", String.class, revisionId, role);
	}

	private String amountRaw(UUID revisionId, String type) {
		return jdbc.queryForObject("SELECT amount_raw FROM notice_amount WHERE opportunity_revision_id = ? AND amount_type = ?",
			String.class, revisionId, type);
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> json(Object pgObject) {
		return jsonMapper.readValue(pgObject.toString(), Map.class);
	}

	@SuppressWarnings("unchecked")
	private List<Map<String, Object>> jsonList(Object pgObject) {
		return jsonMapper.readValue(pgObject.toString(), List.class);
	}
}

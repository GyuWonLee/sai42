package a509.sai42.company.profile.collect;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.hamcrest.Matcher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import a509.sai42.collection.SyncJobService;
import a509.sai42.collection.SyncJobService.EnqueueCommand;
import a509.sai42.collection.SyncJobWorker;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.api.EvidenceAvailability;
import a509.sai42.company.api.PerformanceRecord;
import a509.sai42.company.api.PerformanceRecord.AmountBasis;
import a509.sai42.company.api.PerformanceRecord.AmountScope;
import a509.sai42.company.api.PerformanceRecord.PartyRole;
import a509.sai42.company.api.PerformanceRecord.PerformanceType;
import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.api.ProfileItem;
import a509.sai42.company.profile.DbCompanyProfileQueryService;
import a509.sai42.company.profile.ProfileFinalizer;
import a509.sai42.company.profile.sync.ProfileSyncMode;
import a509.sai42.integration.nps.NpsWorkplaceClient;
import a509.sai42.integration.procurement.award.G2bAwardClient;
import a509.sai42.integration.procurement.contract.G2bContractClient.ContractRecord;
import a509.sai42.integration.procurement.contract.G2bContractClient.Party;
import a509.sai42.integration.support.ApiCallRecorder;
import a509.sai42.integration.support.ApiCallRequest;
import a509.sai42.integration.support.ExternalLookupConfig.LookupRestClientFactory;
import a509.sai42.support.IntegrationTest;

/**
 * 국세청·금융위·나라장터 업체·부정당 제재·국민연금 수집기(72). 외부 응답만 MockRestServiceServer로 바꾸고 작업 등록 → 작업자 실행 → 원천·관측 적재를 실제 DB로 확인한다.
 * 응답 예시는 2026-10-30 실호출 응답을 줄여 쓴 것이다.
 */
@IntegrationTest
class ProfileCollectorsTest {

	private static final String NTS_URL = "https://api.odcloud.kr/api/nts-businessman/v1/status";
	private static final String FSC_URL =
		"https://apis.data.go.kr/1160100/service/GetCorpBasicInfoService_V2/getCorpOutline_V2";
	private static final String G2B_URL = "https://apis.data.go.kr/1230000/ao/UsrInfoService02/";
	private static final String NPS_URL = "https://apis.data.go.kr/B552015/NpsBplcInfoInqireServiceV2/";
	private static final String AWARD_URL =
		"https://apis.data.go.kr/1230000/as/ScsbidInfoService/getScsbidListSttusServcPPSSrch";
	private static final DateTimeFormatter BASIC = DateTimeFormatter.BASIC_ISO_DATE;
	private static final String CONTRACT_URL =
		"https://apis.data.go.kr/1230000/ao/CntrctInfoService/getCntrctInfoListServcPPSSrch";
	private static final RestClient.Builder BUILDER = RestClient.builder();
	private static final MockRestServiceServer SERVER =
		MockRestServiceServer.bindTo(BUILDER).ignoreExpectOrder(true).build();

	@TestConfiguration
	static class MockHttp {

		@Bean
		@Primary
		LookupRestClientFactory mockLookupRestClientFactory() {
			return LookupRestClientFactory.using(BUILDER);
		}
	}

	@Autowired
	SyncJobService jobs;

	@Autowired
	SyncJobWorker worker;

	@Autowired
	CompanyRepository companies;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate transactionTemplate;

	@Autowired
	SourceRecords records;

	@Autowired
	ApiCallRecorder apiCallRecorder;

	@Autowired
	ProfileFinalizer finalizer;

	@Autowired
	DbCompanyProfileQueryService profiles;

	private UUID companyId;
	private String brn;

	@BeforeEach
	void setUp() {
		SERVER.reset();
		// 다른 테스트가 남긴 대기 작업이 이번 실행에 섞이지 않게 정리한다
		// 요청·시작 시각은 앱 시계라 DB now()보다 조금 앞설 수 있다
		jdbc.update("UPDATE external_api_sync_jobs SET job_status = 'CANCELLED', "
			+ "completed_at = GREATEST(now(), requested_at, started_at), "
			+ "lease_owner = NULL, lease_token = NULL, lease_expires_at = NULL "
			+ "WHERE job_type = 'COMPANY' AND job_status IN ('QUEUED', 'PROCESSING')");
		brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		transactionTemplate.executeWithoutResult(status -> companies.insertIfAbsent(IdGenerator.newId(), brn, "테스트"));
		companyId = companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
	}

	// 국세청

	@Test
	void 국세청_계속사업자는_확인_결과_상세_사업자_상태_관측을_남기고_작업을_완료한다() {
		nts("""
			{"status_code":"OK","data":[{"b_no":"%s","b_stt":"계속사업자","b_stt_cd":"01","tax_type":"부가가치세 일반과세자",
			 "tax_type_cd":"01","end_dt":"","utcc_yn":"N","tax_type_change_dt":"","invoice_apply_dt":"",
			 "rbf_tax_type":"해당없음","rbf_tax_type_cd":"99"}]}
			""".formatted(brn));
		UUID jobId = enqueue("NTS", "BUSINESS_STATUS");

		worker.runOnce();

		Map<String, Object> verification = jdbc.queryForMap(
			"SELECT * FROM company_verifications WHERE company_id = ?", companyId);
		assertThat(verification).containsEntry("verification_status", "VERIFIED")
			.containsEntry("business_status_code", "01").containsEntry("tax_type_code", "01")
			.containsEntry("record_locator", "/data/0");
		assertThat(jdbc.queryForMap("SELECT * FROM company_business_status_details WHERE company_id = ?", companyId))
			.containsEntry("previous_tax_type_code", "99").containsEntry("utcc_flag_raw", "N");
		assertThat(observation("businessStatus")).containsEntry("value_json", "\"ACTIVE\"")
			.containsEntry("value_raw", "01").containsEntry("value_status", "PRESENT")
			.containsEntry("source_field_path", "/b_stt_cd");
		assertThat(observation("taxType").get("value_json").toString())
			.contains("\"code\": \"01\"", "\"name\": \"부가가치세 일반과세자\"");
		// 직전 과세 유형 99(해당없음)는 null, 빈 날짜도 null
		assertThat(observation("businessStatusDetail").get("value_json").toString())
			.contains("\"closedDate\": null", "\"previousTaxType\": null");
		assertThat(job(jobId)).containsEntry("job_status", "SUCCEEDED");
		// 호출 기록이 수집 작업과 연결되고, 관측이 그 호출을 가리킨다
		assertThat(jdbc.queryForObject("SELECT external_api_sync_job_id FROM api_call WHERE id = ?", UUID.class,
			verification.get("api_call_id"))).isEqualTo(jobId);
		assertThat(jdbc.queryForObject("""
			SELECT connection_status FROM company_source_connections WHERE company_id = ? AND source_system = 'NTS'
			""", String.class, companyId)).isEqualTo("ACTIVE");
	}

	@Test
	void 국세청_미등록은_정상_응답이라_REJECTED_확인과_UNKNOWN_상태를_남긴다() {
		nts("""
			{"status_code":"OK","data":[{"b_no":"%s","b_stt":"","b_stt_cd":"",
			 "tax_type":"국세청에 등록되지 않은 사업자등록번호입니다.","tax_type_cd":""}]}
			""".formatted(brn));
		UUID jobId = enqueue("NTS", "BUSINESS_STATUS");

		worker.runOnce();

		assertThat(jdbc.queryForMap("SELECT * FROM company_verifications WHERE company_id = ?", companyId))
			.containsEntry("verification_status", "REJECTED")
			.containsEntry("reason_text", "국세청에 등록되지 않은 사업자등록번호입니다.")
			.containsEntry("tax_type_name", null);
		assertThat(count("company_business_status_details")).isZero();
		assertThat(observation("businessStatus")).containsEntry("value_json", "\"UNKNOWN\"");
		// 미등록 안내 문구를 과세 유형으로 쓰지 않는다
		assertThat(observation("taxType")).containsEntry("value_status", "NOT_PROVIDED");
		assertThat(observation("businessStatusDetail")).containsEntry("value_status", "NOT_PROVIDED");
		assertThat(job(jobId)).containsEntry("job_status", "SUCCEEDED");
	}

	@Test
	void 호출에_실패하면_아무것도_넣지_않고_재시도_대기로_돌린다() {
		SERVER.expect(requestTo(startsWith(NTS_URL))).andRespond(withServerError());
		UUID jobId = enqueue("NTS", "BUSINESS_STATUS");

		worker.runOnce();

		assertThat(count("company_verifications")).isZero();
		assertThat(count("source_observations")).isZero();
		assertThat(job(jobId)).containsEntry("job_status", "QUEUED").containsEntry("error_code", "LOOKUP_FAILED");
		assertThat(jdbc.queryForObject("""
			SELECT call_status FROM api_call WHERE external_api_sync_job_id = ?
			""", String.class, jobId)).isNotEqualTo("SUCCESS");
	}

	// 금융위

	@Test
	void 금융위_주소의_시도_줄임말은_정식_명칭으로_저장한다() {
		fsc("""
			{"response":{"header":{"resultCode":"00","resultMsg":"NORMAL SERVICE."},"body":{"totalCount":1,"items":{"item":[
			 {"bzno":"%1$s","corpNm":"주식회사 테스트","enpEstbDt":"","smenpYn":"","fssCorpUnqNo":"","enpOzpno":"06236",
			  "enpBsadr":"서울 강남구 테헤란로 152","lastOpegDt":"20261029"}]}}}}
			""".formatted(brn));
		enqueue("FSC", "CORP_OUTLINE");

		worker.runOnce();

		assertThat(observation("headquartersRegion").get("value_json").toString())
			.contains("\"sidoName\": \"서울특별시\"", "\"sigunguName\": \"강남구\"", "\"sidoCode\": null");
		// 원문은 주소 그대로 남는다
		assertThat(observation("headquartersRegion")).containsEntry("value_raw", "서울 강남구 테헤란로 152");
	}

	@Test
	void 금융위는_최신_행으로_관측_본사_주소_DART_고유번호를_남긴다() {
		fsc("""
			{"response":{"header":{"resultCode":"00","resultMsg":"NORMAL SERVICE."},"body":{"totalCount":2,"items":{"item":[
			 {"bzno":"%1$s","corpNm":"(주)옛이름","enpEstbDt":"20130724","smenpYn":"","fssCorpUnqNo":"","enpOzpno":"",
			  "enpBsadr":"","lastOpegDt":"20250101"},
			 {"bzno":"%1$s","corpNm":"주식회사 플레인비트","enpEstbDt":"20130724","smenpYn":"Y","fssCorpUnqNo":"01234567",
			  "enpOzpno":"13486","enpBsadr":"경기도 성남시 분당구 판교로255번길 9-22","enpDtadr":"604-1호",
			  "crno":"1311110257038","enpRprFnm":"김대표, 이대표","corpRegMrktDcd":"E","corpRegMrktDcdNm":"기타",
			  "corpEnsnNm":"PLAINBIT Inc.","enpHmpgUrl":"www.plainbit.co.kr","lastOpegDt":"20261029"}]}}}}
			""".formatted(brn));
		UUID jobId = enqueue("FSC", "CORP_OUTLINE");

		worker.runOnce();

		assertThat(observation("companyName")).containsEntry("value_json", "\"주식회사 플레인비트\"")
			.containsEntry("record_locator", "/response/body/items/item/1");
		assertThat(observation("establishedDate")).containsEntry("value_json", "\"2013-07-24\"");
		assertThat(observation("companySize")).containsEntry("value_json", "\"SMALL_MEDIUM\"")
			.containsEntry("value_raw", "Y");
		assertThat(observation("headquartersRegion").get("value_json").toString())
			.contains("\"sidoName\": \"경기도\"", "\"sigunguName\": \"성남시 분당구\"", "\"sigunguCode\": null");
		// 프로필 화면용(항목 사전 v3)
		assertThat(observation("headquartersAddress").get("value_json").toString())
			.contains("\"postalCode\": \"13486\"", "\"address\": \"경기도 성남시 분당구 판교로255번길 9-22\"",
				"\"detail\": \"604-1호\"");
		assertThat(observation("representativeName")).containsEntry("value_json", "\"김대표, 이대표\"")
			.containsEntry("source_field_path", "/enpRprFnm");
		assertThat(observation("corporateRegistrationNo")).containsEntry("value_json", "\"1311110257038\"");
		assertThat(observation("listingStatus").get("value_json").toString())
			.contains("\"code\": \"E\"", "\"name\": \"기타\"");
		assertThat(observation("englishName")).containsEntry("value_json", "\"PLAINBIT Inc.\"");
		assertThat(observation("homepageUrl")).containsEntry("value_json", "\"www.plainbit.co.kr\"");
		assertThat(jdbc.queryForMap("SELECT * FROM company_addresses WHERE company_id = ?", companyId))
			.containsEntry("address_type", "HEAD_OFFICE").containsEntry("source_type", "FSC")
			.containsEntry("postal_code", "13486").containsEntry("region_name", "경기도 성남시 분당구")
			.containsEntry("address_line2", "604-1호");
		assertThat(jdbc.queryForMap("SELECT * FROM company_external_identifiers WHERE company_id = ?", companyId))
			.containsEntry("identifier_type", "DART_CORP_CODE").containsEntry("identifier_value", "01234567")
			.containsEntry("verification_status", "VERIFIED");
		assertThat(job(jobId)).containsEntry("job_status", "SUCCEEDED");
	}

	@Test
	void 금융위_빈_값은_모름으로_남기고_0이나_아님으로_바꾸지_않는다() {
		fsc("""
			{"response":{"header":{"resultCode":"00"},"body":{"totalCount":1,"items":{"item":[
			 {"bzno":"%s","corpNm":"(주)대성환경","enpEstbDt":"","smenpYn":"","fssCorpUnqNo":"","enpBsadr":"",
			  "lastOpegDt":"20261001"}]}}}}
			""".formatted(brn));
		enqueue("FSC", "CORP_OUTLINE");

		worker.runOnce();

		assertThat(observation("companySize")).containsEntry("value_status", "NOT_PROVIDED")
			.containsEntry("value_json", null);
		assertThat(observation("establishedDate")).containsEntry("value_status", "NOT_PROVIDED");
		for (String field : List.of("headquartersAddress", "representativeName", "corporateRegistrationNo",
			"listingStatus", "englishName", "homepageUrl")) {
			assertThat(observation(field)).as(field).containsEntry("value_status", "NOT_PROVIDED");
		}
		assertThat(count("company_addresses")).isZero();
		assertThat(count("company_external_identifiers")).isZero();
	}

	@Test
	void 금융위_조회_결과가_없으면_정상_0건으로_완료한다() {
		fsc("""
			{"response":{"header":{"resultCode":"00"},"body":{"totalCount":0,"items":""}}}
			""");
		UUID jobId = enqueue("FSC", "CORP_OUTLINE");

		worker.runOnce();

		assertThat(count("source_observations")).isZero();
		assertThat(job(jobId)).containsEntry("job_status", "SUCCEEDED");
		assertThat(job(jobId).get("completion_evidence_json").toString()).contains("\"received\": 0");
	}

	@Test
	void 같은_DART_고유번호를_다시_수집해도_식별자는_한_건이다() {
		String body = """
			{"response":{"header":{"resultCode":"00"},"body":{"totalCount":1,"items":{"item":[
			 {"bzno":"%s","corpNm":"테스트","fssCorpUnqNo":"07654321","lastOpegDt":"20261029"}]}}}}
			""".formatted(brn);
		fsc(body);
		fsc(body);
		enqueue("FSC", "CORP_OUTLINE");
		worker.runOnce();
		enqueue("FSC", "CORP_OUTLINE");
		worker.runOnce();

		assertThat(count("company_external_identifiers")).isEqualTo(1);
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM source_observations WHERE company_id = ? AND field_code = 'companyName'
			""", Integer.class, companyId)).isEqualTo(2);
	}

	// 나라장터 업체

	@Test
	void 나라장터_업체는_기본정보_업종_공급물품을_적재하고_목록_관측을_남긴다() {
		g2b("getPrcrmntCorpBasicInfo02", """
			{"response":{"header":{"resultCode":"00","resultMsg":"정상"},"body":{"totalCount":1,"items":[
			 {"bizno":"%s","corpNm":"주식회사  플레인비트","opbizDt":"2013-07-24 00:00:00","rgnCd":"41135",
			  "rgnNm":"경기도 성남시 분당구","zip":"13494","adrs":"경기도 성남시 분당구 대왕판교로","dtlAdrs":"670, 504호",
			  "hmpgAdrs":"plainbit.co.kr","mnfctDivNm":"공급","emplyeNum":"38","hdoffceDivNm":"본사",
			  "ceoNm":"김대표","engCorpNm":"PLAINBIT","corpBsnsDivCd":"1","corpBsnsDivNm":"법인","mnfctDivCd":"2",
			  "rgstDt":"2015-05-07 14:20:46","chgDt":"2026-09-04 07:01:38"}]}}}
			""".formatted(brn));
		g2b("getPrcrmntCorpIndstrytyInfo02", """
			{"response":{"header":{"resultCode":"00"},"body":{"totalCount":2,"items":[
			 {"bizno":"%1$s","indstrytyNm":"소프트웨어사업자","indstrytyCd":"1468","vldPrdExprtDt":"","rprsntIndstrytyYn":"Y"},
			 {"bizno":"%1$s","indstrytyNm":"학술.연구용역","indstrytyCd":"1169","vldPrdExprtDt":"2027-03-31 00:00:00",
			  "rprsntIndstrytyYn":"N"}]}}}
			""".formatted(brn));
		// 공급물품은 101건이라 2쪽이다(쪽당 100건)
		g2b("getPrcrmntCorpSplyPrdctInfo02", products(1, 100, 101));
		g2b("getPrcrmntCorpSplyPrdctInfo02", products(101, 1, 101));
		UUID jobId = enqueue("G2B", "VENDOR");

		worker.runOnce();

		assertThat(jdbc.queryForMap("SELECT * FROM company_procurement_registrations WHERE company_id = ?", companyId))
			.containsEntry("region_code", "41135").containsEntry("employee_count", 38L)
			.containsEntry("address_line1", "경기도 성남시 분당구 대왕판교로");
		assertThat(jdbc.queryForMap("SELECT * FROM company_addresses WHERE company_id = ?", companyId))
			.containsEntry("address_type", "HEAD_OFFICE").containsEntry("source_type", "G2B");
		assertThat(observation("headquartersRegion").get("value_json").toString())
			.contains("\"sidoCode\": \"41\"", "\"sigunguCode\": \"41135\"", "\"sigunguName\": \"성남시 분당구\"");
		assertThat(observation("employeeCount").get("value_json").toString())
			.contains("\"count\": 38", "\"basis\": \"G2B_REGISTERED\"");
		assertThat(observation("procurementRegistration").get("value_json").toString())
			.contains("\"registered\": true", "\"registeredAt\": \"2015-05-07\"");
		assertThat(observation("establishedDate")).containsEntry("value_json", "\"2013-07-24\"");
		// 항목 사전 v3: 금융위 대체값·사업·제조 구분, 본사 등록이라 상세 주소는 본사이고 지점은 없다
		assertThat(observation("representativeName")).containsEntry("value_json", "\"김대표\"")
			.containsEntry("source_field_path", "/ceoNm");
		assertThat(observation("englishName")).containsEntry("value_json", "\"PLAINBIT\"");
		assertThat(observation("homepageUrl")).containsEntry("value_json", "\"plainbit.co.kr\"");
		assertThat(observation("headquartersAddress").get("value_json").toString())
			.contains("\"postalCode\": \"13494\"", "\"detail\": \"670, 504호\"");
		assertThat(observation("businessDivision").get("value_json").toString())
			.contains("\"code\": \"1\"", "\"name\": \"법인\"");
		assertThat(observation("manufacturingDivision").get("value_json").toString())
			.contains("\"code\": \"2\"", "\"name\": \"공급\"");
		// 본사 등록이면 나라장터 지점은 값 없음으로 남긴다(예전 지사 등록 값이 다시 뽑히지 않게)
		assertThat(observation("branchRegions")).containsEntry("value_status", "NOT_PROVIDED");
		assertThat(count("company_industry_registrations")).isEqualTo(2);
		assertThat(observation("industryCodes").get("value_json").toString())
			.contains("\"code\": \"1468\"", "\"isRepresentative\": true", "\"validUntil\": \"2027-03-31\"");
		assertThat(count("company_supply_products")).isEqualTo(101);
		assertThat(observation("supplyProducts").get("value_json").toString()).contains("\"productNo\": \"P101\"");
		assertThat(job(jobId)).containsEntry("job_status", "SUCCEEDED");
	}

	@Test
	void 지사로_등록한_업체의_주소는_본사가_아니라_지점으로_남긴다() {
		g2b("getPrcrmntCorpBasicInfo02", """
			{"response":{"header":{"resultCode":"00"},"body":{"totalCount":1,"items":[
			 {"bizno":"%s","corpNm":"테스트","rgnCd":"30200","rgnNm":"대전광역시 유성구","zip":"34141",
			  "adrs":"대전광역시 유성구 가정로 218","dtlAdrs":"508호","hdoffceDivNm":"지사","chgDt":"2026-09-04 07:01:38"}]}}}
			""".formatted(brn));
		g2b("getPrcrmntCorpIndstrytyInfo02", """
			{"response":{"header":{"resultCode":"00"},"body":{"totalCount":0,"items":[]}}}
			""");
		g2b("getPrcrmntCorpSplyPrdctInfo02", """
			{"response":{"header":{"resultCode":"00"},"body":{"totalCount":0,"items":[]}}}
			""");
		enqueue("G2B", "VENDOR");

		worker.runOnce();

		// 지사 등록이면 나라장터 본사 지역·주소는 값 없음으로 남긴다(예전 본사 등록 값이 다시 뽑히지 않게)
		assertThat(observation("headquartersRegion")).containsEntry("value_status", "NOT_PROVIDED");
		assertThat(observation("headquartersAddress")).containsEntry("value_status", "NOT_PROVIDED");
		Map<String, Object> branch = jdbc.queryForMap("""
			SELECT scope_json::text AS scope_json, value_json::text AS value_json FROM source_observations
			WHERE company_id = ? AND field_code = 'branchRegions'
			""", companyId);
		assertThat(branch.get("scope_json").toString()).contains("\"branchKey\": \"G2B\"");
		assertThat(branch.get("value_json").toString())
			.contains("\"sigunguCode\": \"30200\"", "\"address\": \"대전광역시 유성구 가정로 218\"", "\"detail\": \"508호\"");
		assertThat(jdbc.queryForMap("SELECT * FROM company_addresses WHERE company_id = ?", companyId))
			.containsEntry("address_type", "WORKPLACE");
	}

	@Test
	void 본사와_지사_등록이_바뀌면_새_확정본은_예전_본사_지역이나_지점을_쓰지_않고_이전_확정본은_그대로다() {
		vendorBasic("본사", "41135", "경기도 성남시 분당구", "경기도 성남시 분당구 대왕판교로");
		worker.runOnce();
		finalizer.finalizeProfile(companyId, "TEST");
		UUID headOfficeRevision = profiles.findLatestProfile(companyId, DataBasis.PUBLIC_ONLY).orElseThrow()
			.revisionId();
		assertThat(fields()).contains(ProfileFields.HEADQUARTERS_REGION).doesNotContain(ProfileFields.BRANCH_REGIONS);

		vendorBasic("지사", "30200", "대전광역시 유성구", "대전광역시 유성구 가정로 218");
		worker.runOnce();
		finalizer.finalizeProfile(companyId, "TEST");
		assertThat(fields()).contains(ProfileFields.BRANCH_REGIONS)
			.doesNotContain(ProfileFields.HEADQUARTERS_REGION, ProfileFields.HEADQUARTERS_ADDRESS);
		// 과거 확정본은 그때 값 그대로
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM company_profile_revision_values WHERE company_profile_revision_id = ?
			  AND field_code = 'headquartersRegion'
			""", Integer.class, headOfficeRevision)).isEqualTo(1);

		vendorBasic("본사", "41135", "경기도 성남시 분당구", "경기도 성남시 분당구 대왕판교로");
		worker.runOnce();
		finalizer.finalizeProfile(companyId, "TEST");
		assertThat(fields()).contains(ProfileFields.HEADQUARTERS_REGION).doesNotContain(ProfileFields.BRANCH_REGIONS);
	}

	@Test
	void 나라장터_지점의_이름과_코드가_다르면_시도를_비우고_충돌을_표시하며_주소는_그대로_둔다() {
		// 지역 코드는 경기(41135)인데 이름·주소는 서울
		vendorBasic("지사", "41135", "서울 강남구", "서울 강남구 테헤란로 1");

		worker.runOnce();

		String branch = observation("branchRegions").get("value_json").toString();
		assertThat(branch).contains("\"sidoConflict\": true", "\"sidoName\": null", "\"sidoCode\": null",
			"\"sigunguCode\": \"41135\"", "\"address\": \"서울 강남구 테헤란로 1\"");
	}

	@Test
	void 나라장터_본사의_이름과_코드가_다르면_본사_지역은_비우고_금융위_값으로_확정한다() {
		vendorBasic("본사", "41135", "서울 강남구", "서울 강남구 테헤란로 1");
		fsc("""
			{"response":{"header":{"resultCode":"00","resultMsg":"NORMAL SERVICE."},"body":{"totalCount":1,"items":{"item":[
			 {"bzno":"%1$s","corpNm":"테스트","enpEstbDt":"","smenpYn":"","fssCorpUnqNo":"","enpOzpno":"06236",
			  "enpBsadr":"서울특별시 강남구 테헤란로 1","lastOpegDt":"20261029"}]}}}}
			""".formatted(brn));
		enqueue("FSC", "CORP_OUTLINE");

		worker.runOnce();
		finalizer.finalizeProfile(companyId, "TEST");

		ProfileItem headquarters = profiles.findLatestProfile(companyId, DataBasis.PUBLIC_ONLY).orElseThrow()
			.item(ProfileFields.HEADQUARTERS_REGION).orElseThrow();
		assertThat(headquarters.sourceType()).isEqualTo("FSC_CORP_OUTLINE");
		assertThat(headquarters.value().toString()).contains("sidoName=서울특별시").doesNotContain("sidoConflict");
	}

	// 업종·물품은 0건인 나라장터 업체 수집 한 번(본사·지사 구분만 바꿔 가며 쓴다)
	private void vendorBasic(String division, String regionCode, String regionName, String address) {
		SERVER.reset();
		g2b("getPrcrmntCorpBasicInfo02", """
			{"response":{"header":{"resultCode":"00"},"body":{"totalCount":1,"items":[
			 {"bizno":"%s","corpNm":"테스트","rgnCd":"%s","rgnNm":"%s","zip":"34141","adrs":"%s","dtlAdrs":"1층",
			  "hdoffceDivNm":"%s","chgDt":"2026-09-04 07:01:38"}]}}}
			""".formatted(brn, regionCode, regionName, address, division));
		g2b("getPrcrmntCorpIndstrytyInfo02", """
			{"response":{"header":{"resultCode":"00"},"body":{"totalCount":0,"items":[]}}}
			""");
		g2b("getPrcrmntCorpSplyPrdctInfo02", """
			{"response":{"header":{"resultCode":"00"},"body":{"totalCount":0,"items":[]}}}
			""");
		enqueue("G2B", "VENDOR");
	}

	private List<String> fields() {
		return profiles.findLatestProfile(companyId, DataBasis.PUBLIC_ONLY).orElseThrow().items().stream()
			.map(ProfileItem::field).toList();
	}

	@Test
	void 조달업체_미등록은_정상_0건이고_업종_물품은_부르지_않는다() {
		g2b("getPrcrmntCorpBasicInfo02", """
			{"response":{"header":{"resultCode":"00"},"body":{"totalCount":0,"items":[]}}}
			""");
		UUID jobId = enqueue("G2B", "VENDOR");

		worker.runOnce();

		SERVER.verify();
		assertThat(observation("procurementRegistration").get("value_json").toString())
			.contains("\"registered\": false");
		assertThat(count("company_procurement_registrations")).isZero();
		assertThat(job(jobId)).containsEntry("job_status", "SUCCEEDED");
	}

	@Test
	void 나라장터_요청값_오류는_원천_오류로_재시도_대기다() {
		g2b("getPrcrmntCorpBasicInfo02", """
			{"nkoneps.com.response.ResponseError":{"header":{"resultCode":"08","resultMsg":"필수값 입력 에러"}}}
			""");
		UUID jobId = enqueue("G2B", "VENDOR");

		worker.runOnce();

		assertThat(job(jobId)).containsEntry("job_status", "QUEUED").containsEntry("error_code", "LOOKUP_FAILED");
		assertThat(jdbc.queryForObject("SELECT api_result_code FROM api_call WHERE external_api_sync_job_id = ?",
			String.class, jobId)).isEqualTo("08");
	}

	// 부정당 제재

	@Test
	void 제재는_기간_안의_제재만_유효하고_제재정지는_효력이_없다() {
		g2b("getUnptRsttCorpInfo02", """
			{"response":{"header":{"resultCode":"00"},"body":{"totalCount":2,"items":[
			 {"bizno":"%1$s","corpNm":"테스트","rsttBgnDate":"2026-02-26","rsttEndDate":"2099-11-25","insttCd":"1690000",
			  "insttNm":"방위사업청","lawordNm":"국가계약법-부정당제재근거법령","lawordArtclClause":"법27조제1항",
			  "unptRsttDocNm":"처분 통보 1","rsttProgrsNm":"제재정지"},
			 {"bizno":"%1$s","corpNm":"테스트","rsttBgnDate":"2026-01-01","rsttEndDate":"2099-12-31","insttCd":"1230000",
			  "insttNm":"조달청","lawordNm":"국가계약법-부정당제재근거법령","lawordArtclClause":"법27조제1항",
			  "lawordArtclClauseCdNm":"입찰 담합","unptRsttDocNm":"처분 통보 2","rsttProgrsNm":"제재"}]}}}
			""".formatted(brn));
		enqueue("G2B", "SANCTION");

		worker.runOnce();

		assertThat(jdbc.queryForMap("SELECT * FROM company_sanction_checks WHERE company_id = ?", companyId))
			.containsEntry("check_status", "FOUND").containsEntry("returned_count", 2L);
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM company_sanction_records r JOIN company_sanction_checks c
			  ON c.id = r.company_sanction_check_id WHERE c.company_id = ?
			""", Integer.class, companyId)).isEqualTo(2);
		String status = observation("sanctionStatus").get("value_json").toString();
		assertThat(status).contains("\"sanctioned\": true", "\"progress\": \"제재정지\"", "\"effective\": false",
			"\"reason\": \"입찰 담합\"", "\"lawName\": \"국가계약법-부정당제재근거법령\"");
	}

	@Test
	void 제재가_없으면_NOT_FOUND이고_제재_없음_관측을_남긴다() {
		g2b("getUnptRsttCorpInfo02", """
			{"response":{"header":{"resultCode":"00"},"body":{"totalCount":0,"items":[]}}}
			""");
		UUID jobId = enqueue("G2B", "SANCTION");

		worker.runOnce();

		assertThat(jdbc.queryForMap("SELECT * FROM company_sanction_checks WHERE company_id = ?", companyId))
			.containsEntry("check_status", "NOT_FOUND").containsEntry("returned_count", 0L);
		assertThat(observation("sanctionStatus").get("value_json").toString())
			.contains("\"sanctioned\": false", "\"records\": []");
		assertThat(job(jobId)).containsEntry("job_status", "SUCCEEDED");
	}

	@Test
	void 제재_효력은_진행_상태와_기간으로_판단한다() {
		LocalDate today = LocalDate.parse("2026-10-30");
		assertThat(G2bSanctionCollector.isEffective("제재정지", today.minusDays(1), today.plusDays(1), today)).isFalse();
		assertThat(G2bSanctionCollector.isEffective("제재", today.minusDays(1), today.plusDays(1), today)).isTrue();
		assertThat(G2bSanctionCollector.isEffective("제재", today.minusDays(10), today.minusDays(1), today)).isFalse();
		assertThat(G2bSanctionCollector.isEffective("재개", today, today, today)).isTrue();
	}

	// 나라장터 낙찰

	@Test
	void 낙찰은_최근_3년을_공고게시일_기준_7일씩_조회해_이_기업이_낙찰자인_건만_넣는다() {
		awardWindow(lastWindowStart(), """
			{"response":{"header":{"resultCode":"00","resultMsg":"정상"},"body":{"totalCount":2,"items":[
			 {"bidNtceNo":"R26BK00000001","bidNtceOrd":"000","bidClsfcNo":"0","rbidNo":"000","bidNtceNm":"데이터 구축 용역",
			  "bidwinnrNm":"주식회사 사이42","bidwinnrBizno":"%s","sucsfbidAmt":"45000000","sucsfbidRate":"90.433",
			  "rlOpengDt":"2026-10-12 11:07:07","dminsttNm":"충청북도 제천시","fnlSucsfDate":"2026-10-13"},
			 {"bidNtceNo":"R26BK00000002","bidNtceOrd":"000","bidClsfcNo":"0","rbidNo":"000","bidNtceNm":"다른 회사",
			  "bidwinnrBizno":"1111111111","sucsfbidAmt":"1000","fnlSucsfDate":"2026-10-14"}]}}}
			""".formatted(brn));
		awardOtherWindows();
		contracts("R26BK00000001", "{\"response\":{\"header\":{\"resultCode\":\"00\"},\"body\":{\"totalCount\":0}}}");
		UUID jobId = enqueue("G2B", "AWARD");

		worker.runOnce();

		Map<String, Object> award = jdbc.queryForMap("SELECT * FROM procurement_awards WHERE winner_business_no = ?",
			brn);
		assertThat(award).containsEntry("notice_no", "R26BK00000001").containsEntry("identity_status", "VERIFIED")
			.containsEntry("verified_award_business_key", "G2B:R26BK00000001-000-0-000")
			.containsEntry("award_amount_raw", "45000000").containsEntry("currency", "KRW")
			.containsEntry("demand_organization_name", "충청북도 제천시");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM procurement_awards WHERE winner_business_no = '1111111111' "
			+ "AND api_call_id IN (SELECT id FROM api_call WHERE external_api_sync_job_id = ?)", Integer.class, jobId))
			.isZero();
		// 구간마다 낙찰 1번 + 낙찰 1건의 계약 1번
		assertThat(jdbc.queryForObject("SELECT count(*) FROM api_call WHERE external_api_sync_job_id = ?",
			Integer.class, jobId)).isEqualTo(windows() + 1);
		assertThat(job(jobId)).containsEntry("job_status", "SUCCEEDED");
		assertThat(job(jobId).get("completion_evidence_json").toString()).contains("\"awards\": 1",
			"\"periodFrom\": \"" + periodFrom() + "\"");
		// 계약이 아직 없으면 낙찰만으로 수행 이력을 만든다(전체 금액, 역할 모름)
		Map<String, Object> project = jdbc.queryForMap("SELECT * FROM company_projects WHERE company_id = ?",
			companyId);
		assertThat(project).containsEntry("project_name", "데이터 구축 용역").containsEntry("amount_scope", "TOTAL_CONTRACT")
			.containsEntry("contract_amount", null).containsEntry("project_kind", "PROCUREMENT");
		assertThat(((BigDecimal) project.get("total_amount")).longValue()).isEqualTo(45_000_000L);
		PerformanceRecord record = records().getFirst();
		assertThat(record.type()).isEqualTo(PerformanceType.PROCUREMENT_AWARD);
		assertThat(record.amountScope()).isEqualTo(AmountScope.TOTAL_CONTRACT);
		assertThat(record.amountBasis()).isEqualTo(AmountBasis.SOURCE_STATED);
		assertThat(record.amountSourceType()).isEqualTo("G2B_AWARD");
		assertThat(record.amount()).isEqualTo(45_000_000L);
		assertThat(record.partyRole()).isNull();
		// 낙찰일은 계약일이 아니라 계약일로 넘기지 않는다. 공공 출처는 완료 정보를 넣지 않는다
		assertThat(record.contractDate()).isNull();
		assertThat(record.completionStatus()).isNull();
		assertThat(record.completedDate()).isNull();
	}

	@Test
	void 공동수급_계약은_최신_변경_차수와_지분율로_기업_몫을_계산하고_근거를_연결한다() {
		awardWindow(lastWindowStart(), """
			{"response":{"header":{"resultCode":"00"},"body":{"totalCount":1,"items":[
			 {"bidNtceNo":"R26BK00000003","bidNtceOrd":"000","bidClsfcNo":"0","rbidNo":"000","bidNtceNm":"상황관리 시스템",
			  "bidwinnrBizno":"%s","sucsfbidAmt":"100000000","dminsttNm":"부산경찰청","fnlSucsfDate":"2026-10-13"}]}}}
			""".formatted(brn));
		awardOtherWindows();
		String corpList = "[1^주계약업체^공동^주식회사 사이42^대표^대한민국^70^주식회사 사이42^^%s],"
			.formatted(brn) + "[2^도급업체^공동^주식회사 다인^대표^대한민국^30^주식회사 다인^^8298602572]";
		contracts("R26BK00000003", """
			{"response":{"header":{"resultCode":"00"},"body":{"totalCount":3,"items":[
			 {"untyCntrctNo":"R26TE00000001","dcsnCntrctNo":"","ntceNo":"R26BK00000003","cntrctNm":"상황관리 시스템",
			  "totCntrctAmt":"0","thtmCntrctAmt":"100000000","corpList":"%1$s"},
			 {"untyCntrctNo":"R26TE00000002","dcsnCntrctNo":"R26TA0000000100","ntceNo":"R26BK00000003",
			  "cntrctNm":"상황관리 시스템","cmmnCntrctYn":"Y","totCntrctAmt":"0","thtmCntrctAmt":"100000000",
			  "cntrctCnclsDate":"2026-10-13","cntrctInsttNm":"부산경찰청","wbgnDate":"2026-10-14",
			  "ttalScmpltDate":"2026-12-10","corpList":"%1$s"},
			 {"untyCntrctNo":"R26TE00000003","dcsnCntrctNo":"R26TA0000000101","ntceNo":"R26BK00000003",
			  "cntrctNm":"상황관리 시스템(변경)","cmmnCntrctYn":"Y","totCntrctAmt":"0","thtmCntrctAmt":"120000000",
			  "cntrctCnclsDate":"2026-10-13","cntrctInsttNm":"부산경찰청","wbgnDate":"2026-10-14",
			  "ttalScmpltDate":"2026-12-31","chgDt":"2026-10-20 10:00:00","corpList":"%1$s"}]}}}
			""".formatted(corpList));
		UUID jobId = enqueue("G2B", "AWARD");

		worker.runOnce();

		assertThat(job(jobId)).containsEntry("job_status", "SUCCEEDED");
		assertThat(jdbc.queryForMap("SELECT * FROM procurement_contracts WHERE internal_contract_key = ?",
			"G2B:R26TA00000001")).containsEntry("contract_status", "CHANGED")
			.containsEntry("contract_name", "상황관리 시스템(변경)");
		assertThat(jdbc.queryForList("""
			SELECT c.change_sequence FROM procurement_contract_changes c
			JOIN procurement_contracts p ON p.id = c.procurement_contract_id
			WHERE p.internal_contract_key = 'G2B:R26TA00000001' ORDER BY c.change_sequence
			""", String.class)).containsExactly("00", "01");
		Map<String, Object> relation = jdbc.queryForMap("SELECT * FROM company_contract_relations WHERE company_id = ?",
			companyId);
		assertThat(relation).containsEntry("party_role", "JOINT_LEAD").containsEntry("verification_status", "VERIFIED");
		assertThat((BigDecimal) relation.get("share_rate")).isEqualByComparingTo("70");
		assertThat(((BigDecimal) relation.get("attributed_amount")).longValue()).isEqualTo(84_000_000L);
		Map<String, Object> project = jdbc.queryForMap("SELECT * FROM company_projects WHERE company_id = ?",
			companyId);
		assertThat(project).containsEntry("amount_scope", "COMPANY_SHARE").containsEntry("client_name", "부산경찰청")
			.containsEntry("end_date", java.sql.Date.valueOf("2026-12-31"));
		assertThat(((BigDecimal) project.get("total_amount")).longValue()).isEqualTo(120_000_000L);
		assertThat(jdbc.queryForList("""
			SELECT source_role FROM company_project_sources WHERE company_project_id = ? ORDER BY source_role
			""", String.class, project.get("id"))).containsExactly("PRIMARY", "SUPPORTING");

		List<PerformanceRecord> records = records();
		assertThat(records).hasSize(1);
		PerformanceRecord record = records.getFirst();
		assertThat(record.recordId()).isEqualTo(project.get("id"));
		assertThat(record.type()).isEqualTo(PerformanceType.PROCUREMENT_CONTRACT);
		// 계약 체결일(cntrctCnclsDate)은 넘기고, 공공 출처의 완료 정보는 비운다(수집 시점 추정이라)
		assertThat(record.contractDate()).isEqualTo(java.time.LocalDate.of(2026, 10, 13));
		assertThat(record.completionStatus()).isNull();
		assertThat(record.completedDate()).isNull();
		assertThat(record.partyRole()).isEqualTo(PartyRole.JOINT_LEAD);
		assertThat(record.shareRate()).isEqualByComparingTo("70");
		assertThat(record.amount()).isEqualTo(84_000_000L);
		assertThat(record.amountScope()).isEqualTo(AmountScope.COMPANY_SHARE);
		assertThat(record.amountBasis()).isEqualTo(AmountBasis.COMPUTED_FROM_SHARE);
		assertThat(record.amountSourceType()).isEqualTo("G2B_CONTRACT");
		assertThat(record.sourceType()).isEqualTo("G2B_AWARD");
		assertThat(record.verificationStatus()).isEqualTo("PUBLIC_SOURCE_CONFIRMED");
		// 수행 이력 근거는 확정 버전의 056이고 지금 사용할 수 있으며 프로젝트 근거(092)로도 연결된다
		assertThat(record.evidenceIds()).hasSize(1);
		UUID revisionId = profiles.findLatestProfile(companyId, DataBasis.PUBLIC_ONLY).orElseThrow().revisionId();
		assertThat(profiles.findEvidenceAvailability(companyId, DataBasis.PUBLIC_ONLY, revisionId, record.evidenceIds()))
			.extracting(EvidenceAvailability::status).containsExactly(EvidenceAvailability.Status.AVAILABLE);
		assertThat(jdbc.queryForObject("""
			SELECT evidence_role FROM company_project_evidence WHERE company_project_id = ?
			""", String.class, project.get("id"))).isEqualTo("CONTRACT_PROOF");
		// 수행 이력 관측은 프로필 항목이 아니다
		assertThat(profiles.findLatestProfile(companyId, DataBasis.PUBLIC_ONLY).orElseThrow().items())
			.extracting(ProfileItem::field).doesNotContain(ProcurementProjects.PERFORMANCE_FIELD);
	}

	@Test
	void 계약_금액과_기업_몫_규칙() {
		ContractRecord joint = contract("0", "575593260");
		assertThat(ProcurementProjects.contractTotal(joint)).isEqualByComparingTo("575593260");
		assertThat(ProcurementProjects.contractTotal(contract("480315000", "231931000")))
			.isEqualByComparingTo("480315000");
		Party sole = new Party("1", "주계약업체", "단독", "사이42", "100", brn);
		assertThat(ProcurementProjects.role(sole)).isEqualTo(PartyRole.SOLE);
		assertThat(ProcurementProjects.role(new Party("2", "도급업체", "공동", "다인", "30", "1"))).isEqualTo(
			PartyRole.JOINT_MEMBER);
		var soleShare = ProcurementProjects.share(new BigDecimal("500"), PartyRole.SOLE, new BigDecimal("100"));
		assertThat(soleShare.basis()).isEqualTo(AmountBasis.SOURCE_STATED);
		// 원 미만 버림
		assertThat(ProcurementProjects.share(new BigDecimal("1000"), PartyRole.JOINT_LEAD, new BigDecimal("33.333"))
			.companyAmount()).isEqualByComparingTo("333");
		var unknownShare = ProcurementProjects.share(new BigDecimal("1000"), PartyRole.JOINT_MEMBER, null);
		assertThat(unknownShare.scope()).isEqualTo(AmountScope.TOTAL_CONTRACT);
		assertThat(unknownShare.companyAmount()).isNull();
	}

	private static ContractRecord contract(String total, String thisTerm) {
		return new ContractRecord(0, "N", "U", "D00", "계약", "Y", null, null, null, total, thisTerm, null, null, null,
			null, null, List.of());
	}

	private void contracts(String noticeNo, String body) {
		SERVER.expect(requestTo(allOf(startsWith(CONTRACT_URL), containsString("ntceNo=" + noticeNo))))
			.andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
	}

	// 확정한 최신 PUBLIC_ONLY 버전의 수행 이력
	private List<PerformanceRecord> records() {
		finalizer.finalizeProfile(companyId, "TEST");
		return profiles.findPerformanceRecords(companyId, DataBasis.PUBLIC_ONLY);
	}

	@Test
	void 낙찰_조회가_중간에_실패하면_받은_구간까지_남기고_그_구간부터_다시_한다() {
		LocalDate failing = periodFrom().plusDays(2L * G2bAwardClient.MAX_PERIOD_DAYS);
		SERVER.expect(requestTo(awardWindowUrl(failing))).andRespond(withServerError());
		awardOtherWindows();
		UUID jobId = enqueue("G2B", "AWARD");

		worker.runOnce();

		assertThat(job(jobId)).containsEntry("job_status", "QUEUED").containsEntry("error_code", "LOOKUP_FAILED");
		assertThat(jdbc.queryForMap("SELECT checkpoint_json::text AS checkpoint FROM external_api_sync_jobs WHERE id = ?",
			jobId).get("checkpoint").toString()).contains("\"nextFrom\": \"" + failing + "\"",
			"\"periodFrom\": \"" + periodFrom() + "\"", "\"range\": \"FULL\"");
	}

	@Test
	void 낙찰_정기_갱신은_지난_성공_끝_날짜_180일_전부터_오늘까지만_받는다() {
		LocalDate coveredUntil = today().minusDays(30);
		succeededAward(coveredUntil);
		awardOtherWindows();
		UUID jobId = enqueueAward(ProfileSyncMode.REFRESH);

		worker.runOnce();

		LocalDate from = coveredUntil.minusDays(G2bAwardCollector.RECENT_OVERLAP_DAYS);
		assertThat(job(jobId)).containsEntry("job_status", "SUCCEEDED");
		assertThat(job(jobId).get("completion_evidence_json").toString()).contains("\"range\": \"RECENT\"",
			"\"periodFrom\": \"" + from + "\"", "\"periodTo\": \"" + today() + "\"");
		assertThat(awardCalls(jobId)).isEqualTo(windows(from, today()));
		assertThat(awardCallFrom(jobId)).isEqualTo(from);
	}

	@Test
	void 처음_구축_요청은_지난_성공이_있어도_3년_전체를_받는다() {
		succeededAward(today().minusDays(30));
		awardOtherWindows();
		UUID jobId = enqueueAward(ProfileSyncMode.INITIAL_BUILD);

		worker.runOnce();

		assertThat(job(jobId).get("completion_evidence_json").toString()).contains("\"range\": \"FULL\"",
			"\"periodFrom\": \"" + periodFrom() + "\"");
		assertThat(awardCalls(jobId)).isEqualTo(windows());
	}

	@Test
	void 공공_자료_기준_시각_전의_성공은_보지_않고_3년_전체를_받는다() {
		UUID before = succeededAward(today().minusDays(30));
		// 기업 정리(재가입 전): 그 전에 요청한 수집은 프로필에 쓰지 않는다
		jdbc.update("""
			UPDATE companies SET public_data_reset_at =
			    (SELECT requested_at + interval '1 millisecond' FROM external_api_sync_jobs WHERE id = ?)
			WHERE id = ?
			""", before, companyId);
		awardOtherWindows();
		UUID jobId = enqueueAward(ProfileSyncMode.REFRESH);

		worker.runOnce();

		assertThat(job(jobId).get("completion_evidence_json").toString()).contains("\"range\": \"FULL\"",
			"\"periodFrom\": \"" + periodFrom() + "\"");
	}

	@Test
	void 갱신_시작일이_3년_시작일보다_앞서면_3년_시작일부터_받는다() {
		succeededAward(periodFrom().plusDays(30));
		awardOtherWindows();
		UUID jobId = enqueueAward(ProfileSyncMode.REFRESH);

		worker.runOnce();

		assertThat(job(jobId).get("completion_evidence_json").toString()).contains("\"range\": \"RECENT\"",
			"\"periodFrom\": \"" + periodFrom() + "\"");
	}

	@Test
	void 갱신이_중간에_실패해도_다시_할_때_같은_기간을_받는다() {
		LocalDate coveredUntil = today().minusDays(30);
		LocalDate from = coveredUntil.minusDays(G2bAwardCollector.RECENT_OVERLAP_DAYS);
		LocalDate failing = from.plusDays(G2bAwardClient.MAX_PERIOD_DAYS);
		succeededAward(coveredUntil);
		SERVER.expect(requestTo(awardWindowUrl(failing))).andRespond(withServerError());
		awardOtherWindows();
		UUID jobId = enqueueAward(ProfileSyncMode.REFRESH);

		worker.runOnce();
		assertThat(job(jobId)).containsEntry("job_status", "QUEUED");
		// 그 사이 다른 성공 기록이 생겨도(끝 날짜가 바뀌어도) 이 작업은 처음 정한 기간을 이어 받는다
		succeededAward(today());
		jdbc.update("UPDATE external_api_sync_jobs SET next_retry_at = NULL WHERE id = ?", jobId);
		worker.runOnce();

		assertThat(job(jobId)).containsEntry("job_status", "SUCCEEDED");
		assertThat(job(jobId).get("completion_evidence_json").toString()).contains("\"range\": \"RECENT\"",
			"\"periodFrom\": \"" + from + "\"");
		assertThat(awardCallFrom(jobId)).isEqualTo(from);
	}

	@Test
	void 첫_구간에서_실패해도_다시_할_때_같은_기간을_받는다() {
		LocalDate coveredUntil = today().minusDays(30);
		LocalDate from = coveredUntil.minusDays(G2bAwardCollector.RECENT_OVERLAP_DAYS);
		succeededAward(coveredUntil);
		SERVER.expect(requestTo(awardWindowUrl(from))).andRespond(withServerError());
		awardOtherWindows();
		UUID jobId = enqueueAward(ProfileSyncMode.REFRESH);

		worker.runOnce();
		// 첫 구간을 받기 전에 실패해도 기간은 이미 저장돼 있다
		assertThat(job(jobId)).containsEntry("job_status", "QUEUED");
		assertThat(checkpoint(jobId)).contains("\"periodFrom\": \"" + from + "\"", "\"nextFrom\": \"" + from + "\"",
			"\"range\": \"RECENT\"");
		succeededAward(today());
		jdbc.update("UPDATE external_api_sync_jobs SET next_retry_at = NULL WHERE id = ?", jobId);
		worker.runOnce();

		assertThat(job(jobId)).containsEntry("job_status", "SUCCEEDED");
		assertThat(job(jobId).get("completion_evidence_json").toString()).contains("\"periodFrom\": \"" + from + "\"");
	}

	@Test
	void 실패로_끝난_수집은_다음_작업이_받은_데_다음부터_이어_받는다() {
		LocalDate failing = periodFrom().plusDays(2L * G2bAwardClient.MAX_PERIOD_DAYS);
		SERVER.expect(requestTo(awardWindowUrl(failing))).andRespond(withServerError());
		awardOtherWindows();
		UUID failed = enqueue("G2B", "AWARD");
		worker.runOnce();
		// 일일 호출 한도 등으로 재시도를 다 써서 실패로 끝났다
		endAsFailed(failed);

		UUID next = enqueueAward(ProfileSyncMode.REFRESH);
		worker.runOnce();

		assertThat(job(next)).containsEntry("job_status", "SUCCEEDED");
		assertThat(job(next).get("completion_evidence_json").toString()).contains("\"range\": \"FULL\"",
			"\"periodFrom\": \"" + periodFrom() + "\"");
		// 앞의 두 구간은 다시 부르지 않는다
		assertThat(awardCallFrom(next)).isEqualTo(failing);
		assertThat(awardCalls(next)).isEqualTo(windows(failing, today()));
	}

	@Test
	void 처음부터_다시_수집은_실패한_정기_갱신을_이어_받지_않고_3년_전체를_받는다() {
		LocalDate coveredUntil = today().minusDays(30);
		LocalDate failing = coveredUntil.minusDays(G2bAwardCollector.RECENT_OVERLAP_DAYS)
			.plusDays(2L * G2bAwardClient.MAX_PERIOD_DAYS);
		succeededAward(coveredUntil);
		SERVER.expect(requestTo(awardWindowUrl(failing))).andRespond(withServerError());
		awardOtherWindows();
		UUID failed = enqueueAward(ProfileSyncMode.REFRESH);
		worker.runOnce();
		endAsFailed(failed);

		UUID rebuild = enqueueAward(ProfileSyncMode.INITIAL_BUILD);
		worker.runOnce();

		assertThat(job(rebuild)).containsEntry("job_status", "SUCCEEDED");
		assertThat(job(rebuild).get("completion_evidence_json").toString()).contains("\"range\": \"FULL\"",
			"\"periodFrom\": \"" + periodFrom() + "\"");
		assertThat(awardCallFrom(rebuild)).isEqualTo(periodFrom());
	}

	@Test
	void 공공_자료_기준_시각_전의_실패는_이어_받지_않는다() {
		LocalDate failing = periodFrom().plusDays(2L * G2bAwardClient.MAX_PERIOD_DAYS);
		SERVER.expect(requestTo(awardWindowUrl(failing))).andRespond(withServerError());
		awardOtherWindows();
		UUID failed = enqueue("G2B", "AWARD");
		worker.runOnce();
		endAsFailed(failed);
		jdbc.update("""
			UPDATE companies SET public_data_reset_at =
			    (SELECT requested_at + interval '1 millisecond' FROM external_api_sync_jobs WHERE id = ?)
			WHERE id = ?
			""", failed, companyId);

		UUID next = enqueueAward(ProfileSyncMode.REFRESH);
		worker.runOnce();

		assertThat(job(next)).containsEntry("job_status", "SUCCEEDED");
		assertThat(awardCallFrom(next)).isEqualTo(periodFrom());
	}

	private void endAsFailed(UUID jobId) {
		jdbc.update("""
			UPDATE external_api_sync_jobs SET job_status = 'FAILED', next_retry_at = NULL,
			    completed_at = GREATEST(now(), requested_at, started_at)
			WHERE id = ?
			""", jobId);
	}

	private String checkpoint(UUID jobId) {
		return jdbc.queryForObject("SELECT checkpoint_json::text FROM external_api_sync_jobs WHERE id = ?", String.class,
			jobId);
	}

	@Test
	void 정기_갱신은_최근_구간_밖의_진행_중_계약을_다시_조회해_변경계약을_반영한다() {
		// 3년 전 공고: 진행 중 계약(종료일이 앞으로) 하나, 이미 끝난 계약 하나
		LocalDate openNotice = periodFrom();
		LocalDate doneNotice = periodFrom().plusDays(G2bAwardClient.MAX_PERIOD_DAYS);
		awardWindow(openNotice, awardBody("R23BK00000011", openNotice.plusDays(10)));
		awardWindow(doneNotice, awardBody("R23BK00000012", doneNotice.plusDays(10)));
		awardOtherWindows();
		contracts("R23BK00000011", contractBody("R23BK00000011", "R23TA0000001100", "100000000",
			openNotice.plusDays(20), today().plusDays(300)));
		contracts("R23BK00000012", contractBody("R23BK00000012", "R23TA0000001200", "50000000",
			doneNotice.plusDays(20), doneNotice.plusDays(120)));
		// 갱신 때의 응답: 진행 중 계약이 증액됐다(순서 무관 기대라 같은 주소는 등록한 순서대로 하나씩 쓰인다).
		// 끝난 계약은 두 번째 기대를 등록하지 않아, 다시 조회하면 실패한다
		contracts("R23BK00000011", contractBody("R23BK00000011", "R23TA0000001101", "150000000",
			openNotice.plusDays(20), today().plusDays(400)));
		UUID full = enqueue("G2B", "AWARD");
		worker.runOnce();
		assertThat(job(full)).containsEntry("job_status", "SUCCEEDED");
		assertThat(projectTotal("R23BK00000011 용역")).isEqualTo(100_000_000L);

		UUID refresh = enqueueAward(ProfileSyncMode.REFRESH);
		worker.runOnce();

		assertThat(job(refresh)).containsEntry("job_status", "SUCCEEDED");
		assertThat(job(refresh).get("completion_evidence_json").toString()).contains("\"range\": \"RECENT\"",
			"\"contractsRechecked\": 1", "\"contractsUpdated\": 1");
		assertThat(projectTotal("R23BK00000011 용역")).isEqualTo(150_000_000L);
		assertThat(jdbc.queryForObject("SELECT end_date FROM company_projects WHERE company_id = ? AND project_name = ?",
			java.sql.Date.class, companyId, "R23BK00000011 용역")).isEqualTo(java.sql.Date.valueOf(today().plusDays(400)));
		SERVER.verify();
	}

	@Test
	void 진행_중_계약을_다시_조회했는데_계약이_없으면_기존_실적을_그대로_둔다() {
		LocalDate openNotice = periodFrom();
		awardWindow(openNotice, awardBody("R23BK00000021", openNotice.plusDays(10)));
		awardOtherWindows();
		contracts("R23BK00000021", contractBody("R23BK00000021", "R23TA0000002100", "100000000",
			openNotice.plusDays(20), today().plusDays(300)));
		// 갱신 때 다시 조회하니 일시적으로 계약이 빠져 있다
		contracts("R23BK00000021", "{\"response\":{\"header\":{\"resultCode\":\"00\"},\"body\":{\"totalCount\":0}}}");
		UUID full = enqueue("G2B", "AWARD");
		worker.runOnce();
		assertThat(job(full)).containsEntry("job_status", "SUCCEEDED");
		UUID refresh = enqueueAward(ProfileSyncMode.REFRESH);
		worker.runOnce();

		assertThat(job(refresh)).containsEntry("job_status", "SUCCEEDED");
		assertThat(job(refresh).get("completion_evidence_json").toString()).contains("\"contractsRechecked\": 1",
			"\"contractsUpdated\": 0");
		assertThat(projectTotal("R23BK00000021 용역")).isEqualTo(100_000_000L);
		assertThat(records()).singleElement()
			.satisfies(record -> assertThat(record.type()).isEqualTo(PerformanceType.PROCUREMENT_CONTRACT));
		SERVER.verify();
	}

	private long projectTotal(String projectName) {
		return jdbc.queryForObject("SELECT total_amount FROM company_projects WHERE company_id = ? AND project_name = ?",
			BigDecimal.class, companyId, projectName).longValue();
	}

	// 이 기업이 낙찰자인 낙찰 1건(공고명 = "{공고번호} 용역")
	private String awardBody(String noticeNo, LocalDate awardDate) {
		return """
			{"response":{"header":{"resultCode":"00","resultMsg":"정상"},"body":{"totalCount":1,"items":[
			 {"bidNtceNo":"%s","bidNtceOrd":"000","bidClsfcNo":"0","rbidNo":"000","bidNtceNm":"%s 용역",
			  "bidwinnrNm":"주식회사 사이42","bidwinnrBizno":"%s","sucsfbidAmt":"90000000","sucsfbidRate":"90.1",
			  "dminsttNm":"테스트기관","fnlSucsfDate":"%s"}]}}}
			""".formatted(noticeNo, noticeNo, brn, awardDate);
	}

	// 이 기업 단독 계약 1건(계약명 = "{공고번호} 용역")
	private String contractBody(String noticeNo, String decisionNo, String amount, LocalDate concluded,
		LocalDate end) {
		String corpList = "[1^주계약업체^단독^주식회사 사이42^대표^대한민국^100^주식회사 사이42^^%s]".formatted(brn);
		return """
			{"response":{"header":{"resultCode":"00"},"body":{"totalCount":1,"items":[
			 {"untyCntrctNo":"%2$s-U","dcsnCntrctNo":"%2$s","ntceNo":"%1$s","cntrctNm":"%1$s 용역",
			  "totCntrctAmt":"%3$s","thtmCntrctAmt":"%3$s","cntrctCnclsDate":"%4$s","cntrctInsttNm":"테스트기관",
			  "wbgnDate":"%4$s","ttalScmpltDate":"%5$s","corpList":"%6$s"}]}}}
			""".formatted(noticeNo, decisionNo, amount, concluded, end, corpList);
	}

	// 지난 성공 낙찰 수집(완료 기록에 받은 기간)
	private UUID succeededAward(LocalDate coveredUntil) {
		UUID jobId = enqueue("G2B", "AWARD");
		jdbc.update("""
			UPDATE external_api_sync_jobs SET job_status = 'SUCCEEDED', collection_complete = true,
			    started_at = requested_at, completed_at = requested_at, completion_evidence_json = CAST(? AS jsonb)
			WHERE id = ?
			""", "{\"schema_version\": 1, \"periodFrom\": \"" + periodFrom() + "\", \"periodTo\": \"" + coveredUntil
			+ "\", \"range\": \"FULL\"}", jobId);
		return jobId;
	}

	private UUID enqueueAward(ProfileSyncMode mode) {
		return jobs.enqueue(new EnqueueCommand(companyId, "G2B", "AWARD", Map.of("bizno", brn, SourceRecords.SCOPE_MODE, mode.name()),
			Map.of(), "test:" + UUID.randomUUID())).jobId();
	}

	private int awardCalls(UUID jobId) {
		return jdbc.queryForObject("SELECT count(*) FROM api_call WHERE external_api_sync_job_id = ? "
			+ "AND operation_name = ?", Integer.class, jobId, G2bAwardClient.OPERATION);
	}

	// 이 작업이 조회한 가장 이른 공고게시일
	private LocalDate awardCallFrom(UUID jobId) {
		return LocalDate.parse(jdbc.queryForObject("SELECT min(request_params_json ->> 'inqryBgnDt') FROM api_call "
			+ "WHERE external_api_sync_job_id = ? AND operation_name = ?", String.class, jobId, G2bAwardClient.OPERATION)
			.substring(0, 8), BASIC);
	}

	private static LocalDate today() {
		return LocalDate.now(SourceRecords.KST);
	}

	// 3년 전 그 달 1일에서 180일 앞(공고게시일 기준으로 3년 안 낙찰을 빠뜨리지 않게)
	private static LocalDate periodFrom() {
		LocalDate floor = YearMonth.from(today().minusYears(G2bAwardCollector.YEARS)).atDay(1)
			.minusDays(G2bAwardCollector.RECENT_OVERLAP_DAYS);
		assertThat(G2bAwardCollector.floor(today())).isEqualTo(floor);
		return floor;
	}

	// 수집 기간을 7일씩 나눈 구간 수
	private static int windows() {
		return windows(periodFrom(), today());
	}

	private static int windows(LocalDate from, LocalDate to) {
		return (int) (ChronoUnit.DAYS.between(from, to) / G2bAwardClient.MAX_PERIOD_DAYS) + 1;
	}

	// 오늘이 들어 있는 마지막 구간의 시작일
	private static LocalDate lastWindowStart() {
		return periodFrom().plusDays((long) (windows() - 1) * G2bAwardClient.MAX_PERIOD_DAYS);
	}

	// 공고게시일(inqryDiv=1) 기준, 시작일 00:00 ~ 6일 뒤(또는 오늘) 23:59
	private static Matcher<String> awardWindowUrl(LocalDate start) {
		LocalDate end = start.plusDays(G2bAwardClient.MAX_PERIOD_DAYS - 1);
		if (end.isAfter(today())) {
			end = today();
		}
		return allOf(startsWith(AWARD_URL), containsString("inqryDiv=1"),
			containsString("inqryBgnDt=" + start.format(BASIC) + "0000"),
			containsString("inqryEndDt=" + end.format(BASIC) + "2359"));
	}

	private void awardWindow(LocalDate start, String body) {
		SERVER.expect(requestTo(awardWindowUrl(start))).andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
	}

	// 나머지 구간은 0건(먼저 등록한 특정 구간 기대가 우선 맞는다)
	private void awardOtherWindows() {
		SERVER.expect(ExpectedCount.manyTimes(), requestTo(startsWith(AWARD_URL))).andRespond(withSuccess("""
			{"response":{"header":{"resultCode":"00","resultMsg":"정상"},"body":{"numOfRows":100,"pageNo":1,"totalCount":0}}}
			""", MediaType.APPLICATION_JSON));
	}

	// 국민연금

	@Test
	void 국민연금은_유일하게_맞는_사업장의_최신_월_가입자_수를_남긴다() {
		companyName("주식회사 사이42");
		headquartersRegion("41590");
		npsSearch(npsRow("1001", "202608", "(주)사이42", "41", "597", "1")
			+ "," + npsRow("2001", "202609", "（주）사이42(SAI42)", "41", "597", "1")
			+ "," + npsRow("2002", "202609", "사이42건설", "41", "597", "1"), 3);
		npsDetail("""
			{"response":{"header":{"resultCode":"00"},"body":{"items":{"item":{"jnngpCnt":42,"crrmmNtcAmt":15000000,
			 "adptDt":"20190816","scsnDt":"00010101","vldtVlKrnNm":"응용 소프트웨어 개발 및 공급업"}},"totalCount":1}}}
			""");
		UUID jobId = enqueue("NPS", "WORKPLACE");

		worker.runOnce();

		// 최신 월(202609) 행만 후보이고, 대조를 통과한 1건만 승인한다
		assertThat(jdbc.queryForList("""
			SELECT candidate_business_key, review_status FROM company_match_candidates
			WHERE company_id = ? AND candidate_type = 'NPS_WORKPLACE' ORDER BY candidate_business_key
			""", companyId)).extracting(row -> row.get("candidate_business_key") + ":" + row.get("review_status"))
			.containsExactly("2001:APPROVED", "2002:UNREVIEWED");
		assertThat(jdbc.queryForMap("SELECT * FROM company_workplaces WHERE company_id = ?", companyId))
			.containsEntry("workplace_type", "UNKNOWN").containsEntry("verification_status", "VERIFIED")
			.containsEntry("legal_dong_sigungu_code", "597");
		Map<String, Object> snapshot = jdbc.queryForMap("""
			SELECT s.* FROM company_employment_snapshots s JOIN company_workplaces w ON w.id = s.company_workplace_id
			WHERE w.company_id = ?
			""", companyId);
		assertThat(snapshot).containsEntry("subscriber_count", 42L).containsEntry("source_sequence", "2001")
			.containsEntry("basis_month", java.sql.Date.valueOf("2026-09-01")).containsEntry("withdrawn_date", null)
			.containsEntry("valid_value_name", "응용 소프트웨어 개발 및 공급업");
		assertThat(snapshot.get("company_match_candidate_id")).isNotNull();
		Map<String, Object> subscribers = jdbc.queryForMap("""
			SELECT value_json::text AS value_json, scope_json::text AS scope_json, verification_status, value_status
			FROM source_observations WHERE company_id = ? AND field_code = 'npsSubscriberCount'
			""", companyId);
		assertThat(subscribers).containsEntry("value_json", "42").containsEntry("scope_json", "{\"month\": \"2026-09\"}")
			.containsEntry("verification_status", "VERIFIED").containsEntry("value_status", "PRESENT");
		assertThat(job(jobId)).containsEntry("job_status", "SUCCEEDED");
	}

	@Test
	void 국민연금_사업장이_여러_곳이면_후보만_남기고_값을_만들지_않는다() {
		companyName("주식회사 사이42");
		headquartersRegion("41590");
		npsSearch(npsRow("2001", "202609", "주식회사 사이42", "41", "597", "1")
			+ "," + npsRow("2003", "202609", "(주)사이42", "41", "590", "1"), 2);
		UUID jobId = enqueue("NPS", "WORKPLACE");

		worker.runOnce();

		SERVER.verify();
		assertThat(jdbc.queryForList("""
			SELECT review_status FROM company_match_candidates WHERE company_id = ? AND candidate_type = 'NPS_WORKPLACE'
			""", String.class, companyId)).containsExactly("UNREVIEWED", "UNREVIEWED");
		assertThat(count("company_workplaces")).isZero();
		assertThat(count("source_observations")).isEqualTo(1);
		assertThat(job(jobId)).containsEntry("job_status", "SUCCEEDED");
	}

	@Test
	void 국민연금_검색이_쪽_상한을_넘으면_유일해_보여도_자동_승인하지_않고_완료로_두지_않는다() {
		companyName("주식회사 사이42");
		headquartersRegion("41590");
		int total = NpsWorkplaceClient.ROWS * NpsWorkplaceCollector.MAX_PAGES + 1;
		for (int page = 1; page <= NpsWorkplaceCollector.MAX_PAGES; page++) {
			npsSearch(npsRow("2001", "202609", "주식회사 사이42", "41", "590", "1"), total);
		}
		UUID jobId = enqueue("NPS", "WORKPLACE");

		worker.runOnce();

		SERVER.verify();
		assertThat(jdbc.queryForList("""
			SELECT review_status FROM company_match_candidates WHERE company_id = ? AND candidate_type = 'NPS_WORKPLACE'
			""", String.class, companyId)).containsExactly("UNREVIEWED");
		assertThat(count("company_workplaces")).isZero();
		assertThat(job(jobId)).containsEntry("job_status", "FAILED")
			.containsEntry("error_code", SourceRecords.PAGE_LIMIT_EXCEEDED);
	}

	@Test
	void 국민연금_지역이_다르거나_탈퇴한_사업장은_대조를_통과하지_않는다() {
		companyName("주식회사 사이42");
		headquartersRegion("11680");
		npsSearch(npsRow("2001", "202609", "주식회사 사이42", "41", "597", "1")
			+ "," + npsRow("2002", "202609", "주식회사 사이42", "11", "680", "2"), 2);
		enqueue("NPS", "WORKPLACE");

		worker.runOnce();

		assertThat(count("company_workplaces")).isZero();
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM company_match_candidates WHERE company_id = ? AND review_status = 'UNREVIEWED'
			""", Integer.class, companyId)).isEqualTo(2);
	}

	@Test
	void 본사_지역_코드를_모르면_이름으로_연결하되_확인되지_않은_값이다() {
		companyName("주식회사 사이42");
		npsSearch(npsRow("2001", "202609", "주식회사 사이42", "41", "597", "1"), 1);
		npsDetail("""
			{"response":{"header":{"resultCode":"00"},"body":{"items":{"item":{"jnngpCnt":7,"scsnDt":"00010101"}}}}}
			""");
		enqueue("NPS", "WORKPLACE");

		worker.runOnce();

		assertThat(observation("npsSubscriberCount")).containsEntry("value_json", "7");
		assertThat(jdbc.queryForObject("""
			SELECT verification_status FROM source_observations WHERE company_id = ? AND field_code = 'npsSubscriberCount'
			""", String.class, companyId)).isEqualTo("UNVERIFIED");
	}

	@Test
	void 국민연금을_같은_달에_다시_받아도_사업장마다_후보는_하나이고_승인도_하나다() {
		companyName("주식회사 사이42");
		headquartersRegion("41590");
		for (int run = 0; run < 3; run++) {
			npsSearch(npsRow("2001", "202609", "주식회사 사이42", "41", "597", "1")
				+ "," + npsRow("2002", "202609", "사이42건설", "41", "597", "1"), 2);
			npsDetail(NPS_DETAIL);
		}

		int searchCalls = 0;
		for (int run = 0; run < 3; run++) {
			UUID jobId = enqueue("NPS", "WORKPLACE");
			worker.runOnce();
			searchCalls += jdbc.queryForObject("""
				SELECT count(*) FROM api_call WHERE operation_name = 'getBassInfoSearchV2' AND external_api_sync_job_id = ?
				""", Integer.class, jobId);
		}

		SERVER.verify();
		assertThat(npsCandidates()).containsExactly("2001:202609:APPROVED", "2002:202609:UNREVIEWED");
		// 호출 원문은 다시 받을 때마다 따로 남는다
		assertThat(searchCalls).isEqualTo(3);
	}

	@Test
	void 국민연금_다음_달_자료는_새_후보로_남긴다() {
		companyName("주식회사 사이42");
		headquartersRegion("41590");
		for (String month : List.of("202608", "202609")) {
			npsSearch(npsRow("2001", month, "주식회사 사이42", "41", "597", "1"), 1);
			npsDetail(NPS_DETAIL);
		}

		for (int run = 0; run < 2; run++) {
			enqueue("NPS", "WORKPLACE");
			worker.runOnce();
		}

		assertThat(npsCandidates()).containsExactly("2001:202608:APPROVED", "2001:202609:APPROVED");
	}

	@Test
	void 회원이_거절한_사업장은_다시_받아도_거절이고_자동_승인하지_않는다() {
		companyName("주식회사 사이42");
		headquartersRegion("41590");
		npsSearch(npsRow("2001", "202608", "주식회사 사이42", "41", "597", "1"), 1);
		npsDetail(NPS_DETAIL);
		// 다음 달에도 유일하게 맞지만 상세(가입자 수)는 부르지 않는다(기대 응답을 두지 않음)
		npsSearch(npsRow("2001", "202609", "주식회사 사이42", "41", "597", "1"), 1);
		enqueue("NPS", "WORKPLACE");
		worker.runOnce();
		jdbc.update("""
			UPDATE company_match_candidates SET review_status = 'REJECTED', reviewed_by_ref = 'user',
			    reviewed_at = now(), decision_reason = '회원 확인'
			WHERE company_id = ? AND candidate_type = 'NPS_WORKPLACE'
			""", companyId);
		long snapshots = snapshotCount();

		enqueue("NPS", "WORKPLACE");
		worker.runOnce();

		SERVER.verify();
		assertThat(npsCandidates()).containsExactly("2001:202608:REJECTED", "2001:202609:REJECTED");
		assertThat(jdbc.queryForObject("""
			SELECT reviewed_by_ref FROM company_match_candidates
			WHERE company_id = ? AND candidate_identifiers_json ->> 'dataMonth' = '202609'
			""", String.class, companyId)).isEqualTo("user");
		assertThat(snapshotCount()).isEqualTo(snapshots);
	}

	@Test
	void 회원이_다른_사업장을_승인해_두면_자동_승인하지_않는다() {
		companyName("주식회사 사이42");
		headquartersRegion("41590");
		npsSearch(npsRow("2001", "202608", "주식회사 사이42", "41", "597", "1")
			+ "," + npsRow("2003", "202608", "사이42 판교", "41", "597", "1"), 2);
		npsDetail(NPS_DETAIL);
		npsSearch(npsRow("2001", "202609", "주식회사 사이42", "41", "597", "1")
			+ "," + npsRow("2003", "202609", "사이42 판교", "41", "597", "1"), 2);
		enqueue("NPS", "WORKPLACE");
		worker.runOnce();
		// 회원이 이름이 다른 2003을 승인하고 자동 승인된 2001은 거절한 상태
		jdbc.update("""
			UPDATE company_match_candidates SET review_status = 'APPROVED', reviewed_by_ref = 'user', reviewed_at = now(),
			    decision_reason = '회원 확인'
			WHERE company_id = ? AND candidate_business_key = '2003'
			""", companyId);
		jdbc.update("""
			UPDATE company_match_candidates SET review_status = 'UNREVIEWED', reviewed_by_ref = NULL, reviewed_at = NULL,
			    decision_reason = NULL
			WHERE company_id = ? AND candidate_business_key = '2001'
			""", companyId);

		enqueue("NPS", "WORKPLACE");
		worker.runOnce();

		SERVER.verify();
		assertThat(npsCandidates()).contains("2001:202609:UNREVIEWED", "2003:202609:APPROVED");
	}

	@Test
	void 실패한_수집이_남긴_같은_내용_후보는_다시_쓰지_않는다() {
		companyName("주식회사 사이42");
		headquartersRegion("41590");
		int total = NpsWorkplaceClient.ROWS * NpsWorkplaceCollector.MAX_PAGES + 1;
		for (int page = 1; page <= NpsWorkplaceCollector.MAX_PAGES; page++) {
			npsSearch(npsRow("2001", "202609", "주식회사 사이42", "41", "590", "1"), total);
		}
		npsSearch(npsRow("2001", "202609", "주식회사 사이42", "41", "590", "1"), 1);
		npsDetail(NPS_DETAIL);

		enqueue("NPS", "WORKPLACE");
		worker.runOnce();
		enqueue("NPS", "WORKPLACE");
		worker.runOnce();

		assertThat(npsCandidates()).containsExactly("2001:202609:APPROVED", "2001:202609:UNREVIEWED");
	}

	@Test
	void 국민연금_호출에_실패하면_재시도_대기다() {
		companyName("주식회사 사이42");
		SERVER.expect(requestTo(startsWith(NPS_URL + "getBassInfoSearchV2"))).andRespond(withServerError());
		UUID jobId = enqueue("NPS", "WORKPLACE");

		worker.runOnce();

		assertThat(job(jobId)).containsEntry("job_status", "QUEUED").containsEntry("error_code", "LOOKUP_FAILED");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM company_match_candidates WHERE company_id = ?",
			Integer.class, companyId)).isZero();
	}

	@Test
	void 국민연금_이름은_전각_회사_형태_괄호_병기_공백을_지우고_지역은_일반구_차이를_허용한다() {
		assertThat(NpsWorkplaceCollector.normalize("（주）이언컨설팅그룹")).isEqualTo("이언컨설팅그룹");
		assertThat(NpsWorkplaceCollector.normalize("주식회사 아이택트(iTACT)")).isEqualTo("아이택트");
		assertThat(NpsWorkplaceCollector.normalize("㈜ Plain Bit")).isEqualTo("plainbit");
		assertThat(NpsWorkplaceCollector.searchTerm("㈜ Plain Bit")).isEqualTo("PlainBit");
		assertThat(NpsWorkplaceCollector.normalize("(주)아이지엠/일용/판교 공사")).isEqualTo("아이지엠/일용/판교공사");
		assertThat(NpsWorkplaceCollector.regionMatches("41590", "41597")).isTrue();
		assertThat(NpsWorkplaceCollector.regionMatches("41192", "41190")).isTrue();
		assertThat(NpsWorkplaceCollector.regionMatches("11560", "11545")).isFalse();
		assertThat(NpsWorkplaceCollector.regionMatches("41135", "41131")).isFalse();
	}

	private String npsRow(String seq, String month, String name, String sido, String sigungu, String joinStatus) {
		return """
			{"seq":%s,"dataCrtYm":"%s","wkplNm":"%s","bzowrRgstNo":"%s****","wkplRoadNmDtlAddr":"주소",
			 "ldongAddrMgplDgCd":"%s","ldongAddrMgplSgguCd":"%s","ldongAddrMgplSgguEmdCd":"101",
			 "wkplJnngStcd":"%s","wkplStylDvcd":"1"}
			""".formatted(seq, month, name, brn.substring(0, 6), sido, sigungu, joinStatus);
	}

	private void npsSearch(String rows, int total) {
		SERVER.expect(requestTo(startsWith(NPS_URL + "getBassInfoSearchV2"))).andRespond(withSuccess("""
			{"response":{"header":{"resultCode":"00","resultMsg":"NORMAL SERVICE."},
			 "body":{"items":{"item":[%s]},"numOfRows":100,"pageNo":1,"totalCount":%d}}}
			""".formatted(rows, total), MediaType.APPLICATION_JSON));
	}

	private static final String NPS_DETAIL = """
		{"response":{"header":{"resultCode":"00"},"body":{"items":{"item":{"jnngpCnt":42,"scsnDt":"00010101"}}}}}
		""";

	// 사업장 번호:자료 월:검토 상태(번호·월·상태 순)
	private List<String> npsCandidates() {
		return jdbc.queryForList("""
			SELECT candidate_business_key || ':' || (candidate_identifiers_json ->> 'dataMonth') || ':' || review_status
			FROM company_match_candidates WHERE company_id = ? AND candidate_type = 'NPS_WORKPLACE'
			ORDER BY 1
			""", String.class, companyId);
	}

	private long snapshotCount() {
		return jdbc.queryForObject("""
			SELECT count(*) FROM company_employment_snapshots s JOIN company_workplaces w ON w.id = s.company_workplace_id
			WHERE w.company_id = ?
			""", Long.class, companyId);
	}

	private void npsDetail(String body) {
		SERVER.expect(requestTo(startsWith(NPS_URL + "getDetailInfoSearchV2")))
			.andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
	}

	private void companyName(String name) {
		jdbc.update("UPDATE companies SET company_name_cache = ? WHERE id = ?", name, companyId);
	}

	// 나라장터 본사 지역 관측(시군구 코드)
	private void headquartersRegion(String sigunguCode) {
		UUID callId = apiCallRecorder.start(ApiCallRequest.of("G2B", "UsrInfoService02", "getPrcrmntCorpBasicInfo02",
			Map.of(), Map.of()));
		records.observe(SourceRecords.Observation.verified(new SourceRecords.Source(companyId, callId, "G2B",
				"getPrcrmntCorpBasicInfo02"), "headquartersRegion",
			Map.of("sidoCode", sigunguCode.substring(0, 2), "sigunguCode", sigunguCode), null, null, "/response/body/items/0",
			"/rgnCd"));
	}

	private String products(int first, int size, int total) {
		StringBuilder items = new StringBuilder();
		for (int no = first; no < first + size; no++) {
			if (items.length() > 0) {
				items.append(',');
			}
			items.append("{\"bizno\":\"").append(brn).append("\",\"dtilPrdctClsfcNo\":\"P").append(no)
				.append("\",\"dtilPrdctClsfcNoNm\":\"물품").append(no).append("\",\"mnfctYn\":\"N\"}");
		}
		return "{\"response\":{\"header\":{\"resultCode\":\"00\"},\"body\":{\"totalCount\":" + total
			+ ",\"items\":[" + items + "]}}}";
	}

	private void g2b(String operation, String body) {
		SERVER.expect(requestTo(startsWith(G2B_URL + operation)))
			.andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
	}

	private void nts(String body) {
		SERVER.expect(requestTo(startsWith(NTS_URL))).andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
	}

	private void fsc(String body) {
		SERVER.expect(requestTo(startsWith(FSC_URL))).andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
	}

	private UUID enqueue(String source, String domain) {
		return jobs.enqueue(new EnqueueCommand(companyId, source, domain, Map.of("bizno", brn), Map.of(),
			"test:" + UUID.randomUUID())).jobId();
	}

	private Map<String, Object> observation(String field) {
		List<Map<String, Object>> rows = jdbc.queryForList("""
			SELECT field_code, value_json::text AS value_json, value_raw, value_status, record_locator, source_field_path
			FROM source_observations WHERE company_id = ? AND field_code = ?
			""", companyId, field);
		assertThat(rows).hasSize(1);
		return rows.getFirst();
	}

	private Map<String, Object> job(UUID jobId) {
		return jdbc.queryForMap("""
			SELECT job_status, error_code, completion_evidence_json::text AS completion_evidence_json
			FROM external_api_sync_jobs WHERE id = ?
			""", jobId);
	}

	private int countObservations(String field) {
		return jdbc.queryForObject("SELECT count(*) FROM source_observations WHERE company_id = ? AND field_code = ?",
			Integer.class, companyId, field);
	}

	private int count(String table) {
		return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE company_id = ?", Integer.class,
			companyId);
	}
}

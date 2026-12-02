package a509.sai42.company.profile.supplement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.idempotency.IdempotencyScope;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.api.PerformanceRecord;
import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.api.ProfileItem.ResolutionStatus;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.company.profile.DbCompanyProfileQueryService;
import a509.sai42.company.profile.collect.SourceRecords;
import a509.sai42.company.profile.collect.SourceRecords.Observation;
import a509.sai42.company.profile.collect.SourceRecords.Source;
import a509.sai42.integration.support.ApiCallRecorder;
import a509.sai42.integration.support.ApiCallRequest;
import a509.sai42.support.IntegrationTest;
import com.jayway.jsonpath.JsonPath;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 기업 정보 직접 보완 입력(API 6.11 POST).
 */
@IntegrationTest
@AutoConfigureMockMvc
class ProfileItemApiTest {

	private static final String PATH = "/api/v1/companies/{companyId}/profile-items";
	private static final String REVENUE = """
		{"field": "annualRevenue", "scope": {"fiscalYear": 2025, "consolidation": "OFS"},
		 "value": {"amount": 1500000000, "currency": "KRW", "periodStart": "2025-01-01", "periodEnd": "2025-12-31"}}
		""";

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	@Autowired
	CompanyRepository companies;

	@Autowired
	MembershipCommandService membershipCommands;

	@Autowired
	DbCompanyProfileQueryService profiles;

	@Autowired
	SourceRecords records;

	@Autowired
	ApiCallRecorder apiCallRecorder;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate transactionTemplate;

	private UUID companyId;
	private UUID adminId;

	@BeforeEach
	void setUp() {
		companyId = createCompany();
		adminId = createUser("관리자");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.confirmFirstAdmin(adminId, companyId, Instant.now()));
	}

	@Test
	void 연결_회원이_입력하면_입력자와_재분석_요청을_주고_연결_회원용_프로필에_들어간다() throws Exception {
		submit(adminId, REVENUE)
			.andExpect(status().isCreated())
			.andExpect(jsonPath("$.data.itemId").value(notNullValue()))
			.andExpect(jsonPath("$.data.itemVersion").value(1))
			.andExpect(jsonPath("$.data.field").value("annualRevenue"))
			.andExpect(jsonPath("$.data.category").value("FINANCIAL"))
			.andExpect(jsonPath("$.data.scope.fiscalYear").value(2025))
			.andExpect(jsonPath("$.data.sourceType").value("USER_INPUT"))
			.andExpect(jsonPath("$.data.createdBy.name").value("관리자"))
			.andExpect(jsonPath("$.data.createdAt").value(notNullValue()))
			.andExpect(jsonPath("$.data.dispatchRequestId").value(notNullValue()))
			.andExpect(jsonPath("$.warnings[0].code").value("REANALYSIS_PENDING"));

		// 재분석 요청의 요청자는 입력한 회원(6.20 조회 권한)
		assertThat(jdbc.queryForObject("""
			SELECT requested_by_user_id FROM company_outbox_events
			WHERE company_id = ? AND data_basis = 'COMPANY_SHARED'
			""", UUID.class, companyId)).isEqualTo(adminId);
		assertThat(profiles.findLatestProfile(companyId, DataBasis.COMPANY_SHARED).orElseThrow()
			.items(ProfileFields.ANNUAL_REVENUE)).hasSize(1);
		assertThat(profiles.findLatestProfile(companyId, DataBasis.PUBLIC_ONLY).orElseThrow()
			.items(ProfileFields.ANNUAL_REVENUE)).isEmpty();
	}

	@Test
	void 관리자_후보와_가입_승인_대기는_입력할_수_없다() throws Exception {
		UUID otherCompany = createCompany();
		UUID candidate = createUser("후보");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.registerAdminCandidate(candidate, otherCompany));
		UUID pending = createUser("대기");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.requestToJoin(pending, companyId, false, Instant.now()));

		submit(candidate, otherCompany, REVENUE).andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("AFFILIATION_VERIFICATION_REQUIRED"));
		submit(pending, REVENUE).andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("COMPANY_ACCESS_DENIED"));
	}

	@Test
	void 항목_사전에_맞지_않는_범위와_값은_어느_칸인지_알려준다() throws Exception {
		submit(adminId, """
			{"field": "annualRevenue", "category": "SCALE", "scope": {"fiscalYear": 2025},
			 "value": {"amount": -1, "currency": "USD"}}
			""")
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
			.andExpect(jsonPath("$.error.fieldErrors[*].field")
				.value(containsInAnyOrder("category", "scope.consolidation", "value.amount",
					"value.currency")));
		// 결손이 날 수 있는 자본은 음수를 받는다
		submit(adminId, """
			{"field": "totalEquity", "scope": {"fiscalYear": 2025, "consolidation": "OFS"},
			 "value": {"amount": -300000000, "currency": "KRW"}}
			""").andExpect(status().isCreated());
		submit(adminId, """
			{"field": "interestIndustries", "value": ["AI_DATA"]}
			""").andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.fieldErrors[0].field").value("field"));
	}

	@Test
	void 공공_값과_다르면_409로_공공_값을_알려주고_확인하면_회원_값이_대표값이다() throws Exception {
		observe(ProfileFields.EMPLOYEE_COUNT, Map.of("count", 38, "basis", "G2B_REGISTERED"));
		String body = """
			{"field": "employeeCount", "value": {"count": 50}}
			""";

		String response = submit(adminId, body)
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.code").value("SOURCE_CONFLICT"))
			.andExpect(jsonPath("$.error.details.publicValue.count").value(38))
			.andExpect(jsonPath("$.error.details.sourceLabel").value("나라장터 조달업체 등록정보"))
			.andExpect(jsonPath("$.error.details.effectiveDate").value("2026-10-30"))
			.andReturn().getResponse().getContentAsString();
		assertThat(count()).isZero();
		String observationId = JsonPath.read(response, "$.error.details.observationId");

		// 확인 없이 다시 보내도, 다른 관측 ID로 확인해도 저장하지 않는다
		submit(adminId, """
			{"field": "employeeCount", "value": {"count": 50}, "confirmConflict": true,
			 "acknowledgedObservationId": "%s"}
			""".formatted(UUID.randomUUID())).andExpect(status().isConflict());
		// 값이 같아도 다른 항목의 관측이면 확인으로 보지 않는다
		observe("otherEmployeeCount", Map.of("count", 38, "basis", "G2B_REGISTERED"));
		UUID otherField = jdbc.queryForObject("""
			SELECT id FROM source_observations WHERE company_id = ? AND field_code = 'otherEmployeeCount'
			""", UUID.class, companyId);
		submit(adminId, """
			{"field": "employeeCount", "value": {"count": 50}, "confirmConflict": true,
			 "acknowledgedObservationId": "%s"}
			""".formatted(otherField)).andExpect(status().isConflict());

		submit(adminId, """
			{"field": "employeeCount", "value": {"count": 50}, "confirmConflict": true,
			 "acknowledgedObservationId": "%s"}
			""".formatted(observationId))
			.andExpect(status().isCreated())
			// 직접 입력한 직원 수는 기준이 회원 입력이다
			.andExpect(jsonPath("$.data.value.basis").value(SupplementFields.SELF_REPORTED));
		var item = profiles.findLatestProfile(companyId, DataBasis.COMPANY_SHARED).orElseThrow()
			.item(ProfileFields.EMPLOYEE_COUNT).orElseThrow();
		assertThat(item.value()).isEqualTo(Map.of("count", 50, "basis", "SELF_REPORTED"));
		assertThat(item.resolutionStatus()).isEqualTo(ResolutionStatus.RESOLVED);
	}

	@Test
	void 공공_값과_같거나_공공_값이_없으면_확인_없이_저장한다() throws Exception {
		observe(ProfileFields.ESTABLISHED_DATE, "2019-03-15");

		submit(adminId, """
			{"field": "establishedDate", "value": "2019-03-15"}
			""").andExpect(status().isCreated());
		submit(adminId, """
			{"field": "swEngineerCount", "scope": {"grade": "ADVANCED"}, "value": 4}
			""").andExpect(status().isCreated());
	}

	@Test
	void 번호_없는_인증은_항목_ID로_범위를_나눠_서로_덮어쓰지_않는다() throws Exception {
		String venture = """
			{"field": "certifications", "scope": {"certType": "VENTURE"}, "value": {"name": "벤처기업 확인"}}
			""";
		submit(adminId, venture).andExpect(status().isCreated())
			.andExpect(jsonPath("$.data.scope.itemKey").value(notNullValue()));
		submit(adminId, venture).andExpect(status().isCreated());
		submit(adminId, """
			{"field": "certifications", "scope": {"certType": "ISO_9001", "certNo": "KR-1234"}, "value": {}}
			""").andExpect(status().isCreated())
			.andExpect(jsonPath("$.data.scope.certNo").value("KR-1234"))
			.andExpect(jsonPath("$.data.scope.itemKey").doesNotExist());

		assertThat(profiles.findLatestProfile(companyId, DataBasis.COMPANY_SHARED).orElseThrow()
			.items(ProfileFields.CERTIFICATIONS)).hasSize(3);
	}

	@Test
	void 같은_멱등_키로_다시_보내면_새_항목을_만들지_않는다() throws Exception {
		String key = "item-" + UUID.randomUUID();
		String first = submit(adminId, REVENUE, key).andExpect(status().isCreated())
			.andReturn().getResponse().getContentAsString();
		String again = submit(adminId, REVENUE, key).andExpect(status().isCreated())
			.andExpect(jsonPath("$.data.dispatchRequestId").value(nullValue()))
			.andReturn().getResponse().getContentAsString();

		String firstId = JsonPath.read(first, "$.data.itemId");
		String againId = JsonPath.read(again, "$.data.itemId");
		assertThat(againId).isEqualTo(firstId);
		assertThat(count()).isEqualTo(1);
	}

	// 조회 반영

	@Test
	void 판정_직결_항목을_다르게_입력하면_조회에서_공공_값이_대표이고_회원_값을_함께_안내한다() throws Exception {
		observe(ProfileFields.COMPANY_NAME, "주식회사 사이");
		String response = submit(adminId, """
			{"field": "companyName", "value": "사이42"}
			""").andExpect(status().isConflict()).andReturn().getResponse().getContentAsString();
		String observationId = JsonPath.read(response, "$.error.details.observationId");
		submit(adminId, """
			{"field": "companyName", "value": "사이42", "confirmConflict": true, "acknowledgedObservationId": "%s"}
			""".formatted(observationId)).andExpect(status().isCreated());

		view(adminId)
			.andExpect(jsonPath("$.data.sections[0].items[0].field").value("companyName"))
			.andExpect(jsonPath("$.data.sections[0].items[0].value").value("주식회사 사이"))
			.andExpect(jsonPath("$.data.sections[0].items[0].resolutionStatus").value("CONFLICT"))
			.andExpect(jsonPath("$.data.sections[0].items[0].conflict.code").value("PUBLIC_REQUIRED"))
			.andExpect(jsonPath("$.data.sections[0].items[0].conflict.otherValue").value("사이42"))
			.andExpect(jsonPath("$.data.sections[0].items[0].conflict.otherSourceLabel").value("회사 직접 입력"))
			.andExpect(jsonPath("$.data.sections[0].items[0].conflict.otherUpdatedBy.name").value("관리자"));
	}

	@Test
	void 수행_이력을_입력하면_연결_회원용_실적_목록의_그_밖에_들어간다() throws Exception {
		submit(adminId, """
			{"field": "project", "category": "PROJECT_HISTORY",
			 "value": {"title": "공공데이터 플랫폼 구축", "client": "한국지능정보사회진흥원", "periodStart": "2024-03-01",
			           "periodEnd": "2024-12-31", "amount": 300000000, "currency": "KRW",
			           "completionStatus": "USER_CONFIRMED_COMPLETED"}}
			""").andExpect(status().isCreated());

		view(adminId)
			.andExpect(jsonPath("$.data.performance.other[0].type").value("OTHER_PROJECT"))
			.andExpect(jsonPath("$.data.performance.other[0].title").value("공공데이터 플랫폼 구축"))
			.andExpect(jsonPath("$.data.performance.other[0].agencyName").value("한국지능정보사회진흥원"))
			.andExpect(jsonPath("$.data.performance.other[0].amount").value(300000000))
			.andExpect(jsonPath("$.data.performance.other[0].sourceLabel").value("회사 직접 입력"))
			.andExpect(jsonPath("$.data.performance.other[0].verificationStatus").value("UNVERIFIED"));
		assertThat(profiles.findPerformanceRecords(companyId, DataBasis.PUBLIC_ONLY)).isEmpty();
	}

	@Test
	void 수행_이력_유형과_지분율을_입력하면_실적_유형과_지분율로_들어가고_지분율로_금액을_계산하지_않는다() throws Exception {
		submit(adminId, """
			{"field": "project", "category": "PROJECT_HISTORY",
			 "value": {"title": "공동수급 조달 사업", "projectType": "PROCUREMENT", "shareRate": 40.5,
			           "amount": 300000000, "currency": "KRW", "amountScope": "TOTAL_CONTRACT"}}
			""").andExpect(status().isCreated());
		submit(adminId, """
			{"field": "project", "category": "PROJECT_HISTORY",
			 "value": {"title": "국가 연구 과제", "projectType": "RND"}}
			""").andExpect(status().isCreated());

		view(adminId)
			.andExpect(jsonPath("$.data.performance.procurement[0].type").value("PROCUREMENT_CONTRACT"))
			.andExpect(jsonPath("$.data.performance.procurement[0].shareRate").value(40.5))
			.andExpect(jsonPath("$.data.performance.procurement[0].amount").value(300000000))
			.andExpect(jsonPath("$.data.performance.procurement[0].amountScope").value("TOTAL_CONTRACT"))
			.andExpect(jsonPath("$.data.performance.procurement[0].amountBasis").value("SOURCE_STATED"))
			.andExpect(jsonPath("$.data.performance.procurement[0].sourceLabel").value("회사 직접 입력"))
			.andExpect(jsonPath("$.data.performance.procurement[0].verificationStatus").value("UNVERIFIED"))
			.andExpect(jsonPath("$.data.performance.rnd[0].type").value("RND_PROJECT"))
			.andExpect(jsonPath("$.data.performance.rnd[0].title").value("국가 연구 과제"));
	}

	@Test
	void 수행_이력_유형과_지분율이_허용_범위를_벗어나면_422로_어느_칸인지_알려준다() throws Exception {
		submit(adminId, """
			{"field": "project", "category": "PROJECT_HISTORY",
			 "value": {"title": "과제", "projectType": "SERVICE", "shareRate": 120}}
			""").andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.fieldErrors[*].field").value(containsInAnyOrder("value.projectType",
				"value.shareRate")));
		submit(adminId, """
			{"field": "project", "category": "PROJECT_HISTORY",
			 "value": {"title": "과제", "shareRate": 12.1234567}}
			""").andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.fieldErrors[0].field").value("value.shareRate"));
	}

	@Test
	void 수행_이력의_계약일_완료_상태_완료일은_판정용_실적에_그대로_들어간다() throws Exception {
		submit(adminId, """
			{"field": "project", "category": "PROJECT_HISTORY",
			 "value": {"title": "완료한 구축 사업", "projectType": "PROCUREMENT", "contractDate": "2024-03-02",
			           "periodStart": "2024-03-04", "periodEnd": "2024-12-31", "completionStatus": "COMPLETED",
			           "completedDate": "2025-01-10"}}
			""").andExpect(status().isCreated());
		submit(adminId, """
			{"field": "project", "category": "PROJECT_HISTORY",
			 "value": {"title": "진행 중 사업", "completionStatus": "IN_PROGRESS"}}
			""").andExpect(status().isCreated());

		List<PerformanceRecord> records = profiles.findPerformanceRecords(companyId, DataBasis.COMPANY_SHARED);
		PerformanceRecord completed = records.stream().filter(r -> r.title().equals("완료한 구축 사업")).findFirst()
			.orElseThrow();
		assertThat(completed.contractDate()).isEqualTo(LocalDate.of(2024, 3, 2));
		assertThat(completed.completionStatus()).isEqualTo(PerformanceRecord.CompletionStatus.COMPLETED);
		assertThat(completed.completedDate()).isEqualTo(LocalDate.of(2025, 1, 10));
		PerformanceRecord ongoing = records.stream().filter(r -> r.title().equals("진행 중 사업")).findFirst()
			.orElseThrow();
		assertThat(ongoing.completionStatus()).isEqualTo(PerformanceRecord.CompletionStatus.IN_PROGRESS);
		assertThat(ongoing.contractDate()).isNull();
		assertThat(ongoing.completedDate()).isNull();
		// 명세 예시에 있던 이전 값 USER_CONFIRMED_COMPLETED는 완료로 받는다
		submit(adminId, """
			{"field": "project", "category": "PROJECT_HISTORY",
			 "value": {"title": "이전 값 사업", "completionStatus": "USER_CONFIRMED_COMPLETED",
			           "completedDate": "2025-02-01"}}
			""").andExpect(status().isCreated());
		assertThat(profiles.findPerformanceRecords(companyId, DataBasis.COMPANY_SHARED).stream()
			.filter(r -> r.title().equals("이전 값 사업")).findFirst().orElseThrow())
			.extracting(PerformanceRecord::completionStatus, PerformanceRecord::completedDate)
			.containsExactly(PerformanceRecord.CompletionStatus.COMPLETED, LocalDate.of(2025, 2, 1));
	}

	@Test
	void 완료_상태가_목록_밖이거나_완료일이_완료가_아니거나_시작일보다_앞서면_422() throws Exception {
		submit(adminId, """
			{"field": "project", "category": "PROJECT_HISTORY",
			 "value": {"title": "과제", "completionStatus": "DONE", "contractDate": "2024-13-01"}}
			""").andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.fieldErrors[*].field").value(containsInAnyOrder("value.completionStatus",
				"value.contractDate")));
		submit(adminId, """
			{"field": "project", "category": "PROJECT_HISTORY",
			 "value": {"title": "과제", "completionStatus": "IN_PROGRESS", "completedDate": "2025-01-10"}}
			""").andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.fieldErrors[0].field").value("value.completedDate"));
		submit(adminId, """
			{"field": "project", "category": "PROJECT_HISTORY",
			 "value": {"title": "과제", "periodStart": "2025-02-01", "completionStatus": "COMPLETED",
			           "completedDate": "2025-01-10"}}
			""").andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.fieldErrors[0].field").value("value.completedDate"));
		// 완료여도 완료일은 없을 수 있다(완료일 기준 기간 판정만 불가)
		submit(adminId, """
			{"field": "project", "category": "PROJECT_HISTORY",
			 "value": {"title": "과제", "completionStatus": "COMPLETED"}}
			""").andExpect(status().isCreated());
	}

	@Test
	void 인증은_무기한으로_표시할_수_있고_마지막_날과_함께면_입력_충돌로_422() throws Exception {
		submit(adminId, """
			{"field": "certifications", "scope": {"certType": "VENTURE"},
			 "value": {"name": "벤처기업 확인", "validFrom": "2025-01-01", "noExpiry": true}}
			""").andExpect(status().isCreated());
		submit(adminId, """
			{"field": "certifications", "scope": {"certType": "ISO_9001"},
			 "value": {"name": "ISO 9001", "validUntil": "2027-01-01", "noExpiry": true}}
			""").andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.fieldErrors[0].field").value("value.noExpiry"));
		submit(adminId, """
			{"field": "certifications", "scope": {"certType": "ISO_9001"},
			 "value": {"name": "ISO 9001", "noExpiry": "yes"}}
			""").andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.fieldErrors[0].field").value("value.noExpiry"));
		// 발급일은 날짜 형식이어야 한다
		submit(adminId, """
			{"field": "certifications", "scope": {"certType": "ISO_9001"},
			 "value": {"name": "ISO 9001", "issueDate": "2025/01/01"}}
			""").andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.fieldErrors[0].field").value("value.issueDate"));
		submit(adminId, """
			{"field": "certifications", "scope": {"certType": "ISO_9001"},
			 "value": {"name": "ISO 9001", "issueDate": "2025-01-01"}}
			""").andExpect(status().isCreated());
	}

	// 수정(PATCH)

	@Test
	void 입력한_회원은_고칠_수_있고_같은_항목에_버전을_올린_새_기록이_생긴다() throws Exception {
		UUID member = connectMember("회원");
		String itemId = itemId(submit(member, REVENUE));

		edit(member, itemId, """
			{"itemVersion": 1, "value": {"amount": 1800000000, "currency": "KRW"}}
			""")
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.itemId").value(itemId))
			.andExpect(jsonPath("$.data.itemVersion").value(2))
			.andExpect(jsonPath("$.data.scope.fiscalYear").value(2025))
			.andExpect(jsonPath("$.data.value.amount").value(1800000000L))
			.andExpect(jsonPath("$.data.createdBy.name").value("회원"));

		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM user_supplements WHERE item_id = ?::uuid AND supersedes_ref IS NOT NULL
			""", Long.class, itemId)).isEqualTo(1);
		assertThat(profiles.findLatestProfile(companyId, DataBasis.COMPANY_SHARED).orElseThrow()
			.items(ProfileFields.ANNUAL_REVENUE).getFirst().value()).isEqualTo(Map.of("amount", 1800000000,
			"currency", "KRW"));
	}

	@Test
	void 최신이_아닌_버전으로_고치면_412다() throws Exception {
		String itemId = itemId(submit(adminId, REVENUE));
		edit(adminId, itemId, """
			{"itemVersion": 1, "value": {"amount": 1, "currency": "KRW"}}
			""").andExpect(status().isOk());

		edit(adminId, itemId, """
			{"itemVersion": 1, "value": {"amount": 2, "currency": "KRW"}}
			""").andExpect(status().isPreconditionFailed())
			.andExpect(jsonPath("$.error.code").value("VERSION_CONFLICT"));
	}

	@Test
	void 연결_회원이면_다른_회원이_입력한_항목도_고치고_고친_회원이_입력자로_남는다() throws Exception {
		UUID author = connectMember("입력자");
		UUID other = connectMember("다른 회원");
		String itemId = itemId(submit(author, REVENUE));

		edit(other, itemId, """
			{"itemVersion": 1, "value": {"amount": 5, "currency": "KRW"}}
			""").andExpect(status().isOk())
			.andExpect(jsonPath("$.data.itemVersion").value(2))
			.andExpect(jsonPath("$.data.createdBy.name").value("다른 회원"));
		edit(adminId, itemId, """
			{"itemVersion": 2, "value": {"amount": 7, "currency": "KRW"}}
			""").andExpect(status().isOk())
			.andExpect(jsonPath("$.data.createdBy.name").value("관리자"));
		// 버전마다 바꾼 회원이 남는다
		assertThat(jdbc.queryForList("""
			SELECT u.display_name FROM user_supplements s JOIN users u ON u.id = s.author_user_id
			WHERE s.item_id = ?::uuid ORDER BY s.item_version
			""", String.class, itemId)).containsExactly("입력자", "다른 회원", "관리자");
	}

	@Test
	void 연결_회원이_아니면_403이고_없는_항목은_404다() throws Exception {
		String itemId = itemId(submit(connectMember("입력자"), REVENUE));
		String body = """
			{"itemVersion": 1, "value": {"amount": 9, "currency": "KRW"}}
			""";

		edit(createUser("외부인"), itemId, body).andExpect(status().isForbidden());
		edit(adminId, UUID.randomUUID().toString(), body).andExpect(status().isNotFound());
	}

	@Test
	void 본사_시도는_정식_명칭으로_저장하고_모르는_이름은_422다() throws Exception {
		String itemId = itemId(submit(adminId, """
			{"field": "headquartersRegion", "value": {"sidoName": "서울", "sigunguName": "강남구"}}
			"""));
		assertThat(storedValue(itemId)).contains("\"sidoName\": \"서울특별시\"", "\"sigunguName\": \"강남구\"");

		// 고치기도 같은 규칙
		edit(adminId, itemId, """
			{"itemVersion": 1, "value": {"sidoName": "강원도"}}
			""").andExpect(status().isOk());
		assertThat(storedValue(itemId)).contains("\"sidoName\": \"강원특별자치도\"");
		edit(adminId, itemId, """
			{"itemVersion": 2, "value": {"sidoName": "아무지역"}}
			""").andExpect(status().isUnprocessableEntity())
			.andExpect(jsonPath("$.error.fieldErrors[0].field").value("value.sidoName"));

		rejected("""
			{"field": "headquartersRegion", "value": {"sidoName": "경기도 수원시"}}
			""", "value.sidoName");
		// "광주"는 경기도 광주시와 겹쳐 받지 않는다(광주광역시를 고른다)
		rejected("""
			{"field": "headquartersRegion", "value": {"sidoName": "광주"}}
			""", "value.sidoName");
	}

	@Test
	void 지점_시도는_보내면_정식_명칭_안_보내면_주소로_채우고_모르면_비운다() throws Exception {
		String given = itemId(submit(adminId, """
			{"field": "branchRegions", "value": {"sidoName": "전라북도", "address": "전주시 완산구 효자로 1"}}
			"""));
		assertThat(storedValue(given)).contains("\"sidoName\": \"전북특별자치도\"");

		String fromAddress = itemId(submit(adminId, """
			{"field": "branchRegions", "value": {"address": "경기 성남시 분당구 판교로 1"}}
			"""));
		assertThat(storedValue(fromAddress)).contains("\"sidoName\": \"경기도\"");

		String unknown = itemId(submit(adminId, """
			{"field": "branchRegions", "value": {"address": "해운대 센텀로 1"}}
			"""));
		assertThat(storedValue(unknown)).doesNotContain("sidoName");

		rejected("""
			{"field": "branchRegions", "value": {"sidoName": "아무지역", "address": "서울 강남구 1"}}
			""", "value.sidoName");
	}

	@Test
	void 업종_코드는_숫자_4자리만_받는다() throws Exception {
		submit(adminId, """
			{"field": "industryCodes", "value": [{"code": "1468"}, {"code": "0037"}]}
			""").andExpect(status().isCreated());
		for (String code : new String[] {"14a8", "14680", "146", " 1468"}) {
			rejected("""
				{"field": "industryCodes", "value": [{"code": "%s"}]}
				""".formatted(code), "value[0].code");
		}
	}

	// fixtures

	private void rejected(String body, String field) throws Exception {
		submit(adminId, body).andExpect(status().isUnprocessableEntity())
			.andExpect(jsonPath("$.error.fieldErrors[0].field").value(field));
	}

	private String storedValue(String itemId) {
		return jdbc.queryForObject("""
			SELECT value_json::text FROM user_supplements
			WHERE company_id = ? AND item_id = ? ORDER BY item_version DESC LIMIT 1
			""", String.class, companyId, UUID.fromString(itemId));
	}

	private ResultActions submit(UUID userId, String body) throws Exception {
		return submit(userId, companyId, body, null);
	}

	private ResultActions submit(UUID userId, String body, String idempotencyKey) throws Exception {
		return submit(userId, companyId, body, idempotencyKey);
	}

	private ResultActions submit(UUID userId, UUID company, String body) throws Exception {
		return submit(userId, company, body, null);
	}

	private ResultActions submit(UUID userId, UUID company, String body, String idempotencyKey) throws Exception {
		var request = post(PATH, company).header(DevAuthenticationFilter.HEADER, userId.toString())
			.contentType(MediaType.APPLICATION_JSON).content(body);
		if (idempotencyKey != null) {
			request.header(IdempotencyScope.HEADER, idempotencyKey);
		}
		return mockMvc.perform(request);
	}

	private ResultActions view(UUID userId) throws Exception {
		return mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
			.get("/api/v1/companies/{companyId}/profile", companyId)
			.header(DevAuthenticationFilter.HEADER, userId.toString())).andExpect(status().isOk());
	}

	private void observe(String field, Object value) {
		UUID callId = apiCallRecorder.start(ApiCallRequest.of("G2B", "UsrInfoService02", "getPrcrmntCorpBasicInfo02",
			Map.of(), Map.of()));
		records.observe(Observation.verified(new Source(companyId, callId, "G2B", "getPrcrmntCorpBasicInfo02"), field,
			value, null, LocalDate.parse("2026-10-30"), "/items/0", "/" + field));
	}

	private long count() {
		return jdbc.queryForObject("SELECT count(*) FROM user_supplements WHERE company_id = ?", Long.class,
			companyId);
	}

	private ResultActions edit(UUID userId, String itemId, String body) throws Exception {
		return mockMvc.perform(patch(PATH + "/{itemId}", companyId, itemId).header(DevAuthenticationFilter.HEADER, userId.toString())
			.contentType(MediaType.APPLICATION_JSON).content(body));
	}

	private static String itemId(ResultActions created) throws Exception {
		return JsonPath.read(created.andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(),
			"$.data.itemId");
	}

	private UUID connectMember(String name) {
		UUID userId = createUser(name);
		jdbc.update("""
			INSERT INTO company_members (id, user_id, company_id, company_role, connection_status, joined_at)
			VALUES (?, ?, ?, 'MEMBER', 'CONNECTED', now())
			""", IdGenerator.newId(), userId, companyId);
		return userId;
	}

	private UUID createUser(String name) {
		return users.save(User.signUp("user-" + UUID.randomUUID() + "@sai42.co.kr", name, "{bcrypt}not-used",
			Instant.now())).getId();
	}

	private UUID createCompany() {
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		transactionTemplate.executeWithoutResult(status -> companies.insertIfAbsent(IdGenerator.newId(), brn, "테스트"));
		return companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
	}
}

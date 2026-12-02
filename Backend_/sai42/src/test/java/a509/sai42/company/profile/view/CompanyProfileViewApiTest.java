package a509.sai42.company.profile.view;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasItem;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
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

import com.jayway.jsonpath.JsonPath;
import a509.sai42.collection.SyncJobService;
import a509.sai42.collection.SyncJobService.EnqueueCommand;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.company.profile.ProfileFinalizer;
import a509.sai42.company.profile.collect.SourceRecords;
import a509.sai42.company.profile.collect.SourceRecords.Observation;
import a509.sai42.company.profile.collect.SourceRecords.Source;
import a509.sai42.integration.support.ApiCallRecorder;
import a509.sai42.integration.support.ApiCallRequest;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 기업 프로필 조회 API(6.9). 관측을 직접 넣고 확정한 뒤 조회한다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class CompanyProfileViewApiTest {

	private static final String PATH = "/api/v1/companies/{companyId}/profile";
	private static final String PROFILE_ITEMS_PATH = "/api/v1/companies/{companyId}/profile-items";

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	@Autowired
	CompanyRepository companies;

	@Autowired
	MembershipCommandService membershipCommands;

	@Autowired
	ProfileFinalizer finalizer;

	@Autowired
	SourceRecords records;

	@Autowired
	ApiCallRecorder apiCallRecorder;

	@Autowired
	SyncJobService syncJobs;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate transactionTemplate;

	private UUID companyId;
	private String brn;
	private UUID adminId;

	@BeforeEach
	void setUp() {
		brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		companyId = createCompany(brn);
		adminId = createUser("관리자");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.confirmFirstAdmin(adminId, companyId, Instant.now()));
	}

	@Test
	void 연결_회원은_섹션별_항목과_출처_확인_시각_값_없음_사유를_받는다() throws Exception {
		job(companyId, "FSC", "CORP_OUTLINE", "SUCCEEDED", null);
		job(companyId, "NTS", "BUSINESS_STATUS", "FAILED", "LOOKUP_FAILED");
		Source fsc = source(companyId, "FSC", "GetCorpBasicInfoService_V2", "getCorpOutline_V2");
		observe(fsc, ProfileFields.COMPANY_NAME, "주식회사 사이");
		observe(fsc, ProfileFields.REPRESENTATIVE_NAME, "김대표");
		observe(source(companyId, "G2B", "UsrInfoService02", "getPrcrmntCorpBasicInfo02"),
			ProfileFields.SANCTION_STATUS, Map.of("sanctioned", false));
		Source nps = source(companyId, "NPS", "NpsBplcInfoInqireServiceV2", "getDetailInfoSearchV2");
		observeScoped(nps, ProfileFields.NPS_SUBSCRIBER_COUNT, "2026-08", 60);
		observeScoped(nps, ProfileFields.NPS_SUBSCRIBER_COUNT, "2026-09", 68);
		finalizer.finalizeProfile(companyId, "TEST");

		as(adminId)
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.businessRegistrationNo").value(brn))
			.andExpect(jsonPath("$.data.dataBasis").value("COMPANY_SHARED"))
			.andExpect(jsonPath("$.data.profileVersion").isNumber())
			.andExpect(jsonPath("$.data.basisAt").isString())
			.andExpect(jsonPath("$.data.lastSyncAt").isString())
			.andExpect(jsonPath("$.data.sections[*].code")
				.value(contains("BASIC", "WORKFORCE", "PROCUREMENT", "FINANCE", "PATENTS")))
			// 기본 정보: 섹션 순서대로, 출처 이름·확인 시각, 공공 값은 변경자 없음
			.andExpect(jsonPath("$.data.sections[0].items[*].field")
				.value(contains(ProfileFields.COMPANY_NAME, ProfileFields.REPRESENTATIVE_NAME)))
			.andExpect(jsonPath("$.data.sections[0].items[0].value").value("주식회사 사이"))
			.andExpect(jsonPath("$.data.sections[0].items[0].sourceLabel").value("금융위원회 기업기본정보"))
			.andExpect(jsonPath("$.data.sections[0].items[0].effectiveDate").value("2026-10-30"))
			.andExpect(jsonPath("$.data.sections[0].items[0].lastCheckedAt").isString())
			.andExpect(jsonPath("$.data.sections[0].items[0].verificationStatus").value("PUBLIC_SOURCE_CONFIRMED"))
			.andExpect(jsonPath("$.data.sections[0].items[0].updatedBy").doesNotExist())
			.andExpect(jsonPath("$.data.sections[0].missing[?(@.field == 'businessStatus')].reason")
				.value(contains("COLLECTION_FAILED")))
			.andExpect(jsonPath("$.data.sections[0].items[*].field").value(not(hasItem("interestIndustries"))))
			// 인력: 국민연금은 최신 월이 먼저, 회원 전용 항목은 입력 필요
			.andExpect(jsonPath("$.data.sections[1].items[*].scope.month").value(contains("2026-09", "2026-08")))
			.andExpect(jsonPath("$.data.sections[1].missing[?(@.field == 'swEngineerCount')].reason")
				.value(contains("NOT_ENTERED")))
			// 제재는 제재 정보 출처로 표시
			.andExpect(jsonPath("$.data.sections[2].items[0].sourceLabel").value("나라장터 부정당업자 제재정보"))
			.andExpect(jsonPath("$.data.sections[3].missing[*].field").value(hasItem(ProfileFields.OPERATING_INCOME)))
			.andExpect(jsonPath("$.data.sections[3].missing[0].reason").value("NOT_ENTERED"));
	}

	@Test
	void 수행_실적은_조달과_RnD로_나누고_전체_금액_계약번호_출처_상태를_준다() throws Exception {
		job(companyId, "G2B", "AWARD", "SUCCEEDED", null);
		Source award = source(companyId, "G2B", "ScsbidInfoService", "getScsbidListSttusServcPPSSrch");
		UUID older = IdGenerator.newId();
		UUID joint = IdGenerator.newId();
		performance(award, "procurementPerformance", older, "PROCUREMENT_CONTRACT", "G2B_AWARD", "2022-03-01",
			Map.of("amount", 100_000_000, "totalAmount", 100_000_000, "amountScope", "COMPANY_SHARE",
				"amountBasis", "SOURCE_STATED", "partyRole", "SOLE", "contractNo", "R22BK0001"));
		performance(award, "procurementPerformance", joint, "PROCUREMENT_CONTRACT", "G2B_AWARD", "2023-04-01",
			Map.of("amount", 360_000_000, "totalAmount", 900_000_000, "amountScope", "COMPANY_SHARE",
				"amountBasis", "COMPUTED_FROM_SHARE", "partyRole", "JOINT_LEAD", "shareRate", 40,
				"contractNo", "R23BK0002"));
		// R&D 실적은 가장 최근 성공한 NTIS 수집의 관측만 쓴다
		Source ntis = source(companyId, "NTIS", "public_project", "public_project");
		jdbc.update("UPDATE api_call SET external_api_sync_job_id = ? WHERE id = ?",
			job(companyId, "NTIS", "PROJECT", "SUCCEEDED", null), ntis.apiCallId());
		performance(ntis, "rndPerformance",
			IdGenerator.newId(), "RND_PROJECT", "NTIS_PROJECT", "2024-01-01",
			Map.of("amount", 50_000_000, "totalAmount", 50_000_000, "amountScope", "TOTAL_CONTRACT",
				"amountBasis", "SOURCE_STATED"));
		finalizer.finalizeProfile(companyId, "TEST");

		as(adminId)
			.andExpect(status().isOk())
			// 시작일 최신순
			.andExpect(jsonPath("$.data.performance.procurement[*].recordId")
				.value(contains(joint.toString(), older.toString())))
			.andExpect(jsonPath("$.data.performance.procurement[0].amount").value(360_000_000))
			.andExpect(jsonPath("$.data.performance.procurement[0].totalAmount").value(900_000_000))
			.andExpect(jsonPath("$.data.performance.procurement[0].shareRate").value(40))
			.andExpect(jsonPath("$.data.performance.procurement[0].amountScope").value("COMPANY_SHARE"))
			.andExpect(jsonPath("$.data.performance.procurement[0].contractNo").value("R23BK0002"))
			.andExpect(jsonPath("$.data.performance.procurement[0].sourceLabel").value("나라장터 계약·낙찰 정보"))
			// 공공 실적은 회원이 고치거나 지우는 항목이 아니다
			.andExpect(jsonPath("$.data.performance.procurement[0].memberItem").value(nullValue()))
			.andExpect(jsonPath("$.data.performance.rnd[0].memberItem").value(nullValue()))
			.andExpect(jsonPath("$.data.performance.rnd[0].type").value("RND_PROJECT"))
			.andExpect(jsonPath("$.data.performance.rnd[0].sourceLabel").value("NTIS 국가R&D 과제"))
			.andExpect(jsonPath("$.data.performance.other").isEmpty())
			// 낙찰 수집 완료는 대표 낙찰자 건만이라는 한계를 알린다
			.andExpect(jsonPath("$.data.performance.sources[?(@.source == 'G2B_AWARD')].reason")
				.value(contains("WINNER_ONLY")))
			.andExpect(jsonPath("$.data.performance.sources[?(@.source == 'NTIS_PROJECT')].state")
				.value(contains("SUCCEEDED")));
	}

	@Test
	void 전체_금액이_소수_표기여도_원_미만을_버려_주고_숫자가_아니거나_음수면_모름이다() throws Exception {
		Source award = source(companyId, "G2B", "ScsbidInfoService", "getScsbidListSttusServcPPSSrch");
		Map<String, Object> totals = new LinkedHashMap<>();
		totals.put("2024-04-01", new BigDecimal("123.00"));
		totals.put("2024-03-01", new BigDecimal("123.9"));
		totals.put("2024-02-01", -5);
		totals.put("2024-01-01", "금액 없음");
		totals.forEach((startDate, total) -> performance(award, "procurementPerformance", IdGenerator.newId(),
			"PROCUREMENT_AWARD", "G2B_AWARD", startDate, Map.of("amount", 1, "totalAmount", total,
				"amountScope", "COMPANY_SHARE", "amountBasis", "SOURCE_STATED")));
		finalizer.finalizeProfile(companyId, "TEST");

		as(adminId)
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.performance.procurement[*].totalAmount")
				.value(contains(123, 123, null, null)));
	}

	@Test
	void 섹션마다_공공_출처_수집_상태와_이전_성공_뒤_최근_시도를_준다() throws Exception {
		job(companyId, "NTS", "BUSINESS_STATUS", "FAILED", "LOOKUP_FAILED");
		job(companyId, "KIPRIS", "PATENT", "SUCCEEDED", null);
		// 성공이 실패보다 확실히 먼저 끝나도록 앞당긴다
		jdbc.update("""
			UPDATE external_api_sync_jobs SET requested_at = requested_at - interval '1 minute',
			    started_at = started_at - interval '1 minute', completed_at = completed_at - interval '1 minute'
			WHERE source_system = 'KIPRIS' AND job_status = 'SUCCEEDED' AND company_source_connection_id IN (
			    SELECT id FROM company_source_connections WHERE company_id = ?)
			""", companyId);
		job(companyId, "KIPRIS", "PATENT", "FAILED", "PAGE_LIMIT_EXCEEDED");
		finalizer.finalizeProfile(companyId, "TEST");

		as(adminId)
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.sections[0].sources[*].source")
				.value(contains("NTS_BUSINESS_STATUS", "FSC_CORP_OUTLINE", "G2B_VENDOR")))
			.andExpect(jsonPath("$.data.sections[0].sources[0].state").value("FAILED"))
			.andExpect(jsonPath("$.data.sections[0].sources[0].reason").value("LOOKUP_FAILED"))
			.andExpect(jsonPath("$.data.sections[1].sources[*].source").value(contains("NPS_WORKPLACE", "G2B_VENDOR")))
			// 재무는 회원 입력 전용이라 공공 출처가 없다
			.andExpect(jsonPath("$.data.sections[3].sources").isEmpty())
			// 특허: 이전 수집 성공 자료를 쓰고, 그 뒤 상한에 걸린 시도를 함께 알린다
			.andExpect(jsonPath("$.data.sections[4].sources[0].source").value("KIPRIS_PATENT"))
			.andExpect(jsonPath("$.data.sections[4].sources[0].state").value("SUCCEEDED"))
			.andExpect(jsonPath("$.data.sections[4].sources[0].latestAttempt.state").value("FAILED"))
			.andExpect(jsonPath("$.data.sections[4].sources[0].latestAttempt.reason").value("PAGE_LIMIT_EXCEEDED"))
			.andExpect(jsonPath("$.data.sections[4].sources[0].latestAttempt.attemptedAt").isString());
	}

	@Test
	void 회원_입력값은_입력자_이름과_시각을_주고_탈퇴하면_탈퇴한_회원이다() throws Exception {
		observe(source(companyId, "FSC", "GetCorpBasicInfoService_V2", "getCorpOutline_V2"),
			ProfileFields.COMPANY_NAME, "주식회사 사이");
		finalizer.finalizeProfile(companyId, "TEST");
		UUID author = createUser("입력자");
		// 회원 보완 반영(119) 전이라 확정된 대표값의 PRIMARY 입력을 회원 보완값으로 바꿔 둔다
		UUID supplementId = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO user_supplements (id, company_id, author_user_id, field_code, value_json, scope_json,
			    supplement_type, verification_status, submitted_at, item_id, item_version, item_status)
			VALUES (?, ?, ?, 'companyName', '"주식회사 사이"'::jsonb, '{}'::jsonb, 'DIRECT_INPUT', 'UNVERIFIED',
			        now(), ?, 1, 'ACTIVE')
			""", supplementId, companyId, author, IdGenerator.newId());
		jdbc.update("""
			UPDATE resolved_profile_value_sources s SET source_observation_id = NULL, user_supplement_id = ?
			FROM company_profile_revision_values v JOIN company_profile_revisions r ON r.id = v.company_profile_revision_id
			WHERE s.resolved_profile_value_id = v.resolved_profile_value_id AND s.input_role = 'PRIMARY'
			  AND r.company_id = ? AND r.data_basis = 'COMPANY_SHARED' AND v.field_code = 'companyName'
			""", supplementId, companyId);

		as(adminId)
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.sections[0].items[0].sourceType").value("USER_SUPPLEMENT"))
			.andExpect(jsonPath("$.data.sections[0].items[0].sourceLabel").value("회사 직접 입력"))
			.andExpect(jsonPath("$.data.sections[0].items[0].updatedBy.name").value("입력자"))
			.andExpect(jsonPath("$.data.sections[0].items[0].updatedAt").isString())
			.andExpect(jsonPath("$.data.sections[0].items[0].lastCheckedAt").isString());

		jdbc.update("UPDATE users SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?", author);
		as(adminId)
			.andExpect(jsonPath("$.data.sections[0].items[0].updatedBy.name")
				.value(ProfileItemDetails.WITHDRAWN_NAME));
	}

	@Test
	void 재무_값은_회계연도별로_최신_연도부터_묶고_연도_없는_값만_items에_둔다() throws Exception {
		financial("annualRevenue", 2024, "OFS", 3_200_000_000L);
		financial("operatingIncome", 2025, "OFS", 400_000_000L);
		financial("annualRevenue", 2025, "OFS", 4_100_000_000L);
		financial("annualRevenue", 2025, "CFS", 5_000_000_000L);
		submit("""
			{"field": "creditRating", "scope": {"agency": "NICE"}, "value": {"grade": "BB+"}}
			""");

		as(adminId)
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.sections[3].code").value("FINANCE"))
			.andExpect(jsonPath("$.data.sections[3].items[*].field").value(contains(ProfileFields.CREDIT_RATING)))
			.andExpect(jsonPath("$.data.sections[3].fiscalYears[*].fiscalYear").value(contains(2025, 2024)))
			// 한 연도 안은 섹션 항목 순서(매출 → 영업이익), 같은 항목의 연결·별도는 둘 다
			.andExpect(jsonPath("$.data.sections[3].fiscalYears[0].items[*].field").value(contains(
				ProfileFields.ANNUAL_REVENUE, ProfileFields.ANNUAL_REVENUE, ProfileFields.OPERATING_INCOME)))
			.andExpect(jsonPath("$.data.sections[3].fiscalYears[0].items[*].scope.consolidation").value(
				contains("CFS", "OFS", "OFS")))
			.andExpect(jsonPath("$.data.sections[3].fiscalYears[1].items[*].value.amount").value(
				contains(3_200_000_000L)))
			// 연도별 값이 없는 섹션은 빈 배열
			.andExpect(jsonPath("$.data.sections[0].fiscalYears").isEmpty());
	}

	@Test
	void 관리자_후보는_공공_값만_받고_회원_전용_칸이_없다() throws Exception {
		String otherBrn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		UUID candidateCompany = createCompany(otherBrn);
		UUID candidate = createUser("후보");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.registerAdminCandidate(candidate, candidateCompany));
		observe(source(candidateCompany, "FSC", "GetCorpBasicInfoService_V2", "getCorpOutline_V2"),
			ProfileFields.COMPANY_NAME, "주식회사 후보");
		finalizer.finalizeProfile(candidateCompany, "TEST");

		as(candidate, candidateCompany)
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.dataBasis").value("PUBLIC_ONLY"))
			.andExpect(jsonPath("$.data.sections[0].items[0].value").value("주식회사 후보"))
			.andExpect(jsonPath("$.data.sections[0].items[0].memberItem").value(nullValue()))
			.andExpect(jsonPath("$.data.sections[1].missing[*].field").value(not(hasItem("swEngineerCount"))))
			.andExpect(jsonPath("$.data.sections[2].missing[*].field").value(not(hasItem("licenses"))))
			.andExpect(jsonPath("$.data.sections[3].items").isEmpty())
			.andExpect(jsonPath("$.data.sections[3].missing").isEmpty())
			.andExpect(jsonPath("$..reason").value(not(hasItem("NOT_ENTERED"))));
	}

	@Test
	void 가입_승인_대기와_다른_기업_사용자는_403이다() throws Exception {
		UUID pending = createUser("대기");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.requestToJoin(pending, companyId, false, Instant.now()));
		UUID otherAdmin = createUser("다른관리자");
		UUID otherCompany = createCompany(String.valueOf(
			ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L)));
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.confirmFirstAdmin(otherAdmin, otherCompany, Instant.now()));

		as(pending).andExpect(status().isForbidden());
		as(otherAdmin).andExpect(status().isForbidden());
	}

	@Test
	void 확정_전이면_버전_없이_빈_섹션과_사업자번호만_준다() throws Exception {
		as(adminId)
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.businessRegistrationNo").value(brn))
			.andExpect(jsonPath("$.data.profileVersion").doesNotExist())
			.andExpect(jsonPath("$.data.sections.length()").value(5))
			.andExpect(jsonPath("$.data.sections[0].items").isEmpty())
			.andExpect(jsonPath("$.data.sections[0].missing").isEmpty())
			.andExpect(jsonPath("$.data.sections[0].sources").isEmpty())
			.andExpect(jsonPath("$.data.performance.procurement").isEmpty())
			.andExpect(jsonPath("$.data.performance.sources").isEmpty());
	}

	@Test
	void 회원_입력값은_수정_삭제용_항목_번호와_최신_판을_주고_다른_회원이_그대로_고치고_지울_수_있다() throws Exception {
		String itemId = JsonPath.read(submitReturning("""
			{"field": "swEngineerCount", "scope": {"grade": "ADVANCED"}, "value": 4}
			"""), "$.data.itemId");
		UUID member = connectMember("다른 회원");

		String view = viewOf(member);
		assertThat(JsonPath.<List<String>>read(view, SW_ENGINEER + ".memberItem.itemId")).containsExactly(itemId);
		assertThat(JsonPath.<List<Integer>>read(view, SW_ENGINEER + ".memberItem.itemVersion")).containsExactly(1);
		// 조회 응답 itemId는 대표값 번호라 6.11 항목 ID와 다르다
		assertThat(JsonPath.<List<String>>read(view, SW_ENGINEER + ".itemId")).doesNotContain(itemId);

		// 브라우저에 보관한 번호 없이, 응답의 번호만으로 다른 회원이 고친다
		mockMvc.perform(patch(PROFILE_ITEMS_PATH + "/{itemId}", companyId, itemId)
				.header(DevAuthenticationFilter.HEADER, member.toString()).contentType(MediaType.APPLICATION_JSON)
				.content("{\"itemVersion\": 1, \"value\": 5}"))
			.andExpect(status().isOk());
		assertThat(JsonPath.<List<Integer>>read(viewOf(adminId), SW_ENGINEER + ".memberItem.itemVersion"))
			.containsExactly(2);

		mockMvc.perform(delete(PROFILE_ITEMS_PATH + "/{itemId}", companyId, itemId).param("itemVersion", "2")
				.header(DevAuthenticationFilter.HEADER, adminId.toString()))
			.andExpect(status().isOk());
		assertThat(JsonPath.<List<Object>>read(viewOf(adminId), SW_ENGINEER)).isEmpty();
	}

	@Test
	void 공공_값이_대표인_항목의_회원_값도_최신_판을_주고_지운_값은_주지_않는다() throws Exception {
		observe(source(companyId, "FSC", "GetCorpBasicInfoService_V2", "getCorpOutline_V2"),
			ProfileFields.COMPANY_NAME, "주식회사 사이");
		finalizer.finalizeProfile(companyId, "TEST");
		// 공공 값이 대표(PRIMARY)이고 회원 값은 충돌 쪽(CONFLICTING)으로 붙은 대표값을 만든다
		UUID itemId = IdGenerator.newId();
		UUID supplementId = supplement(itemId, 1, "ACTIVE");
		jdbc.update("""
			INSERT INTO resolved_profile_value_sources (id, resolved_profile_value_id, user_supplement_id, input_role,
			    source_order)
			SELECT ?, v.resolved_profile_value_id, ?, 'CONFLICTING', 9
			FROM company_profile_revision_values v JOIN company_profile_revisions r ON r.id = v.company_profile_revision_id
			WHERE r.company_id = ? AND r.data_basis = 'COMPANY_SHARED' AND v.field_code = 'companyName'
			""", IdGenerator.newId(), supplementId, companyId);

		as(adminId)
			.andExpect(jsonPath("$.data.sections[0].items[0].sourceType").value(not("USER_SUPPLEMENT")))
			.andExpect(jsonPath("$.data.sections[0].items[0].memberItem.itemId").value(itemId.toString()))
			.andExpect(jsonPath("$.data.sections[0].items[0].memberItem.itemVersion").value(1));

		// 다른 회원이 고쳐 판이 올라가면 지금 최신 판을 준다(고정본 시점의 판이 아님)
		supplement(itemId, 2, "ACTIVE");
		as(adminId).andExpect(jsonPath("$.data.sections[0].items[0].memberItem.itemVersion").value(2));

		// 지운 항목(최신 판 DELETED)은 고치거나 지울 수 없어 주지 않는다
		supplement(itemId, 3, "DELETED");
		as(adminId).andExpect(jsonPath("$.data.sections[0].items[0].memberItem").value(nullValue()));
	}

	@Test
	void 회원이_입력한_수행_이력은_실적마다_수정_삭제용_번호를_준다() throws Exception {
		String first = JsonPath.read(submitReturning(project("공공데이터 플랫폼 구축")), "$.data.itemId");
		String second = JsonPath.read(submitReturning(project("지능형 민원 상담")), "$.data.itemId");

		String view = viewOf(adminId);
		assertThat(JsonPath.<List<String>>read(view, "$.data.performance.other[*].recordId"))
			.containsExactlyInAnyOrder(first, second);
		assertThat(JsonPath.<List<String>>read(view, "$.data.performance.other[*].memberItem.itemId"))
			.containsExactlyInAnyOrder(first, second);
		assertThat(JsonPath.<List<Integer>>read(view, "$.data.performance.other[*].memberItem.itemVersion"))
			.containsExactly(1, 1);
	}

	private static final String SW_ENGINEER = "$.data.sections[1].items[?(@.field == 'swEngineerCount')]";

	private static String project(String title) {
		return """
			{"field": "project", "category": "PROJECT_HISTORY",
			 "value": {"title": "%s", "client": "한국지능정보사회진흥원", "periodStart": "2024-03-01",
			           "periodEnd": "2024-12-31", "amount": 300000000, "currency": "KRW",
			           "completionStatus": "USER_CONFIRMED_COMPLETED"}}
			""".formatted(title);
	}

	private UUID supplement(UUID itemId, int version, String status) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO user_supplements (id, company_id, author_user_id, field_code, value_json, scope_json,
			    supplement_type, verification_status, submitted_at, item_id, item_version, item_status)
			VALUES (?, ?, ?, 'companyName', '"사이42"'::jsonb, '{}'::jsonb, 'DIRECT_INPUT', 'UNVERIFIED',
			        now(), ?, ?, ?)
			""", id, companyId, adminId, itemId, version, status);
		return id;
	}

	private String submitReturning(String body) throws Exception {
		return mockMvc.perform(post(PROFILE_ITEMS_PATH, companyId)
				.header(DevAuthenticationFilter.HEADER, adminId.toString())
				.contentType(MediaType.APPLICATION_JSON).content(body))
			.andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
	}

	private String viewOf(UUID userId) throws Exception {
		return as(userId).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
	}

	private UUID connectMember(String name) {
		UUID user = createUser(name);
		jdbc.update("""
			INSERT INTO company_members (id, user_id, company_id, company_role, connection_status, joined_at)
			VALUES (?, ?, ?, 'MEMBER', 'CONNECTED', now())
			""", IdGenerator.newId(), user, companyId);
		return user;
	}

	private void financial(String field, int fiscalYear, String consolidation, long amount) throws Exception {
		submit("""
			{"field": "%s", "scope": {"fiscalYear": %d, "consolidation": "%s"},
			 "value": {"amount": %d, "currency": "KRW"}}
			""".formatted(field, fiscalYear, consolidation, amount));
	}

	// 직접 보완(6.11)으로 입력하면 그 자리에서 프로필을 다시 확정한다
	private void submit(String body) throws Exception {
		mockMvc.perform(post(PROFILE_ITEMS_PATH, companyId).header(DevAuthenticationFilter.HEADER, adminId.toString())
				.contentType(MediaType.APPLICATION_JSON).content(body))
			.andExpect(status().isCreated());
	}

	private ResultActions as(UUID userId) throws Exception {
		return as(userId, companyId);
	}

	private ResultActions as(UUID userId, UUID company) throws Exception {
		return mockMvc.perform(get(PATH, company).header(DevAuthenticationFilter.HEADER, userId.toString()));
	}

	private Source source(UUID company, String sourceSystem, String serviceName, String operation) {
		UUID callId = apiCallRecorder.start(ApiCallRequest.of(sourceSystem, serviceName, operation, Map.of(),
			Map.of()));
		return new Source(company, callId, sourceSystem, operation);
	}

	private void observe(Source source, String field, Object value) {
		records.observe(Observation.verified(source, field, value, null, LocalDate.parse("2026-10-30"), "/items/0",
			"/" + field));
	}

	private void observeScoped(Source source, String field, String month, Object value) {
		records.observe(new Observation(source, field, Map.of("month", month), value, null, null,
			LocalDate.parse(month + "-01"), "VERIFIED", SourceRecords.ValueStatus.PRESENT, "/items/0", "/" + field));
	}

	// ProcurementProjects.observe와 같은 모양의 수행 이력 관측
	private void performance(Source source, String field, UUID projectId, String type, String sourceType,
		String startDate, Map<String, Object> amounts) {
		Map<String, Object> value = new LinkedHashMap<>(amounts);
		value.put("projectId", projectId.toString());
		value.put("sourceType", sourceType);
		value.put("type", type);
		value.put("title", "과제 " + startDate);
		value.put("agency", "한국지능정보사회진흥원");
		value.put("startDate", startDate);
		value.put("amountSourceType", sourceType);
		records.observe(new Observation(source, field, Map.of("project", projectId.toString()), value, null, null,
			LocalDate.parse(startDate), "VERIFIED", SourceRecords.ValueStatus.PRESENT, "/items/0", "/"));
	}

	private UUID job(UUID company, String sourceSystem, String domain, String status, String errorCode) {
		UUID jobId = syncJobs.enqueue(new EnqueueCommand(company, sourceSystem, domain, Map.of(), Map.of(),
			"test:" + UUID.randomUUID())).jobId();
		jdbc.update("""
			UPDATE external_api_sync_jobs
			SET job_status = ?, attempt_count = 1, started_at = requested_at, completed_at = requested_at,
			    error_code = ?, collection_complete = (CAST(? AS text) = 'SUCCEEDED'),
			    completion_evidence_json = CASE WHEN CAST(? AS text) = 'SUCCEEDED' THEN '{"schema_version":1}'::jsonb END
			WHERE id = ?
			""", status, errorCode, status, status, jobId);
		return jobId;
	}

	private UUID createUser(String name) {
		return users.save(User.signUp("user-" + UUID.randomUUID() + "@sai42.co.kr", name, "{bcrypt}not-used",
			Instant.now())).getId();
	}

	private UUID createCompany(String businessRegistrationNo) {
		transactionTemplate.executeWithoutResult(status ->
			companies.insertIfAbsent(IdGenerator.newId(), businessRegistrationNo, "테스트"));
		return companies.findByBusinessRegistrationNo(businessRegistrationNo).orElseThrow().getId();
	}
}

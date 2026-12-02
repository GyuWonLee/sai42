package a509.sai42.company.profile.supplement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.collection.SyncJobService;
import a509.sai42.collection.SyncJobService.EnqueueCommand;
import a509.sai42.common.analysis.AnalysisInvalidation;
import a509.sai42.common.analysis.AnalysisInvalidationGateway;
import a509.sai42.common.analysis.InvalidationResult;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.api.CompanyProfileSnapshot;
import a509.sai42.company.api.EvidenceAvailability;
import a509.sai42.company.api.EvidenceAvailability.SourceStatus;
import a509.sai42.company.api.EvidenceAvailability.Status;
import a509.sai42.company.api.PerformanceRecord;
import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.company.profile.DbCompanyProfileQueryService;
import a509.sai42.company.profile.ProfileFinalizer;
import a509.sai42.company.profile.collect.ProcurementProjects;
import a509.sai42.company.profile.collect.SourceRecords;
import a509.sai42.company.profile.collect.SourceRecords.Observation;
import a509.sai42.company.profile.collect.SourceRecords.Source;
import a509.sai42.integration.support.ApiCallRecorder;
import a509.sai42.integration.support.ApiCallRequest;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 자동 수집 항목 삭제. 분석 무효화 연결부(10.2)는 가짜 빈으로 바꿔 끼운다. 특허는 KiprisPatentCollectorTest에서 확인한다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class CollectedItemExclusionApiTest {

	private static final String PATH = "/api/v1/companies/{companyId}/collected-item-exclusions";

	@MockitoBean
	AnalysisInvalidationGateway invalidations;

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
	ProfileFinalizer finalizer;

	@Autowired
	SourceRecords records;

	@Autowired
	ApiCallRecorder apiCallRecorder;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	SyncJobService syncJobs;

	@Autowired
	TransactionTemplate transactionTemplate;

	private UUID companyId;
	private UUID adminId;
	private UUID memberId;

	@BeforeEach
	void setUp() {
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		transactionTemplate.executeWithoutResult(status -> companies.insertIfAbsent(IdGenerator.newId(), brn, "테스트"));
		companyId = companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
		adminId = createUser("관리자");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.confirmFirstAdmin(adminId, companyId, Instant.now()));
		memberId = createUser("일반 회원");
		jdbc.update("""
			INSERT INTO company_members (id, user_id, company_id, company_role, connection_status, joined_at)
			VALUES (?, ?, ?, 'MEMBER', 'CONNECTED', now())
			""", IdGenerator.newId(), memberId, companyId);
		when(invalidations.invalidate(any())).thenAnswer(call ->
			new InvalidationResult(call.<AnalysisInvalidation>getArgument(0).invalidationId(), 1));
	}

	@Test
	void 일반_회원이_수행_이력을_지우면_새_확정에서_빠지고_다시_수집해도_빠진_채다() throws Exception {
		UUID kept = UUID.randomUUID();
		UUID removed = UUID.randomUUID();
		performance(kept, "남길 계약");
		performance(removed, "지울 계약");
		finalizer.finalizeProfile(companyId, "TEST");
		UUID revisionBefore = profiles.findLatestProfile(companyId, DataBasis.COMPANY_SHARED).orElseThrow()
			.revisionId();

		exclude(memberId, """
			{"targetType": "PERFORMANCE_RECORD", "targetKey": "%s"}
			""".formatted(removed))
			.andExpect(status().isCreated())
			.andExpect(jsonPath("$.data.targetType").value("PERFORMANCE_RECORD"))
			.andExpect(jsonPath("$.data.targetKey").value(removed.toString()))
			.andExpect(jsonPath("$.data.excludedBy.name").value("일반 회원"))
			.andExpect(jsonPath("$.data.excludedAt").isNotEmpty())
			.andExpect(jsonPath("$.data.invalidatedAnalysisCount").value(1))
			.andExpect(jsonPath("$.warnings[0].code").value("REANALYSIS_PENDING"));

		ArgumentCaptor<AnalysisInvalidation> request = ArgumentCaptor.forClass(AnalysisInvalidation.class);
		verify(invalidations).invalidate(request.capture());
		assertThat(request.getValue().reason()).isEqualTo("COMPANY_PROFILE_ITEM_DELETED");
		assertThat(request.getValue().target()).isEqualTo(new AnalysisInvalidation.Target("COMPANY_COLLECTED_ITEM",
			"PERFORMANCE_RECORD:" + removed));
		assertThat(jdbc.queryForObject("""
			SELECT change_type FROM company_outbox_events WHERE company_id = ? AND data_basis = 'COMPANY_SHARED'
			ORDER BY occurred_at DESC, id DESC LIMIT 1
			""", String.class, companyId)).isEqualTo("REMOVED");
		assertThat(recordIds(DataBasis.COMPANY_SHARED)).containsExactly(kept);
		assertThat(recordIds(DataBasis.PUBLIC_ONLY)).containsExactly(kept);
		// 이전 확정본은 그대로이고, 지운 실적의 근거만 현재 사용 금지(BLOCKED, 원천은 그대로라 SOURCE_DELETED 아님)
		List<PerformanceRecord> before = profiles.findPerformanceSnapshot(companyId, DataBasis.COMPANY_SHARED,
			revisionBefore).orElseThrow().records();
		assertThat(before).hasSize(2);
		assertThat(profiles.findEvidenceAvailability(companyId, DataBasis.COMPANY_SHARED, revisionBefore,
			List.of(evidenceOf(before, removed), evidenceOf(before, kept))))
			.extracting(EvidenceAvailability::status, EvidenceAvailability::sourceStatus)
			.containsExactly(tuple(Status.BLOCKED, SourceStatus.AVAILABLE), tuple(Status.AVAILABLE, SourceStatus.AVAILABLE));

		// 다시 수집해 같은 과제 관측이 새로 와도 빠진 채다
		performance(removed, "지울 계약");
		finalizer.finalizeProfile(companyId, "TEST");
		assertThat(recordIds(DataBasis.COMPANY_SHARED)).containsExactly(kept);
	}

	@Test
	void 지점_지역은_항목_키와_범위로_지우고_같은_요청을_다시_보내면_처음_기록을_돌려준다() throws Exception {
		Map<String, Object> branch = new LinkedHashMap<>();
		branch.put("sido", "대전광역시");
		branch.put("address", "대전광역시 유성구 가정로 218");
		records.observe(new Observation(source("G2B", "UsrInfoService02", "getPrcrmntCorpBasicInfo02"),
			ProfileFields.BRANCH_REGIONS, Map.of("branchKey", "G2B"), branch, null, null,
			LocalDate.parse("2026-10-30"), "VERIFIED", SourceRecords.ValueStatus.PRESENT, "/items/0", "/adrs"));
		finalizer.finalizeProfile(companyId, "TEST");
		String body = """
			{"targetType": "PROFILE_VALUE", "field": "branchRegions", "scope": {"branchKey": "G2B"}}
			""";

		CompanyProfileSnapshot before = profiles.findLatestProfile(companyId, DataBasis.PUBLIC_ONLY).orElseThrow();
		UUID revisionBefore = before.revisionId();
		UUID branchEvidence = before.items(ProfileFields.BRANCH_REGIONS).getFirst().evidenceIds().getFirst();

		exclude(adminId, body)
			.andExpect(status().isCreated())
			.andExpect(jsonPath("$.data.field").value("branchRegions"))
			.andExpect(jsonPath("$.data.scope.branchKey").value("G2B"))
			.andExpect(jsonPath("$.data.excludedBy.name").value("관리자"));
		assertThat(profiles.findLatestProfile(companyId, DataBasis.COMPANY_SHARED).orElseThrow()
			.items(ProfileFields.BRANCH_REGIONS)).isEmpty();
		assertThat(profiles.findLatestProfile(companyId, DataBasis.PUBLIC_ONLY).orElseThrow()
			.items(ProfileFields.BRANCH_REGIONS)).isEmpty();
		assertThat(profiles.findEvidenceAvailability(companyId, DataBasis.PUBLIC_ONLY, revisionBefore,
			List.of(branchEvidence))).extracting(EvidenceAvailability::status).containsExactly(Status.BLOCKED);

		// 다른 회원이 같은 대상을 다시 보내도 처음 기록(지운 회원·시각) 그대로, 무효화는 한 번만
		exclude(memberId, body)
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.excludedBy.name").value("관리자"))
			.andExpect(jsonPath("$.data.invalidatedAnalysisCount").isEmpty());
		verify(invalidations).invalidate(any());
		assertThat(jdbc.queryForObject("SELECT count(*) FROM company_profile_exclusions WHERE company_id = ?",
			Long.class, companyId)).isEqualTo(1);
	}

	@Test
	void 없는_대상은_404_지울_수_없는_항목이나_형식이_틀리면_400_연결_회원이_아니면_403이다() throws Exception {
		performance(UUID.randomUUID(), "계약");
		finalizer.finalizeProfile(companyId, "TEST");

		exclude(memberId, """
			{"targetType": "PERFORMANCE_RECORD", "targetKey": "%s"}
			""".formatted(UUID.randomUUID())).andExpect(status().isNotFound());
		exclude(memberId, """
			{"targetType": "PATENT", "targetKey": "1020990000000"}
			""").andExpect(status().isNotFound());
		exclude(memberId, """
			{"targetType": "PERFORMANCE_RECORD", "targetKey": "not-a-uuid"}
			""").andExpect(status().isBadRequest());
		exclude(memberId, """
			{"targetType": "PROFILE_VALUE", "field": "companyName", "scope": {}}
			""").andExpect(status().isBadRequest());
		exclude(memberId, """
			{"targetType": "PATENT"}
			""").andExpect(status().isBadRequest());
		exclude(createUser("외부인"), """
			{"targetType": "PATENT", "targetKey": "1020990000000"}
			""").andExpect(status().isForbidden());
		verify(invalidations, never()).invalidate(any());
	}

	@Test
	void 무효화가_실패하면_503이고_제외를_남기지_않는다() throws Exception {
		doThrow(new IllegalStateException("분석 무효화 장애")).when(invalidations).invalidate(any());
		UUID project = UUID.randomUUID();
		performance(project, "계약");
		finalizer.finalizeProfile(companyId, "TEST");

		exclude(memberId, """
			{"targetType": "PERFORMANCE_RECORD", "targetKey": "%s"}
			""".formatted(project))
			.andExpect(status().isServiceUnavailable())
			.andExpect(jsonPath("$.error.code").value("ANALYSIS_INVALIDATION_FAILED"));
		assertThat(jdbc.queryForObject("SELECT count(*) FROM company_profile_exclusions WHERE company_id = ?",
			Long.class, companyId)).isZero();
		assertThat(recordIds(DataBasis.COMPANY_SHARED)).containsExactly(project);
	}

	private ResultActions exclude(UUID userId, String body) throws Exception {
		return mockMvc.perform(post(PATH, companyId).header(DevAuthenticationFilter.HEADER, userId.toString())
			.contentType(MediaType.APPLICATION_JSON).content(body));
	}

	private static UUID evidenceOf(List<PerformanceRecord> records, UUID recordId) {
		return records.stream().filter(record -> record.recordId().equals(recordId)).findFirst().orElseThrow()
			.evidenceIds().getFirst();
	}

	private List<UUID> recordIds(DataBasis basis) {
		return profiles.findPerformanceRecords(companyId, basis).stream().map(PerformanceRecord::recordId).toList();
	}

	// 나라장터 낙찰 수행 이력 관측(ProcurementProjects가 남기는 요약 값과 같은 모양). 수집 상태에 낙찰 출처가 있어야 한다
	private void performance(UUID projectId, String title) {
		UUID jobId = syncJobs.enqueue(new EnqueueCommand(companyId, "G2B", "AWARD", Map.of(), Map.of(),
			"test:" + UUID.randomUUID())).jobId();
		jdbc.update("""
			UPDATE external_api_sync_jobs
			SET job_status = 'SUCCEEDED', attempt_count = 1, started_at = requested_at, completed_at = requested_at,
			    collection_complete = true, completion_evidence_json = '{"schema_version":1}'::jsonb
			WHERE id = ?
			""", jobId);
		Map<String, Object> value = new LinkedHashMap<>();
		value.put("projectId", projectId.toString());
		value.put("sourceType", "G2B_AWARD");
		value.put("type", "PROCUREMENT_AWARD");
		value.put("title", title);
		value.put("agency", "한국지능정보사회진흥원");
		value.put("startDate", "2025-01-01");
		value.put("amountScope", "UNKNOWN");
		value.put("amountBasis", "NONE");
		records.observe(new Observation(source("G2B", "ScsbidInfoService", "getScsbidListSttusServcPPSSrch"),
			ProcurementProjects.PERFORMANCE_FIELD, Map.of("project", projectId.toString()), value, null, null,
			LocalDate.parse("2025-01-01"), "VERIFIED", SourceRecords.ValueStatus.PRESENT, "/items/0", "/"));
	}

	private Source source(String sourceSystem, String serviceName, String operation) {
		UUID callId = apiCallRecorder.start(ApiCallRequest.of(sourceSystem, serviceName, operation, Map.of(),
			Map.of()));
		return new Source(companyId, callId, sourceSystem, operation);
	}

	private UUID createUser(String name) {
		return users.save(User.signUp("user-" + UUID.randomUUID() + "@sai42.co.kr", name, "{bcrypt}not-used",
			Instant.now())).getId();
	}
}

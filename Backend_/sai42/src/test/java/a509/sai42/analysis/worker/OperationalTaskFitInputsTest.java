package a509.sai42.analysis.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import a509.sai42.analysis.eligibility.EligibilityComposer;
import a509.sai42.analysis.eligibility.FilterResultJudge;
import a509.sai42.analysis.eligibility.JudgmentStatus;
import a509.sai42.analysis.eligibility.StructuredEligibilityService;
import a509.sai42.analysis.input.NoticeFixedInputSource;
import a509.sai42.analysis.input.NoticeFixedInputSource.Area;
import a509.sai42.analysis.input.NoticeFixedInputSource.AreaStatus;
import a509.sai42.analysis.input.NoticeFixedInputSource.CoreTask;
import a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput;
import a509.sai42.analysis.input.NoticeFixedInputSource.NoticeDates;
import a509.sai42.analysis.input.NoticeFixedInputSource.TaskWeight;
import a509.sai42.analysis.input.NoticeStructuredLimitSource;
import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.llm.api.ThreeStageAssessmentManifest;
import a509.sai42.analysis.llm.application.ThreeStageAssessmentService;
import a509.sai42.analysis.result.AnalysisFilterResultRepository;
import a509.sai42.analysis.result.AnalysisResultPersistence;
import a509.sai42.analysis.rules.AnalysisRules;
import a509.sai42.analysis.rules.AnalysisRulesRegistry;
import a509.sai42.analysis.taskfit.integration.TaskMatchClient;
import a509.sai42.analysis.worker.AnalysisExecutionPipeline.Draft;
import a509.sai42.analysis.worker.AnalysisItemClaimRepository.Claim;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.company.api.CompanyProfileQueryService;
import a509.sai42.company.api.CompanyProfileSnapshot;
import a509.sai42.company.api.PerformanceRecord;
import a509.sai42.company.api.PerformanceSnapshot;
import a509.sai42.company.api.SourceCoverage;

/** 운영 9.6 입력 조립(11-11): 고정 값만으로 과업·가중치·실적·자격·정형 제한·기준일을 모은다. */
class OperationalTaskFitInputsTest {

	final UUID company = UUID.randomUUID(), revision = UUID.randomUUID(), notice = UUID.randomUUID(), bundle = UUID.randomUUID();
	final UUID task = UUID.randomUUID(), span = UUID.randomUUID(), record = UUID.randomUUID(), evidence = UUID.randomUUID();
	final Claim claim = new Claim(UUID.randomUUID(), UUID.randomUUID(), company, UUID.randomUUID(), DataBasis.COMPANY_SHARED, 3L, 1L, 1L, 1,
		"{}", "task-fit-v1");
	final Draft draft = new Draft(UUID.randomUUID(), "a".repeat(64), "model", "prompt");
	final NoticeDates dates = new NoticeDates(null, null, Instant.parse("2026-11-20T06:00:00Z"), Instant.parse("2026-11-25T01:00:00Z"));

	NoticeFixedInputSource fixedInputs = mock(NoticeFixedInputSource.class);
	AnalysisFixedRequestLoader loader = mock(AnalysisFixedRequestLoader.class);
	CompanyProfileQueryService profiles = mock(CompanyProfileQueryService.class);
	AnalysisResultPersistence results = mock(AnalysisResultPersistence.class);
	AnalysisRulesRegistry rules = mock(AnalysisRulesRegistry.class);
	AnalysisFilterResultRepository filters = mock(AnalysisFilterResultRepository.class);
	@SuppressWarnings("unchecked")
	ObjectProvider<NoticeStructuredLimitSource> limits = mock(ObjectProvider.class);

	OperationalTaskFitInputs inputs() {
		return new OperationalTaskFitInputs(fixedInputs, loader, profiles, new StructuredEligibilityService(limits), results, rules, filters);
	}

	FixedInput fixed(List<TaskWeight> weights, NoticeDates noticeDates) {
		return fixed(weights, noticeDates, null, List.of(span));
	}

	FixedInput fixed(List<TaskWeight> weights, NoticeDates noticeDates, NoticeFixedInputSource.TaskEvidenceState state, List<UUID> taskEvidence) {
		return new FixedInput(notice, 1, bundle, 2, "hash", new Area(AreaStatus.EMPTY_CONFIRMED, UUID.randomUUID()), List.of(),
			new Area(AreaStatus.EMPTY_CONFIRMED, UUID.randomUUID()), List.of(), List.of(), new Area(AreaStatus.READY_DATA, null, null, null, state),
			List.of(new CoreTask(task, "문서 검색 시스템 구축", "Elasticsearch", " ", null, taskEvidence)), weights, null, noticeDates);
	}

	ThreeStageAssessmentService.Result result(Map<UUID, java.util.Set<UUID>> citations) {
		var result = result();
		when(result.extractionTaskCitations()).thenReturn(citations);
		return result;
	}

	static final List<SourceCoverage> DONE = List.of(coverage(SourceCoverage.CollectionState.SUCCEEDED));

	@Test
	void 채택에_013이_없다고_BE2가_확인하면_같은_과업의_승인_추출_인용과_대체_사유를_보낸다() {
		UUID c1 = UUID.randomUUID(), c2 = UUID.randomUUID();
		var weight = List.of(new TaskWeight(task, BigDecimal.ONE, "v", "EQUAL"));
		stub(fixed(weight, dates, NoticeFixedInputSource.TaskEvidenceState.ADOPTION_HAS_NO_013, List.of()), DONE);
		var request = inputs().input(claim, draft, result(Map.of(task, java.util.Set.of(c1, c2), UUID.randomUUID(), java.util.Set.of(span))))
			.request();
		assertThat(request.tasks()).singleElement().satisfies(t -> {
			assertThat(t.evidenceSource()).isEqualTo(TaskMatchClient.EvidenceSource.EXTRACTION_CITATION);
			assertThat(t.noticeEvidenceIds()).as("다른 후보의 인용은 넣지 않는다").containsExactlyInAnyOrder(c1, c2);
		});
		assertThat(request.evidenceFallbackReason()).isEqualTo(TaskMatchClient.FALLBACK_ADOPTION_HAS_NO_013);
		// 그 과업의 승인 인용이 없으면 유료 단계 전에 보류한다
		assertThatThrownBy(() -> inputs().input(claim, draft, result(Map.of()))).isInstanceOf(AssessmentFailure.class)
			.hasMessageStartingWith("TASK_EVIDENCE_EMPTY");
	}

	@Test
	void 채택_013이_있으면_채택_근거만_보내고_추출_인용은_쓰지_않는다() {
		var weight = List.of(new TaskWeight(task, BigDecimal.ONE, "v", "EQUAL"));
		stub(fixed(weight, dates, NoticeFixedInputSource.TaskEvidenceState.ADOPTED_013, List.of(span)), DONE);
		var request = inputs().input(claim, draft, result(Map.of(task, java.util.Set.of(UUID.randomUUID())))).request();
		assertThat(request.tasks()).singleElement().satisfies(t -> {
			assertThat(t.evidenceSource()).isEqualTo(TaskMatchClient.EvidenceSource.ADOPTED_013);
			assertThat(t.noticeEvidenceIds()).containsExactly(span);
		});
		assertThat(request.evidenceFallbackReason()).isNull();
	}

	/** §10 봉투 대조(개발 6번): 9.6에 보낼 과업·허용 근거가 101에 고정한 봉투와 다르면 송신 전에 보류한다. 봉투 없이 고정한 분석은 대조하지 않는다. */
	@Test
	void 보낼_과업_근거가_고정_봉투와_다르면_유료_호출_전에_보류한다() {
		var weight = List.of(new TaskWeight(task, BigDecimal.ONE, "v", "EQUAL"));
		stub(fixed(weight, dates, NoticeFixedInputSource.TaskEvidenceState.ADOPTED_013, List.of(span)), DONE);
		java.util.function.Function<UUID, Optional<Map<String, List<String>>>> same = a -> Optional.of(Map.of(task.toString(), List.of(span.toString())));
		java.util.function.Function<UUID, Optional<Map<String, List<String>>>> otherEvidence =
			a -> Optional.of(Map.of(task.toString(), List.of(UUID.randomUUID().toString())));
		java.util.function.Function<UUID, Optional<Map<String, List<String>>>> otherTask = a -> Optional.of(Map.of(UUID.randomUUID().toString(), List.of(span.toString())));
		assertThat(inputs(same).input(claim, draft, result()).request().tasks()).singleElement()
			.satisfies(t -> assertThat(t.noticeEvidenceIds()).containsExactly(span));
		for (var envelope : List.of(otherEvidence, otherTask)) {
			assertThatThrownBy(() -> inputs(envelope).input(claim, draft, result())).isInstanceOf(AssessmentFailure.class)
				.hasMessageStartingWith("TASK_EVIDENCE_ENVELOPE_MISMATCH");
		}
		// 대체 경로(채택 013 없음)는 봉투 근거가 비어 있는 것이 정상: 과업 집합만 대조한다
		UUID c1 = UUID.randomUUID();
		stub(fixed(weight, dates, NoticeFixedInputSource.TaskEvidenceState.ADOPTION_HAS_NO_013, List.of()), DONE);
		java.util.function.Function<UUID, Optional<Map<String, List<String>>>> emptyEvidence = a -> Optional.of(Map.of(task.toString(), List.of()));
		assertThat(inputs(emptyEvidence).input(claim, draft, result(Map.of(task, java.util.Set.of(c1)))).request().tasks()).hasSize(1);
		assertThatThrownBy(() -> inputs(otherTask).input(claim, draft, result(Map.of(task, java.util.Set.of(c1)))))
			.isInstanceOf(AssessmentFailure.class).hasMessageStartingWith("TASK_EVIDENCE_ENVELOPE_MISMATCH");
	}

	OperationalTaskFitInputs inputs(java.util.function.Function<UUID, Optional<Map<String, List<String>>>> envelopeTasks) {
		return new OperationalTaskFitInputs(fixedInputs, loader, profiles, new StructuredEligibilityService(limits), results, rules, filters,
			envelopeTasks);
	}

	@Test
	void 가중치_중복과_정책_불일치는_고정_입력_검증으로_거절한다() {
		stub(fixed(List.of(new TaskWeight(task, BigDecimal.ONE, "v", "EQUAL"), new TaskWeight(task, BigDecimal.TEN, "v", "EQUAL")), dates), DONE);
		assertThatThrownBy(() -> inputs().input(claim, draft, result())).isInstanceOf(AssessmentFailure.class)
			.hasMessageContaining("duplicate fixed weight");
		UUID other = UUID.randomUUID();
		var twoTasks = new FixedInput(notice, 1, bundle, 2, "hash", new Area(AreaStatus.EMPTY_CONFIRMED, UUID.randomUUID()), List.of(),
			new Area(AreaStatus.EMPTY_CONFIRMED, UUID.randomUUID()), List.of(), List.of(), new Area(AreaStatus.READY_DATA, null),
			List.of(new CoreTask(task, "과업 하나", null, null, null, List.of(span)), new CoreTask(other, "과업 둘", null, null, null, List.of(span))),
			List.of(new TaskWeight(task, BigDecimal.ONE, "v1", "EQUAL"), new TaskWeight(other, BigDecimal.ONE, "v2", "EQUAL")), null, dates);
		stub(twoTasks, DONE);
		assertThatThrownBy(() -> inputs().input(claim, draft, result())).isInstanceOf(AssessmentFailure.class)
			.hasMessageContaining("Inconsistent fixed weight identity");
	}

	void stub(FixedInput fixed, List<SourceCoverage> coverage) {
		when(loader.load(claim, draft)).thenReturn(new ThreeStageAssessmentService.Request(draft.analysisId(), company, DataBasis.COMPANY_SHARED,
			revision, 3, notice, UUID.randomUUID(), UUID.randomUUID(), mock(ThreeStageAssessmentManifest.class), bundle, 2));
		when(fixedInputs.fixedInput(notice, bundle, 2)).thenReturn(Optional.of(fixed));
		when(profiles.findProfile(company, DataBasis.COMPANY_SHARED, revision)).thenReturn(Optional.of(new CompanyProfileSnapshot(company,
			DataBasis.COMPANY_SHARED, revision, 3, "a".repeat(64), Instant.parse("2026-11-09T00:00:00Z"), List.of(), List.of())));
		var performance = new PerformanceRecord(record, PerformanceRecord.PerformanceType.PROCUREMENT_CONTRACT, "검색 포털 구축", "조달청", null,
			null, null, null, "G2B_CONTRACT", "VERIFIED", PerformanceRecord.PartyRole.SOLE, null, PerformanceRecord.AmountScope.UNKNOWN,
			PerformanceRecord.AmountBasis.NONE, null, null, List.of(evidence), null, null, null, null, null, null, null);
		when(profiles.findPerformanceSnapshot(company, DataBasis.COMPANY_SHARED, revision)).thenReturn(Optional.of(new PerformanceSnapshot(company,
			DataBasis.COMPANY_SHARED, revision, 3, Instant.parse("2026-11-09T00:00:00Z"), List.of(performance), coverage)));
		when(results.compose(eq(draft.analysisId()), any())).thenReturn(new EligibilityComposer.Outcome(JudgmentStatus.SATISFIED, Map.of(), 0,
			false, false, null));
		when(rules.require("task-fit-v1")).thenReturn(mock(AnalysisRules.class));
	}

	static SourceCoverage coverage(SourceCoverage.CollectionState state) {
		return new SourceCoverage("G2B_CONTRACT", state, state == SourceCoverage.CollectionState.NOT_COLLECTED ? null : Instant.parse("2026-11-09T00:00:00Z"),
			null, null, null, null);
	}

	@Test
	void 연구_과제의_기관은_전문기관_이름표로_보낸다() {
		var rnd = new a509.sai42.company.api.PerformanceRecord(UUID.randomUUID(), a509.sai42.company.api.PerformanceRecord.PerformanceType.RND_PROJECT,
			"AI 과제", " 정보통신기획평가원 ", null, null, null, null, "NTIS_PROJECT", "PUBLIC_SOURCE_CONFIRMED");
		assertThat(OperationalTaskFitInputs.projectDescription(rnd)).as("연구 실적의 전문기관 표시").isEqualTo("전문기관: 정보통신기획평가원");
		var contract = new a509.sai42.company.api.PerformanceRecord(UUID.randomUUID(), a509.sai42.company.api.PerformanceRecord.PerformanceType.PROCUREMENT_CONTRACT,
			"포털", "조달청", null, null, null, null, "G2B_CONTRACT", "PUBLIC_SOURCE_CONFIRMED");
		assertThat(OperationalTaskFitInputs.projectDescription(contract)).isEqualTo("발주기관: 조달청");
		var unknown = new a509.sai42.company.api.PerformanceRecord(UUID.randomUUID(), a509.sai42.company.api.PerformanceRecord.PerformanceType.RND_PROJECT,
			"과제", " ", null, null, null, null, "NTIS_PROJECT", "PUBLIC_SOURCE_CONFIRMED");
		assertThat(OperationalTaskFitInputs.projectDescription(unknown)).isNull();
	}

	@Test
	void NTIS_과제는_기관_종류별_이름표와_연구_목표_내용_키워드를_줄로_잇고_잘린_값은_일부로_표시한다() {
		var research = new a509.sai42.company.api.PerformanceRecord.ResearchDetails(" 공공 데이터 의미 검색 엔진 개발 ", true, "검색 품질 평가 체계 구축", false,
			List.of("의미 검색", " ", "semantic search"));
		var managing = new a509.sai42.company.api.PerformanceRecord(UUID.randomUUID(), a509.sai42.company.api.PerformanceRecord.PerformanceType.RND_PROJECT,
			"AI 과제", "한국연구재단", null, null, null, null, "NTIS_PROJECT", "PUBLIC_SOURCE_CONFIRMED", null, null,
			a509.sai42.company.api.PerformanceRecord.AmountScope.UNKNOWN, a509.sai42.company.api.PerformanceRecord.AmountBasis.NONE, null, null, List.of(),
			null, null, null, null, null, null, null, research, a509.sai42.company.api.PerformanceRecord.AgencyKind.MANAGING_AGENCY);
		assertThat(OperationalTaskFitInputs.projectDescription(managing)).isEqualTo(
			"관리기관: 한국연구재단\n연구 목표: 공공 데이터 의미 검색 엔진 개발 (일부)\n연구 내용: 검색 품질 평가 체계 구축\n키워드: 의미 검색, semantic search");
		var ministry = new a509.sai42.company.api.PerformanceRecord(UUID.randomUUID(), a509.sai42.company.api.PerformanceRecord.PerformanceType.RND_PROJECT,
			"AI 과제", "과학기술정보통신부", null, null, null, null, "NTIS_PROJECT", "PUBLIC_SOURCE_CONFIRMED", null, null,
			a509.sai42.company.api.PerformanceRecord.AmountScope.UNKNOWN, a509.sai42.company.api.PerformanceRecord.AmountBasis.NONE, null, null, List.of(),
			null, null, null, null, null, null, null, null, a509.sai42.company.api.PerformanceRecord.AgencyKind.MINISTRY);
		assertThat(OperationalTaskFitInputs.projectDescription(ministry)).as("연구 정보가 없으면 기관 줄만").isEqualTo("부처: 과학기술정보통신부");
		var onlyResearch = new a509.sai42.company.api.PerformanceRecord(UUID.randomUUID(), a509.sai42.company.api.PerformanceRecord.PerformanceType.RND_PROJECT,
			"AI 과제", null, null, null, null, null, "NTIS_PROJECT", "PUBLIC_SOURCE_CONFIRMED", null, null,
			a509.sai42.company.api.PerformanceRecord.AmountScope.UNKNOWN, a509.sai42.company.api.PerformanceRecord.AmountBasis.NONE, null, null, List.of(),
			null, null, null, null, null, null, null, new a509.sai42.company.api.PerformanceRecord.ResearchDetails(null, false, "요약", true, List.of()), null);
		assertThat(OperationalTaskFitInputs.projectDescription(onlyResearch)).as("기관을 모르면 연구 줄만, 빈 줄 없음").isEqualTo("연구 내용: 요약 (일부)");
	}

	ThreeStageAssessmentService.Result result() {
		return mock(ThreeStageAssessmentService.Result.class, RETURNS_DEEP_STUBS);
	}

	@Test
	void 고정_값으로_과업_가중치_실적_자격_정형제한_기준일을_모은다() {
		stub(fixed(List.of(new TaskWeight(task, new BigDecimal("1"), "equal-weight/v1", "EQUAL")), dates), List.of(coverage(SourceCoverage.CollectionState.SUCCEEDED)));
		var input = inputs().input(claim, draft, result());
		var request = input.request();
		assertThat(request.tasks()).hasSize(1);
		assertThat(request.tasks().getFirst().text()).as("빈 칸은 빼고 줄바꿈으로 잇는다").isEqualTo("문서 검색 시스템 구축\nElasticsearch");
		assertThat(request.tasks().getFirst().noticeEvidenceIds()).containsExactly(span);
		assertThat(request.projects()).singleElement().satisfies(p -> {
			assertThat(p.id()).isEqualTo(record);
			assertThat(p.title()).isEqualTo("검색 포털 구축");
			assertThat(p.description()).as("설명 칸이 없어 발주기관을 이름표와 함께 넣는다").isEqualTo("발주기관: 조달청");
			assertThat(p.companyEvidenceIds()).containsExactly(evidence);
		});
		assertThat(request.companyComparisonCompleted()).isTrue();
		assertThat(input.weights()).containsEntry(task, new BigDecimal("1"));
		assertThat(input.weightBasis()).isEqualTo(new a509.sai42.analysis.taskfit.TaskFitAssessmentStage.WeightBasis("EQUAL", "equal-weight/v1"));
		assertThat(input.deadline()).as("등록 마감").isEqualTo(Instant.parse("2026-11-20T06:00:00Z"));
		// BE2 정형 포트가 없으면 업종·지역은 원문 확인(불명), 제재 이력이 없는 프로필은 불명
		assertThat(input.filters()).containsExactly(FilterResultJudge.Status.UNDETERMINED, FilterResultJudge.Status.UNDETERMINED,
			FilterResultJudge.Status.UNDETERMINED);
		assertThat(input.provenEmptyTasks()).isFalse();
		inputs().persistFilters(claim, draft);
		verify(filters).save(eq(draft.analysisId()), any());
	}

	@Test
	void 가중치가_없으면_보류하고_기준일_불명은_보존하며_수집_실패는_비교완료가_아니다() {
		stub(fixed(List.of(new TaskWeight(task, null, "equal-weight/v1", "NONE")), dates), List.of(coverage(SourceCoverage.CollectionState.SUCCEEDED)));
		assertThatThrownBy(() -> inputs().input(claim, draft, result())).isInstanceOf(AssessmentFailure.class)
			.hasMessageStartingWith("WEIGHTS_NOT_READY");
		stub(fixed(List.of(new TaskWeight(task, BigDecimal.ONE, "v", "EQUAL")), NoticeDates.UNKNOWN), List.of(coverage(SourceCoverage.CollectionState.SUCCEEDED)));
		var unknownDate=inputs().input(claim,draft,result());
		assertThat(unknownDate.deadline()).isNull();
		assertThat(unknownDate.request().tasks()).hasSize(1);
		assertThat(unknownDate.filters()).containsExactly(FilterResultJudge.Status.UNDETERMINED,FilterResultJudge.Status.UNDETERMINED,FilterResultJudge.Status.UNDETERMINED);
		inputs().persistFilters(claim,draft);
		verify(filters).save(eq(draft.analysisId()),any());
		stub(fixed(List.of(new TaskWeight(task, BigDecimal.ONE, "v", "EQUAL")), dates), List.of(coverage(SourceCoverage.CollectionState.FAILED)));
		assertThat(inputs().input(claim, draft, result()).request().companyComparisonCompleted()).isFalse();
	}
}

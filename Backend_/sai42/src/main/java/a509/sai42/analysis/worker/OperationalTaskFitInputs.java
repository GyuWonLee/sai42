package a509.sai42.analysis.worker;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import a509.sai42.analysis.eligibility.StructuredEligibilityService;
import a509.sai42.analysis.eligibility.StructuredFilterResults;
import a509.sai42.analysis.input.NoticeFixedInputSource;
import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.llm.application.ThreeStageAssessmentService;
import a509.sai42.analysis.result.AnalysisResultPersistence;
import a509.sai42.analysis.rules.AnalysisRulesRegistry;
import a509.sai42.analysis.taskfit.TaskFitAssessmentStage;
import a509.sai42.analysis.taskfit.integration.TaskMatchClient;
import a509.sai42.analysis.worker.AnalysisExecutionPipeline.Draft;
import a509.sai42.analysis.worker.AnalysisItemClaimRepository.Claim;
import a509.sai42.company.api.CompanyProfileQueryService;
import a509.sai42.company.api.SourceCoverage;

/**
 * 운영 9.6 입력 조립(11-11, 체크리스트 §2 ⑤·§4). 분석이 고정한 값만 쓴다.
 * <ul>
 *   <li>과업·가중치: 고정한 채택 묶음(같은 {@code bundleId}·{@code pointerSeq})의 S3 핵심 과업과 S4 가중치. 과업 문장은 목적·기술·산출물·범위를 이은 것,
 *       근거는 채택 013 근거({@code evidenceSpanIds}, {@code ADOPTED_013}). BE2가 {@code ADOPTION_HAS_NO_013}을 확인한 경우에만
 *       같은 과업의 승인 1단계 추출 인용({@code EXTRACTION_CITATION})과 대체 사유를 보낸다. 가중치가 없는 과업이 있으면 임의 동일 비중을 넣지 않고 보류하고,
 *       가중치 중복·정책 불일치는 {@code Input.fromFixed} 검증을 그대로 쓴다.
 *       과업 영역이 정상 0건이면 비교 없이 "증명된 빈 과업"으로 넘긴다.</li>
 *   <li>회사 실적: BE1 고정 실적 스냅숏({@code findPerformanceSnapshot}) — ID·이름·출처·근거(056).
 *       실적 설명 칸이 어느 출처에도 없어 설명({@code description})에는 발주기관({@code agencyName})을 넣는다. 기관을 모르면 null.
 *       모든 출처 수집이 정상 완료일 때만 "회사 비교 완료"(근거 없음 판정 허용)로 보낸다.</li>
 *   <li>자격·정형 제한: 계획 판정을 고정 010 트리로 재조합한 요약, 공고 정형값·고정 프로필로 판정한 112 상태(업종·지역·제재).</li>
 *   <li>기준일·마감: 자격 기준일(등록 마감, 없으면 입찰 마감). 모르면 보류한다.</li>
 * </ul>
 */
public final class OperationalTaskFitInputs implements OperationalAnalysisBindings.TaskFitInputs {

	private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(OperationalTaskFitInputs.class);

	private final NoticeFixedInputSource fixedInputs;
	private final AnalysisFixedRequestLoader loader;
	private final CompanyProfileQueryService profiles;
	private final StructuredEligibilityService structured;
	private final AnalysisResultPersistence results;
	private final AnalysisRulesRegistry rules;
	private final a509.sai42.analysis.result.AnalysisFilterResultRepository filterResults;
	/** 분석 ID → 고정 봉투의 과업 근거(§10, {@link AnalysisInputFixingRepository#envelopeTasks}). 봉투 없이 고정한 분석이면 비어 있다 */
	private final java.util.function.Function<UUID, java.util.Optional<Map<String, List<String>>>> envelopeTasks;

	public OperationalTaskFitInputs(NoticeFixedInputSource fixedInputs, AnalysisFixedRequestLoader loader, CompanyProfileQueryService profiles,
		StructuredEligibilityService structured, AnalysisResultPersistence results, AnalysisRulesRegistry rules,
		a509.sai42.analysis.result.AnalysisFilterResultRepository filterResults) {
		this(fixedInputs, loader, profiles, structured, results, rules, filterResults, analysis -> java.util.Optional.empty());
	}

	public OperationalTaskFitInputs(NoticeFixedInputSource fixedInputs, AnalysisFixedRequestLoader loader, CompanyProfileQueryService profiles,
		StructuredEligibilityService structured, AnalysisResultPersistence results, AnalysisRulesRegistry rules,
		a509.sai42.analysis.result.AnalysisFilterResultRepository filterResults,
		java.util.function.Function<UUID, java.util.Optional<Map<String, List<String>>>> envelopeTasks) {
		this.envelopeTasks = Objects.requireNonNull(envelopeTasks);
		this.filterResults = Objects.requireNonNull(filterResults);
		this.fixedInputs = Objects.requireNonNull(fixedInputs);
		this.loader = Objects.requireNonNull(loader);
		this.profiles = Objects.requireNonNull(profiles);
		this.structured = Objects.requireNonNull(structured);
		this.results = Objects.requireNonNull(results);
		this.rules = Objects.requireNonNull(rules);
	}

	@Override
	public TaskFitAssessmentStage.Input input(Claim claim, Draft draft, ThreeStageAssessmentService.Result result) {
		var request = loader.load(claim, draft);
		var fixed = fixedInputs.fixedInput(request.noticeVersionId(), request.bundleId(), request.pointerSeq())
			.orElseThrow(() -> hold("ADOPTION_NOT_AVAILABLE: the fixed adoption bundle is no longer readable"));
		var filters = StructuredFilterResults.statuses(filterRows(request, fixed));

		if (result == null || result.assessment() == null) throw hold("ASSESSMENT_NOT_AVAILABLE: no three-stage result for the task-fit input");
		var eligibility = results.compose(draft.analysisId(), result.assessment().plan().eligibility().judgments());
        if(a509.sai42.analysis.llm.application.ScopedSourceReview.permitsPartialTaskResult(result.assessment().input(),result.extractionChecksum())) {
            if(eligibility.applicableGroupCount()==0&&filters.contains(a509.sai42.analysis.eligibility.FilterResultJudge.Status.EXCLUDED))
                throw hold("SCOPED_REVIEW_ZERO_GROUP_EXCLUSION: retain source review pending a scoped flag policy");
            eligibility=a509.sai42.analysis.llm.application.ScopedSourceReview.preserveSourceReview(eligibility);
        }

		// 과업 근거 출처(task-match-1.2): 기본은 채택 013(ADOPTED_013). BE2가 정상 응답으로 "채택에 013 없음"(ADOPTION_HAS_NO_013)을
		// 확인한 경우에만(입력 고정이 대체 경로 열림까지 확인) 같은 과업의 승인 1단계 추출 인용(009)으로 대체하고 대체 사유를 붙인다
		boolean fallback = fixed.tasksArea().taskEvidenceState() == NoticeFixedInputSource.TaskEvidenceState.ADOPTION_HAS_NO_013;
		List<TaskMatchClient.Task> tasks = new ArrayList<>();
		for (var task : fixed.tasks()) {
			if (!fallback) {
				tasks.add(new TaskMatchClient.Task(task.taskId(), taskText(task), new LinkedHashSet<>(task.evidenceSpanIds())));
				continue;
			}
			var citations = result.extractionTaskCitations().getOrDefault(task.taskId(), Set.of());
			if (citations.isEmpty()) throw hold("TASK_EVIDENCE_EMPTY: the approved extraction has no citation for an adopted core task");
			tasks.add(new TaskMatchClient.Task(task.taskId(), taskText(task), new LinkedHashSet<>(citations),
				TaskMatchClient.EvidenceSource.EXTRACTION_CITATION));
		}
		// §10 봉투 대조: 9.6에 보내는 과업·과업별 허용 근거(채택 013)는 101에 고정한 봉투와 같아야 한다. 다르면 다른 입력으로 보내는 것이라 송신 전에 보류한다.
		// 대체 경로(1단계 추출 인용)는 봉투의 근거가 비어 있는 것이 정상이라 과업 집합만 대조한다
		var fixedTasks = envelopeTasks.apply(draft.analysisId());
		if (fixedTasks.isPresent()) {
			Map<String, List<String>> sending = new LinkedHashMap<>();
			for (var task : fixed.tasks()) sending.put(task.taskId().toString(), task.evidenceSpanIds().stream().map(UUID::toString).sorted().toList());
			boolean same = fallback ? fixedTasks.get().keySet().equals(sending.keySet()) : fixedTasks.get().equals(sending);
			if (!same) throw hold("TASK_EVIDENCE_ENVELOPE_MISMATCH: task-match tasks or evidence differ from the fixed input envelope");
		}
		// 가중치가 없는 과업은 임의 비중 없이 보류하고, 중복·정책 불일치 검증은 기존 고정 입력 검증(Input.fromFixed)을 그대로 쓴다
		var weighted = fixed.weights().stream().filter(w -> w.weight() != null).map(NoticeFixedInputSource.TaskWeight::taskId)
			.collect(Collectors.toSet());
		if (fixed.tasks().stream().anyMatch(t -> !weighted.contains(t.taskId()))) throw hold("WEIGHTS_NOT_READY: a core task has no fixed weight");

		var performance = profiles.findPerformanceSnapshot(request.companyId(), request.dataBasis(), request.profileRevisionId())
			.orElseThrow(() -> hold("PERFORMANCE_NOT_AVAILABLE: the fixed performance snapshot is not readable"));
		List<TaskMatchClient.Project> projects = performance.records().stream()
			.map(r -> new TaskMatchClient.Project(r.recordId(), r.title(), projectDescription(r), r.sourceType(), new LinkedHashSet<>(r.evidenceIds())))
			.toList();
		boolean comparisonCompleted = !performance.sourceCoverage().isEmpty()
			&& performance.sourceCoverage().stream().allMatch(c -> c.state() == SourceCoverage.CollectionState.SUCCEEDED
				|| c.state() == SourceCoverage.CollectionState.NOT_APPLICABLE);

		var fullRequest = new TaskMatchClient.Request(request.companyId(), request.dataBasis(), request.profileRevisionId(),
			request.profileVersion(), request.noticeVersionId(), tasks, projects, comparisonCompleted,
			fallback && !tasks.isEmpty() ? TaskMatchClient.FALLBACK_ADOPTION_HAS_NO_013 : null);
		// 9.6 요청 크기 처리 v1: 예산을 넘으면 설명 축약 → 실적 수 제한 → 보류(TaskMatchInputBudget). 줄였으면 회사 비교 미완료로 보낸다
		var fitted = TaskMatchInputBudget.fit(fullRequest, performance.records());
		if (fitted.reduced()) LOG.info("9.6 input reduced for analysis {}: {}", draft.analysisId(), fitted.summary());
		var matchRequest = fitted.request();
		return TaskFitAssessmentStage.Input.fromFixed(matchRequest, fixed, eligibility, filters, fixed.dates().eligibilityDeadline(),
			rules.require(claim.rulesVersion())).withInputLimit(fitted.reduced()
				? new TaskFitAssessmentStage.InputLimit(TaskMatchInputBudget.RULE_VERSION, fitted.totalProjects(), fitted.sentProjects(), fitted.shortenedProjects())
				: null);
	}

	/** 112 정형 제한 결과(업종·지역·제재)를 결과 저장 TX에서 남긴다. 9.6 입력과 같은 고정 값으로 다시 판정한다. */
	@Override
	public void persistFilters(Claim claim, Draft draft) {
		var request = loader.load(claim, draft);
		var fixed = fixedInputs.fixedInput(request.noticeVersionId(), request.bundleId(), request.pointerSeq())
			.orElseThrow(() -> hold("ADOPTION_NOT_AVAILABLE: the fixed adoption bundle is no longer readable"));
		filterResults.save(draft.analysisId(), filterRows(request, fixed));
	}

	private List<StructuredFilterResults.Row> filterRows(ThreeStageAssessmentService.Request request, NoticeFixedInputSource.FixedInput fixed) {
		var referenceDate = StructuredEligibilityService.referenceDate(fixed.dates());
		var profile = profiles.findProfile(request.companyId(), request.dataBasis(), request.profileRevisionId())
			.orElseThrow(() -> hold("PROFILE_NOT_AVAILABLE: the fixed company profile is not readable"));
		return StructuredFilterResults.rows(structured.assess(request.noticeVersionId(), profile, referenceDate));
	}

	/** 실적 설명에 붙이는 이름표. 이름만 두면 9.6이 수행 내용으로 읽을 수 있다. */
	static final String AGENCY_LABEL = "발주기관: ";
	/** 연구 과제(NTIS)의 기관은 발주기관이 아니라 전문기관(없으면 관리기관·부처)이다(BE1). */
	static final String RND_AGENCY_LABEL = "전문기관: ";

	/** 잘린 원천 값 표시(BE1 : NTIS 원천은 약 200자에서 잘리고 끝 "..."를 떼어 잘림 여부를 따로 준다). */
	static final String TRUNCATED_MARK = " (일부)";

	/**
	 * 실적 설명(9.6 `project.description`): 수행 내용 칸이 없어 기관과 연구 정보를 이름표와 함께 줄로 잇는다.
	 * <ul>
	 *   <li>기관: 조달·회원 실적은 `발주기관: `, NTIS 연구 과제는 기관을 고른 원천 칸으로 `전문기관: `·`관리기관: `·`부처: `
	 *       (원천 칸을 모르면 `전문기관: `)</li>
	 *   <li>NTIS 연구 정보: `연구 목표: `·`연구 내용: `(원천에서 잘렸으면 끝에 " (일부)"), `키워드: `(쉼표로 잇기)</li>
	 * </ul>
	 * 빈 줄은 넣지 않고, 아무 값도 없으면 null. 같은 실적이면 같은 글이 나온다(9.6 요청 해시가 흔들리지 않게 고정 순서).
	 */
	static String projectDescription(a509.sai42.company.api.PerformanceRecord record) {
		return projectDescription(record, Integer.MAX_VALUE);
	}

	/**
	 * 연구 목표·내용을 각각 {@code researchChars}자(코드 포인트)까지만 싣는다(9.6 요청 크기 처리 v1). 더 길면 잘라 " (일부)"를 붙인다.
	 * 원천에서 이미 잘린 값도 " (일부)"는 한 번만 붙는다. 기관·키워드는 줄이지 않는다.
	 */
	static String projectDescription(a509.sai42.company.api.PerformanceRecord record, int researchChars) {
		java.util.List<String> lines = new java.util.ArrayList<>();
		if (record.agencyName() != null && !record.agencyName().isBlank()) lines.add(agencyLabel(record) + record.agencyName().strip());
		var research = record.research();
		if (research != null) {
			line(lines, "연구 목표: ", research.goal(), research.goalTruncated(), researchChars);
			line(lines, "연구 내용: ", research.summary(), research.summaryTruncated(), researchChars);
			var keywords = research.keywords().stream().filter(k -> k != null && !k.isBlank()).map(String::strip).toList();
			if (!keywords.isEmpty()) lines.add("키워드: " + String.join(", ", keywords));
		}
		return lines.isEmpty() ? null : String.join("\n", lines);
	}

	static String agencyLabel(a509.sai42.company.api.PerformanceRecord record) {
		if (record.type() != a509.sai42.company.api.PerformanceRecord.PerformanceType.RND_PROJECT) return AGENCY_LABEL;
		if (record.agencyKind() == null) return RND_AGENCY_LABEL;
		return switch (record.agencyKind()) {
			case ORDER_AGENCY -> RND_AGENCY_LABEL;
			case MANAGING_AGENCY -> "관리기관: ";
			case MINISTRY -> "부처: ";
		};
	}

	private static void line(java.util.List<String> lines, String label, String value, boolean truncated, int maxChars) {
		if (value == null || value.isBlank()) return;
		String text = value.strip();
		if (text.codePointCount(0, text.length()) > maxChars) {
			text = text.substring(0, text.offsetByCodePoints(0, maxChars)).strip();
			truncated = true;
		}
		lines.add(label + text + (truncated ? TRUNCATED_MARK : ""));
	}

	/** 과업 문장: 목적·기술·산출물·범위 중 있는 것을 줄바꿈으로 잇는다(고정 순서). */
	static String taskText(NoticeFixedInputSource.CoreTask task) {
		return Stream.of(task.purpose(), task.technology(), task.deliverables(), task.scope())
			.filter(v -> v != null && !v.isBlank()).map(String::strip).collect(Collectors.joining("\n"));
	}

	private static AssessmentFailure hold(String message) {
		return new AssessmentFailure(AssessmentFailure.Stage.PLAN, AssessmentFailure.Kind.PLAN_NOT_READY, message);
	}
}

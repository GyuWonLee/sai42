package a509.sai42.analysis.worker;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.function.ToIntFunction;

import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.taskfit.integration.TaskMatchClient;
import a509.sai42.analysis.taskfit.integration.TaskMatchWire;
import a509.sai42.company.api.PerformanceRecord;
import tools.jackson.databind.json.JsonMapper;

/**
 * 9.6 요청 크기 처리 v1(11-12 BE3 확정안, 7단계 개방 전 필수). 요청 1,000,000바이트 한도를 넘지 않게 결정적으로 줄인다.
 * <ol>
 *   <li><b>예산:</b> 한도의 90%({@link #BUDGET_BYTES}). BE3 추정치(고정 입력 JSON을 문자열로 한 번 더 감싼 UTF-8 길이)는 프롬프트 고정부를
 *       모르므로 10%를 여유로 둔다. 최종 판정은 AI가 준비한 실제 송신 바이트({@code wireBody})로 원장 등록 전에 한다
 *       ({@code LedgerTaskMatchClient}).</li>
 *   <li><b>설명 축약:</b> 예산을 넘을 때만, 모든 실적에 똑같이 연구 목표·내용을 각각 {@link #RESEARCH_CHARS}자로 자르고 " (일부)"를 붙인다.
 *       제목·기관 이름표·키워드는 그대로 둔다.</li>
 *   <li><b>실적 수 제한:</b> 그래도 넘으면 완료일(없으면 시작·계약일) 최신 순, 같으면 recordId 순으로 앞에서부터 예산 안에 드는 만큼만 보낸다.
 *       품질 근거가 있는 규칙은 아니다(운영 관찰 뒤 재검토). 날짜가 없는 실적은 뒤로 간다.</li>
 *   <li><b>보류:</b> 실적 0건으로도 넘으면 유료 호출 없이 {@code TASK_MATCH_INPUT_OVER_LIMIT}로 보류한다.</li>
 * </ol>
 * 축약이나 제외가 하나라도 있으면 {@code companyComparisonCompleted=false}(AI 권고: 설명만 줄여도 false)로 보낸다. AI 요청에 새 칸은 넣지 않는다.
 * 같은 입력이면 같은 결과다. 줄인 입력은 요청 지문이 달라져 이전 보관 응답을 재사용하지 않는다.
 */
public final class TaskMatchInputBudget {

	/** 규칙 버전. 값을 바꾸면 올린다(줄인 결과가 바뀌면 요청 지문도 바뀐다). */
	public static final String RULE_VERSION = "task-match-input-budget-v1";
	public static final int REQUEST_LIMIT_BYTES = 1_000_000;
	public static final int BUDGET_BYTES = 900_000;
	public static final int RESEARCH_CHARS = 80;

	/**
	 * @param request    보낼 요청
	 * @param totalProjects 고정 스냅숏의 전체 실적 수
	 * @param sentProjects  보낸 실적 수
	 * @param shortenedProjects 설명을 줄인 실적 수(보낸 것 중)
	 */
	public record Fitted(TaskMatchClient.Request request, int totalProjects, int sentProjects, int shortenedProjects) {
		public boolean reduced() {
			return sentProjects < totalProjects || shortenedProjects > 0;
		}

		/** 운영 확인용 요약(로그·보류 사유). */
		public String summary() {
			return RULE_VERSION + " total=" + totalProjects + " sent=" + sentProjects + " shortened=" + shortenedProjects;
		}
	}

	private static final JsonMapper JSON = new JsonMapper();
	private static final TaskMatchWire WIRE = new TaskMatchWire(JSON);

	/** BE3 추정 크기: 준비 요청의 고정 입력을 문자열로 한 번 더 감싼(모델 요청 안에 실리는 모양) UTF-8 바이트. */
	public static int estimatedBytes(TaskMatchClient.Request request) {
		var fixedInput = WIRE.prepareRequest("budget", "budget", request).get("fixedInput");
		String nested = JSON.writeValueAsString(JSON.writeValueAsString(fixedInput));
		return nested.getBytes(StandardCharsets.UTF_8).length;
	}

	public static Fitted fit(TaskMatchClient.Request base, List<PerformanceRecord> records) {
		return fit(base, records, TaskMatchInputBudget::estimatedBytes, BUDGET_BYTES);
	}

	/** 시험용: 크기 함수·예산을 바꿔 부른다. {@code base.projects()}는 {@code records}와 같은 순서로 만든 것이어야 한다. */
	static Fitted fit(TaskMatchClient.Request base, List<PerformanceRecord> records, ToIntFunction<TaskMatchClient.Request> size, int budget) {
		Objects.requireNonNull(base);
		if (base.projects().size() != records.size()) throw new IllegalArgumentException("projects and records differ");
		int total = records.size();
		if (size.applyAsInt(base) <= budget) return new Fitted(base, total, total, 0);

		// ① 설명 축약(모든 실적에 같은 규칙)
		List<TaskMatchClient.Project> shortened = new ArrayList<>();
		for (var record : records) shortened.add(project(record, OperationalTaskFitInputs.projectDescription(record, RESEARCH_CHARS)));
		var shortRequest = with(base, shortened);
		if (size.applyAsInt(shortRequest) <= budget) return new Fitted(shortRequest, total, total, countShortened(records));

		// ② 실적 수 제한: 최신 순으로 앞에서부터
		List<PerformanceRecord> ordered = new ArrayList<>(records);
		ordered.sort(LATEST_FIRST);
		int low = 0, high = ordered.size() - 1, best = -1; // 예산 안에 드는 가장 큰 앞부분 길이 - 1
		while (low <= high) {
			int mid = (low + high) >>> 1;
			if (size.applyAsInt(with(base, prefix(ordered, mid + 1))) <= budget) { best = mid; low = mid + 1; }
			else high = mid - 1;
		}
		var empty = with(base, List.of());
		if (best < 0 && size.applyAsInt(empty) > budget)
			throw overLimit("tasks exceed the request budget even without projects (" + RULE_VERSION + ")");
		var kept = ordered.subList(0, best + 1);
		return new Fitted(with(base, prefix(ordered, best + 1)), total, kept.size(), countShortened(kept));
	}

	/** 실제 완료일 → 계약 종료일 → 시작·계약일 중 먼저 있는 날짜의 최신 순, 날짜 없는 실적은 뒤, 같으면 recordId 순. */
	static final Comparator<PerformanceRecord> LATEST_FIRST = Comparator
		.comparing(TaskMatchInputBudget::recency, Comparator.nullsLast(Comparator.reverseOrder()))
		.thenComparing(PerformanceRecord::recordId);

	/**
	 * 정렬 기준일: {@code completedDate}(실제 완료일, 완료 상태일 때만 있고 계약기간으로 채우지 않음)를 먼저 보고,
	 * 없으면 {@code endDate}(계약·과제 종료일), 그것도 없으면 {@code startDate}.
	 */
	static LocalDate recency(PerformanceRecord record) {
		if (record.completedDate() != null) return record.completedDate();
		return record.endDate() != null ? record.endDate() : record.startDate();
	}

	private static List<TaskMatchClient.Project> prefix(List<PerformanceRecord> ordered, int count) {
		List<TaskMatchClient.Project> projects = new ArrayList<>();
		for (var record : ordered.subList(0, count))
			projects.add(project(record, OperationalTaskFitInputs.projectDescription(record, RESEARCH_CHARS)));
		return projects;
	}

	static TaskMatchClient.Project project(PerformanceRecord record, String description) {
		return new TaskMatchClient.Project(record.recordId(), record.title(), description, record.sourceType(), new LinkedHashSet<>(record.evidenceIds()));
	}

	private static int countShortened(List<PerformanceRecord> records) {
		int count = 0;
		for (var record : records) {
			var research = record.research();
			if (research != null && (longer(research.goal()) || longer(research.summary()))) count++;
		}
		return count;
	}

	private static boolean longer(String value) {
		if (value == null) return false;
		String text = value.strip();
		return text.codePointCount(0, text.length()) > RESEARCH_CHARS;
	}

	/** 줄인 요청은 회사 비교 미완료(근거 없음 판정 불가)로 보낸다. */
	private static TaskMatchClient.Request with(TaskMatchClient.Request base, List<TaskMatchClient.Project> projects) {
		return new TaskMatchClient.Request(base.companyId(), base.dataBasis(), base.profileRevisionId(), base.companyProfileVersion(),
			base.noticeVersionId(), base.tasks(), projects, false, base.evidenceFallbackReason());
	}

	static AssessmentFailure overLimit(String detail) {
		return new AssessmentFailure(AssessmentFailure.Stage.TASK_MATCH, AssessmentFailure.Kind.PLAN_NOT_READY,
			"TASK_MATCH_INPUT_OVER_LIMIT: " + detail);
	}
}

package a509.sai42.analysis.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.taskfit.integration.TaskMatchClient;
import a509.sai42.analysis.taskfit.integration.TaskMatchWire;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.company.api.PerformanceRecord;
import tools.jackson.databind.json.JsonMapper;

/**
 * 9.6 요청 크기 처리 v1({@link TaskMatchInputBudget}): 예산 안이면 그대로, 넘으면 설명 축약 → 최신 순 실적 제한 → 보류.
 * 줄였으면 회사 비교 미완료로 보내고, 같은 입력이면 같은 결과이며, 줄인 요청은 요청 지문이 달라진다.
 */
class TaskMatchInputBudgetTest {

	static final JsonMapper JSON = new JsonMapper();
	static final TaskMatchWire WIRE = new TaskMatchWire(JSON);

	static String hangul(int length) {
		String base = "공공 데이터 수집과 의미 기반 검색 엔진을 개발하고 검색 품질 평가 체계를 구축하여 행정 서비스에 적용하는 연구";
		StringBuilder b = new StringBuilder();
		while (b.length() < length) b.append(base).append(' ');
		return b.substring(0, length);
	}

	static PerformanceRecord ntis(UUID id, LocalDate end, int researchLength) {
		List<String> words = new ArrayList<>();
		for (int i = 0; i < 20; i++) words.add("의미검색" + i);
		var research = new PerformanceRecord.ResearchDetails(hangul(researchLength), true, hangul(researchLength), true, words);
		return new PerformanceRecord(id, PerformanceRecord.PerformanceType.RND_PROJECT, hangul(200), "정보통신기획평가원",
			null, null, null, end, "NTIS_PROJECT", "PUBLIC_SOURCE_CONFIRMED", null, null, PerformanceRecord.AmountScope.UNKNOWN,
			PerformanceRecord.AmountBasis.NONE, null, null, List.of(), null, null, null, null, null, null, null, research,
			PerformanceRecord.AgencyKind.ORDER_AGENCY);
	}

	static PerformanceRecord ntis(LocalDate end) {
		return ntis(UUID.randomUUID(), end, 200);
	}

	static TaskMatchClient.Request request(List<PerformanceRecord> records, boolean completed) {
		var task = new TaskMatchClient.Task(UUID.fromString("00000000-0000-4000-8000-000000000001"), "1. 과업 내용\n가. 의미 기반 검색 기능 구축",
			Set.of(UUID.fromString("00000000-0000-4000-8000-000000000002")));
		var projects = records.stream().map(r -> TaskMatchInputBudget.project(r, OperationalTaskFitInputs.projectDescription(r))).toList();
		return new TaskMatchClient.Request(UUID.fromString("00000000-0000-4000-8000-000000000003"), DataBasis.COMPANY_SHARED,
			UUID.fromString("00000000-0000-4000-8000-000000000004"), 3, UUID.fromString("00000000-0000-4000-8000-000000000005"),
			List.of(task), projects, completed, null);
	}

	static List<PerformanceRecord> records(int n) {
		List<PerformanceRecord> list = new ArrayList<>();
		for (int i = 0; i < n; i++) list.add(ntis(LocalDate.of(2020, 1, 1).plusDays(i)));
		return list;
	}

	@Test
	@DisplayName("예산 안이면 그대로 보낸다(회사 비교 완료 유지)")
	void 예산_안이면_그대로() {
		var records = records(10);
		var base = request(records, true);
		var fitted = TaskMatchInputBudget.fit(base, records);
		assertThat(fitted.reduced()).isFalse();
		assertThat(fitted.request()).isEqualTo(base);
		assertThat(fitted.request().companyComparisonCompleted()).isTrue();
	}

	@Test
	@DisplayName("설명 축약으로 들어가면 실적은 모두 보내고, 연구 목표·내용만 80자로 줄이며 회사 비교 미완료로 보낸다")
	void 설명_축약() {
		var records = records(10);
		var base = request(records, true);
		int full = TaskMatchInputBudget.estimatedBytes(base);
		var shortOnly = TaskMatchInputBudget.fit(base, records, TaskMatchInputBudget::estimatedBytes, full - 1);
		assertThat(shortOnly.sentProjects()).isEqualTo(10);
		assertThat(shortOnly.shortenedProjects()).isEqualTo(10);
		assertThat(shortOnly.request().companyComparisonCompleted()).isFalse();
		var description = shortOnly.request().projects().getFirst().description();
		assertThat(description).contains("연구 목표: " + hangul(80).strip() + " (일부)").contains("키워드: 의미검색0").contains("전문기관: ");
		assertThat(description).doesNotContain(hangul(81));
	}

	@Test
	@DisplayName("그래도 넘으면 완료일 최신 순으로 앞에서부터 예산 안에 드는 만큼만 보낸다(같으면 ID 순, 날짜 없는 실적은 뒤)")
	void 실적_수_제한은_최신_순() {
		var noDate = ntis(UUID.fromString("00000000-0000-4000-8000-0000000000aa"), null, 200);
		var old = ntis(UUID.fromString("00000000-0000-4000-8000-0000000000bb"), LocalDate.of(2019, 1, 1), 200);
		var newA = ntis(UUID.fromString("00000000-0000-4000-8000-0000000000cc"), LocalDate.of(2025, 6, 1), 200);
		var newB = ntis(UUID.fromString("00000000-0000-4000-8000-0000000000cd"), LocalDate.of(2025, 6, 1), 200);
		var records = List.of(noDate, old, newB, newA);
		var base = request(records, true);
		// 크기 함수: 실적 2건까지만 예산 안
		var fitted = TaskMatchInputBudget.fit(base, records, r -> r.projects().size() <= 2 ? 0 : Integer.MAX_VALUE, 0);
		assertThat(fitted.sentProjects()).isEqualTo(2);
		assertThat(fitted.totalProjects()).isEqualTo(4);
		assertThat(fitted.request().projects().stream().map(TaskMatchClient.Project::id).toList())
			.containsExactly(newA.recordId(), newB.recordId());
		assertThat(fitted.request().companyComparisonCompleted()).isFalse();
		assertThat(TaskMatchInputBudget.LATEST_FIRST.compare(old, noDate)).as("날짜 없는 실적은 뒤").isNegative();
	}

	/** 회원 입력 실적: 계약기간(start·end)과 실제 완료일(completedDate, COMPLETED일 때만)이 따로다. */
	static PerformanceRecord member(String id, LocalDate start, LocalDate end, LocalDate completed) {
		return new PerformanceRecord(UUID.fromString(id), PerformanceRecord.PerformanceType.PROCUREMENT_CONTRACT, "회원 입력 실적", "조달청",
			null, null, start, end, "USER_SUPPLEMENT", "MEMBER_CONFIRMED", null, null, PerformanceRecord.AmountScope.UNKNOWN,
			PerformanceRecord.AmountBasis.NONE, null, null, List.of(), null, null, null, null, null,
			completed == null ? null : PerformanceRecord.CompletionStatus.COMPLETED, completed, null, null);
	}

	@Test
	@DisplayName("최신 순 기준일은 실제 완료일 → 계약 종료일 → 시작일 순서로 본다(BE1 리뷰 11-13)")
	void 최신_순은_실제_완료일을_먼저_본다() {
		// 계약 종료일은 이르지만 실제 완료가 최근인 실적이, 완료일 없이 계약 종료일만 더 늦은 실적보다 앞선다
		var completedLate = member("00000000-0000-4000-8000-0000000000a1", LocalDate.of(2022, 1, 1), LocalDate.of(2023, 6, 30),
			LocalDate.of(2025, 9, 1));
		var endOnly = member("00000000-0000-4000-8000-0000000000a2", LocalDate.of(2023, 1, 1), LocalDate.of(2025, 3, 31), null);
		var startOnly = member("00000000-0000-4000-8000-0000000000a3", LocalDate.of(2025, 5, 1), null, null);
		var none = member("00000000-0000-4000-8000-0000000000a4", null, null, null);
		assertThat(TaskMatchInputBudget.recency(completedLate)).isEqualTo(LocalDate.of(2025, 9, 1));
		assertThat(TaskMatchInputBudget.recency(endOnly)).isEqualTo(LocalDate.of(2025, 3, 31));
		assertThat(TaskMatchInputBudget.recency(startOnly)).isEqualTo(LocalDate.of(2025, 5, 1));
		var ordered = new ArrayList<>(List.of(none, endOnly, startOnly, completedLate));
		ordered.sort(TaskMatchInputBudget.LATEST_FIRST);
		assertThat(ordered).containsExactly(completedLate, startOnly, endOnly, none);
		// 실적 수 제한에서도 같은 순서로 남긴다
		var records = List.of(none, endOnly, startOnly, completedLate);
		var fitted = TaskMatchInputBudget.fit(request(records, true), records, r -> r.projects().size() <= 2 ? 0 : Integer.MAX_VALUE, 0);
		assertThat(fitted.request().projects().stream().map(TaskMatchClient.Project::id).toList())
			.containsExactly(completedLate.recordId(), startOnly.recordId());
	}

	@Test
	@DisplayName("실적 0건으로도 넘으면 유료 호출 없이 TASK_MATCH_INPUT_OVER_LIMIT로 보류한다")
	void 과업만으로_넘으면_보류() {
		var records = records(3);
		assertThatThrownBy(() -> TaskMatchInputBudget.fit(request(records, true), records, r -> Integer.MAX_VALUE, 10))
			.isInstanceOfSatisfying(AssessmentFailure.class, f -> {
				assertThat(f.kind()).isEqualTo(AssessmentFailure.Kind.PLAN_NOT_READY);
				assertThat(f.getMessage()).contains("TASK_MATCH_INPUT_OVER_LIMIT");
			});
	}

	@Test
	@DisplayName("같은 입력이면 같은 결과이고, 줄인 요청은 원래 요청과 준비 요청 지문이 다르다(이전 보관 응답 재사용 금지)")
	void 결정적이고_지문이_바뀐다() {
		var records = records(30);
		var base = request(records, true);
		int budget = TaskMatchInputBudget.estimatedBytes(base) / 2;
		var first = TaskMatchInputBudget.fit(base, records, TaskMatchInputBudget::estimatedBytes, budget);
		var second = TaskMatchInputBudget.fit(base, new ArrayList<>(records), TaskMatchInputBudget::estimatedBytes, budget);
		assertThat(first).isEqualTo(second);
		assertThat(first.reduced()).isTrue();
		String original = JSON.writeValueAsString(WIRE.prepareRequest("r", "m", base).get("fixedInput"));
		String reduced = JSON.writeValueAsString(WIRE.prepareRequest("r", "m", first.request()).get("fixedInput"));
		assertThat(reduced).isNotEqualTo(original);
		assertThat(TaskMatchInputBudget.estimatedBytes(first.request())).isLessThanOrEqualTo(budget);
	}

	@Test
	@DisplayName("실측: NTIS 최악 500건(입력 상한)은 원래 한도를 넘지만, 처리 뒤 BE3 추정·준비 요청 모두 1,000,000바이트 안이다")
	void 최악_500건_실측() {
		List<PerformanceRecord> records = new ArrayList<>();
		for (int i = 0; i < 500; i++) records.add(ntis(LocalDate.of(2015, 1, 1).plusDays(i)));
		var base = request(records, true);
		int before = TaskMatchInputBudget.estimatedBytes(base);
		var fitted = TaskMatchInputBudget.fit(base, records);
		int after = TaskMatchInputBudget.estimatedBytes(fitted.request());
		int prepare = JSON.writeValueAsString(WIRE.prepareRequest("size", "gpt-6.1-sol", fitted.request())).getBytes(StandardCharsets.UTF_8).length;
		System.out.println("[9.6 요청 크기 처리] 최악 500건: 처리 전 추정 " + before + " B → 처리 후 " + after + " B, prepare " + prepare + " B, "
			+ fitted.summary());
		assertThat(before).isGreaterThan(TaskMatchInputBudget.REQUEST_LIMIT_BYTES);
		assertThat(after).isLessThanOrEqualTo(TaskMatchInputBudget.BUDGET_BYTES);
		assertThat(prepare).isLessThan(TaskMatchInputBudget.REQUEST_LIMIT_BYTES);
		assertThat(fitted.request().companyComparisonCompleted()).isFalse();
	}
}

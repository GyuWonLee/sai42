package a509.sai42.analysis.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import a509.sai42.analysis.result.ResultSummaryJsonFactory;
import a509.sai42.analysis.taskfit.TaskFitAssessmentStage;
import tools.jackson.databind.json.JsonMapper;

/** 8.2 taskFitCoverage.inputLimit: 101 task_match_input을 "설명 일부 축약"·"일부 실적 제외"로 구분해 정해진 문구로 안내한다. */
class AnalysisInputLimitNoticeTest {

	final AnalysisResponseAssembler assembler = new AnalysisResponseAssembler(new JsonMapper());
	static final Map<String, Object> SORTING = Map.of("task_fit_score", 0.5, "eligibility_confirmation_ratio", 1,
		"effective_deadline_at", "2026-12-01T00:00:00Z");

	static String summary(TaskFitAssessmentStage.InputLimit limit) {
		return new ResultSummaryJsonFactory().create(List.of(), List.of(), List.of(), SORTING, false, false, Map.of(), limit);
	}

	@Test void 줄이지_않았으면_안내가_없다() {
		assertThat(assembler.inputLimit(summary(null))).isNull();
		assertThat(assembler.inputLimit(null)).isNull();
	}

	@Test void 설명만_줄였으면_DESCRIPTION_SHORTENED() {
		var notice = assembler.inputLimit(summary(new TaskFitAssessmentStage.InputLimit("task-match-input-budget-v1", 500, 500, 480)));
		assertThat(notice).containsEntry("type", "DESCRIPTION_SHORTENED").containsEntry("totalProjectCount", 500)
			.containsEntry("sentProjectCount", 500).containsEntry("shortenedProjectCount", 480);
		assertThat((String) notice.get("message")).contains("설명 일부");
	}

	@Test void 실적을_뺐으면_PROJECTS_EXCLUDED() {
		var notice = assembler.inputLimit(summary(new TaskFitAssessmentStage.InputLimit("task-match-input-budget-v1", 600, 410, 410)));
		assertThat(notice).containsEntry("type", "PROJECTS_EXCLUDED").containsEntry("sentProjectCount", 410);
		assertThat((String) notice.get("message")).contains("410건").contains("600건");
	}
}

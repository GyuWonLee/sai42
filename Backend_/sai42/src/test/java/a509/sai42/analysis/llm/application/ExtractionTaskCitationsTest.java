package a509.sai42.analysis.llm.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource.CitationSpan;
import a509.sai42.analysis.llm.api.ClassificationInput;

/** 9.6 근거 대체(ADOPTION_HAS_NO_013)에 쓰는 과업별 승인 추출 인용. */
class ExtractionTaskCitationsTest {

	@Test
	void 후보의_고정_ID별로_승인_009_span을_모으고_인용_없는_후보는_넣지_않는다() {
		UUID task = UUID.randomUUID(), rule = UUID.randomUUID(), doc = UUID.randomUUID();
		UUID s1 = UUID.randomUUID(), s2 = UUID.randomUUID(), s3 = UUID.randomUUID();
		var approved = new NoticeExtractionApproval.Approved("c".repeat(64), mock(ClassificationInput.class),
			Map.of("task-1", task, "task-2", task, "rule-1", rule, "empty", UUID.randomUUID()), Map.of(), Map.of(), null, null,
			Map.of("task-1", List.of(new CitationSpan(doc, 1, "p1", s1, 0), new CitationSpan(doc, 1, "p1", s2, 1)),
				"task-2", List.of(new CitationSpan(doc, 2, "p2", s2, 0)), "rule-1", List.of(new CitationSpan(doc, 3, "p3", s3, 0))));
		var citations = ThreeStageAssessmentService.citationsByFixedId(approved);
		assertThat(citations).containsOnlyKeys(task, rule);
		assertThat(citations.get(task)).as("같은 과업의 여러 후보는 합치고 중복은 한 번").containsExactlyInAnyOrder(s1, s2);
		assertThat(citations.get(rule)).containsExactly(s3);
		assertThat(new ThreeStageAssessmentService.Result(ThreeStageAssessmentService.Status.REVIEW_REQUIRED, "x", null, false, null)
			.extractionTaskCitations()).as("승인 전에는 빈 지도").isEmpty();
	}
}

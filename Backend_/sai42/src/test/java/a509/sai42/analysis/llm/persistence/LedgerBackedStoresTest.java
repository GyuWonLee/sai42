package a509.sai42.analysis.llm.persistence;

import static a509.sai42.analysis.llm.AssessmentFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcOperations;

import tools.jackson.databind.json.JsonMapper;

import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.llm.api.CanonicalHashing;
import a509.sai42.analysis.llm.application.ClassificationResponseValidator;
import a509.sai42.analysis.llm.application.ScoringPlanFactory;

/** 운영 저장소(11-11): 채점 계획은 분석마다 그 실행 구성으로 원장에 등록하고, 추출 저장소는 원장 밖 경로를 막고, 산출물은 원장 참조만, 실행 기록은 로그만. */
class LedgerBackedStoresTest {

	@Test
	void 채점_계획은_분석마다_받은_실행_구성으로_원장에_등록한다() {
		var jdbc = mock(JdbcOperations.class);
		when(jdbc.queryForObject(anyString(), eq(UUID.class), any(), any(), any(), any(), any())).thenReturn(UUID.randomUUID());
		var plans = new ManifestScopedScoringPlans(jdbc, new JsonMapper());
		var input = seed();
		var response = new a509.sai42.analysis.llm.application.ClassificationResponseParser()
			.parse(classificationAnswer(new JsonMapper().valueToTree(input), judgments()));
		var verdict = new ClassificationResponseValidator().validate(input, response, judgments());
		var plan = new ScoringPlanFactory(rubrics()).create(input, verdict, manifest(), a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED, judgments());
		plans.save(plan, manifest());
		String manifestText = CanonicalHashing.canonicalJson(manifest());
		verify(jdbc).queryForObject(eq("SELECT sp_be3_llm_register_plan(?, ?::jsonb, ?, ?::jsonb, ?)"), eq(UUID.class),
			eq(plan.analysisId()), any(), any(), eq(manifestText), eq(manifestText));
		// 실행 구성 없이 부르는 이전 메서드는 쓰지 않는다
		assertThatThrownBy(() -> plans.save(plan)).isInstanceOf(UnsupportedOperationException.class);
		assertThatThrownBy(() -> plans.findReusable(plan.analysisId(), plan.inputHash(), plan.manifestChecksum()))
			.isInstanceOf(UnsupportedOperationException.class);
		// 다른 실행 구성으로 만든 계획은 등록하지 않는다
		assertThatThrownBy(() -> plans.save(plan, manifest("other-model"))).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 추출_저장소는_원장_밖_경로를_막고_산출물은_원장_참조만_돌려준다() {
		var extractions = new LedgerOnlyExtractionRepository();
		assertThatThrownBy(() -> extractions.claim(UUID.randomUUID(), "a", "b")).hasMessageContaining("BE3 LLM ledger");
		assertThatThrownBy(() -> extractions.findValidated("a", "b")).hasMessageContaining("BE3 LLM ledger");
		UUID request = UUID.randomUUID();
		var ref = new LedgerArtifactRefs().store(new AssessmentArtifactStore.Artifact(UUID.randomUUID(), AssessmentFailure.Stage.SCORING, request,
			"a".repeat(64), null, "{}", "model", "prompt"));
		assertThat(ref.value()).isEqualTo("ledger:SCORING:" + request);
		new LoggedExecutionRecords().record(new AssessmentExecutionRepository.ExecutionRecord(UUID.randomUUID(), AssessmentFailure.Stage.SCORING,
			request, "a".repeat(64), null, AssessmentExecutionRepository.Status.VALIDATED, null, ref.value(), java.time.Instant.now()));
	}
}

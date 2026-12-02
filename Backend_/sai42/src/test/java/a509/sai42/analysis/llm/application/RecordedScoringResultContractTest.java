package a509.sai42.analysis.llm.application;

import static a509.sai42.analysis.llm.AssessmentFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import a509.sai42.analysis.llm.AssessmentFixtures.InMemoryArtifacts;
import a509.sai42.analysis.llm.AssessmentFixtures.InMemoryExecutions;
import a509.sai42.analysis.llm.AssessmentFixtures.InMemoryPlans;
import a509.sai42.analysis.llm.AssessmentFixtures.ScriptedGateway;
import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.llm.api.CanonicalHashing;

/**
 * 원장 경로(11-11) 계약: 평가 서비스가 원장에 남기는 채점 결과 JSON을 실제 원장 함수 {@code fn_be3_llm_scoring_valid}가
 * 같은 계획(원장에 등록되는 계획 JSON과 같은 직렬화) 기준으로 받아들이는지 PostgreSQL 16에서 확인한다.
 * 이 결과가 최종화 때 101 모델 출력으로 옮겨지므로, 모양이 어긋나면 채점 원장 검증 단계에서 막힌다.
 */
@Testcontainers
class RecordedScoringResultContractTest {

	@Container
	static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:16-alpine");

	static JdbcTemplate jdbc;

	@BeforeAll
	static void migrate() throws Exception {
		try (Connection c = DriverManager.getConnection(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword()); var s = c.createStatement()) {
			s.execute("CREATE ROLE sai42_app NOLOGIN");
		}
		Flyway.configure().dataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword()).locations("classpath:db/migration").load().migrate();
		jdbc = new JdbcTemplate(new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword()));
	}

	@Test
	void 원장에_남기는_채점_결과가_원장_함수의_계획_대조를_통과한다() {
		var gateway = new ScriptedGateway(judgments());
		var service = service(gateway, new InMemoryPlans(), new InMemoryExecutions(), new InMemoryArtifacts());
		var recorded = new LlmAssessmentServiceTest.FakeRecorded(gateway);
		var result = service.run(new LlmAssessmentService.Request(seed(), manifest(),
			a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED, judgments(), SCORING_REQUEST, null, recorded));
		String plan = CanonicalHashing.canonicalJson(result.plan());
		String scoring = recorded.recorded.get(AssessmentFailure.Stage.SCORING).result().toString();
		assertThat(jdbc.queryForObject("SELECT fn_be3_llm_scoring_valid(?::jsonb, ?::jsonb)", Boolean.class, plan, scoring)).isTrue();
		// 같은 결과라도 다른 계획 해시를 가리키면 원장 함수가 거절한다(대조가 실제로 일어나는지)
		String otherPlan = plan.replace(result.plan().planHash(), "0".repeat(64));
		assertThat(jdbc.queryForObject("SELECT fn_be3_llm_scoring_valid(?::jsonb, ?::jsonb)", Boolean.class, otherPlan, scoring)).isFalse();
	}

	/**
	 * 정성 비율 채점(scoring-qualitative-ratio-v1, 11-12): 비율 응답을 BE3가 배점 × 비율로 계산해 기존 항목 모양(점수 칸)으로 남기므로
	 * 원장 함수를 바꾸지 않고 통과한다. 평가 불가는 점수 null 그대로, 0%는 근거가 있는 0점이다.
	 */
	@Test
	void 정성_비율_채점_결과도_원장_함수의_계획_대조를_통과한다() {
		var gateway = new ScriptedGateway(judgments());
		java.util.Map<String, Integer> ratios = new java.util.HashMap<>();
		ratios.put(RATIO_A.toString(), 75);
		ratios.put(RATIO_C.toString(), 0);
		gateway.overrides.put(AssessmentFailure.Stage.SCORING, r -> ScriptedGateway.completion(r, ratioAnswer(data(r.userPrompt()), ratios), MODEL));
		var service = ratioService(gateway, new InMemoryPlans(), new InMemoryExecutions(), new InMemoryArtifacts());
		var recorded = new LlmAssessmentServiceTest.FakeRecorded(gateway);
		var seed = ratioSeed("QUALITATIVE");
		var result = service.run(new LlmAssessmentService.Request(seed, ratioManifest(),
			a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED, judgments(), SCORING_REQUEST, policy(seed), recorded));
		assertThat(result.qualitativeRatio()).isTrue();
		String plan = CanonicalHashing.canonicalJson(result.plan());
		var stored = recorded.recorded.get(AssessmentFailure.Stage.SCORING).result();
		assertThat(jdbc.queryForObject("SELECT fn_be3_llm_scoring_valid(?::jsonb, ?::jsonb)", Boolean.class, plan, stored.toString())).isTrue();
		java.util.Map<String, String> scores = new java.util.HashMap<>();
		stored.path("officialScores").forEach(s -> scores.put(s.path("itemRef").asString(), s.path("score").isNull() ? null : s.path("score").decimalValue().toPlainString()));
		assertThat(scores).containsEntry(RATIO_A.toString(), "15").containsEntry(RATIO_B.toString(), null).containsEntry(RATIO_C.toString(), "0");
		// 비율 칸을 원장 결과에 더하면 원장 함수가 닫힌 항목 모양으로 거절한다(그래서 비율은 보관 원문 응답에만 남긴다)
		var withRatio = stored.deepCopy();
		((tools.jackson.databind.node.ObjectNode) withRatio.path("officialScores").path(0)).put("ratioPercent", 75);
		assertThat(jdbc.queryForObject("SELECT fn_be3_llm_scoring_valid(?::jsonb, ?::jsonb)", Boolean.class, plan, withRatio.toString())).isFalse();
	}
}

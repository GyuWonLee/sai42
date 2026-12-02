package a509.sai42.analysis.llm.application;

import static a509.sai42.analysis.llm.AssessmentFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import a509.sai42.analysis.eligibility.JudgmentStatus;
import a509.sai42.analysis.llm.AssessmentFixtures.InMemoryArtifacts;
import a509.sai42.analysis.llm.AssessmentFixtures.InMemoryExecutions;
import a509.sai42.analysis.llm.AssessmentFixtures.InMemoryPlans;
import a509.sai42.analysis.llm.AssessmentFixtures.ScriptedGateway;
import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.llm.api.AssessmentFailure.Stage;
import a509.sai42.analysis.llm.api.ChatCompletionGateway;
import a509.sai42.analysis.llm.api.ClassificationInput;
import a509.sai42.analysis.llm.api.OfficialScoringPolicy;
import a509.sai42.analysis.llm.api.ScoringResponse.EvaluationStatus;
import a509.sai42.analysis.llm.config.AssessmentPromptRegistry;

/**
 * 정성 비율 채점 분기(AI 계약 scoring-qualitative-ratio-v1, 11-12)의 BE3 연결.
 * <ul>
 *   <li>분기 판정은 봉인된 전체 공식 잎을 본다(정성 + PRICE만이면 비율, PRICE 외 정량 잎이 하나라도 있으면 기존 점수 방식).</li>
 *   <li>비율 요청에는 정성 항목만 싣고, 응답의 비율로 BE3가 점수를 계산해 원장 결과(기존 항목 모양)로 남긴다.</li>
 *   <li>정성 대상이 없으면 모델을 부르지 않는다.</li>
 * </ul>
 */
class QualitativeRatioScoringTest {

	InMemoryPlans plans = new InMemoryPlans();
	InMemoryExecutions executions = new InMemoryExecutions();
	InMemoryArtifacts artifacts = new InMemoryArtifacts();
	ScriptedGateway gateway = new ScriptedGateway(judgments());
	LlmAssessmentService service = ratioService(gateway, plans, executions, artifacts);

	// ---- 분기 판정(전체 잎) ----

	static ClassificationInput.OfficialCriterion leaf(UUID id, UUID parent, String method, String points) {
		return new ClassificationInput.OfficialCriterion(id, parent, "항목 " + method, new BigDecimal(points), null, method, List.of());
	}

	static OfficialScoringPolicy policyOf(List<ClassificationInput.OfficialCriterion> official, Map<UUID, OfficialScoringPolicy.Kind> override) {
		var parents = new java.util.HashSet<UUID>();
		official.forEach(c -> { if (c.parentId() != null) parents.add(c.parentId()); });
		Map<UUID, OfficialScoringPolicy.Criterion> criteria = new HashMap<>();
		for (var c : official) {
			if (parents.contains(c.criterionId())) continue;
			var kind = override.getOrDefault(c.criterionId(), "QUANTITATIVE".equals(c.method()) || "PRICE".equals(c.method())
				? OfficialScoringPolicy.Kind.QUANTITATIVE : OfficialScoringPolicy.Kind.QUALITATIVE);
			criteria.put(c.criterionId(), new OfficialScoringPolicy.Criterion(kind, null));
		}
		return new OfficialScoringPolicy(criteria);
	}

	@Test
	@DisplayName("분기 판정: 정성+PRICE는 비율, PRICE만도 비율(대상 0개), 정량 잎이 하나라도 있으면 아니다. 상위 묶음은 보지 않는다")
	void 분기_판정은_전체_잎을_본다() {
		UUID a = UUID.randomUUID(), b = UUID.randomUUID(), p = UUID.randomUUID(), parent = UUID.randomUUID();
		var qualitativeAndPrice = List.of(leaf(a, null, "QUALITATIVE", "40"), leaf(p, null, "PRICE", "60"));
		assertThat(policyOf(qualitativeAndPrice, Map.of()).noNonPriceQuantitativeLeaves(qualitativeAndPrice)).isTrue();
		var priceOnly = List.of(leaf(p, null, "PRICE", "100"));
		assertThat(policyOf(priceOnly, Map.of()).noNonPriceQuantitativeLeaves(priceOnly)).isTrue();
		var mixed = List.of(leaf(a, null, "QUALITATIVE", "30"), leaf(b, null, "QUANTITATIVE", "10"), leaf(p, null, "PRICE", "60"));
		assertThat(policyOf(mixed, Map.of()).noNonPriceQuantitativeLeaves(mixed)).isFalse();
		// 상위 묶음의 방식은 잎이 아니라 보지 않는다(정량 묶음 아래 정성 잎뿐이면 비율)
		var grouped = List.of(leaf(parent, null, "QUANTITATIVE", "40"), leaf(a, parent, "QUALITATIVE", "40"), leaf(p, null, "PRICE", "60"));
		assertThat(policyOf(grouped, Map.of()).noNonPriceQuantitativeLeaves(grouped)).isTrue();
		// 방식 코드는 정성이어도 정책이 PRICE 아닌 잎을 정량으로 두면 아니다
		assertThat(policyOf(qualitativeAndPrice, Map.of(a, OfficialScoringPolicy.Kind.QUANTITATIVE)).noNonPriceQuantitativeLeaves(qualitativeAndPrice)).isFalse();
		// 정책이 잎을 다 덮지 않으면 고르지 않는다
		var partial = new OfficialScoringPolicy(Map.of(a, new OfficialScoringPolicy.Criterion(OfficialScoringPolicy.Kind.QUALITATIVE, null)));
		assertThat(partial.noNonPriceQuantitativeLeaves(qualitativeAndPrice)).isFalse();
		assertThat(partial.noNonPriceQuantitativeLeaves(List.of())).isFalse();
	}

	// ---- 서비스 연결 ----

	LlmAssessmentService.Request ratioRequest(ClassificationInput seed, Object recorded) {
		return new LlmAssessmentService.Request(seed, ratioManifest(), JudgmentStatus.SATISFIED, judgments(), SCORING_REQUEST, policy(seed),
			(a509.sai42.analysis.llm.api.RecordedChatCalls) recorded);
	}

	void answerRatios(Map<String, Integer> ratios) {
		gateway.overrides.put(Stage.SCORING, r -> ScriptedGateway.completion(r, ratioAnswer(data(r.userPrompt()), ratios), MODEL));
	}

	@Test
	@DisplayName("정성+PRICE 공고: 비율 프롬프트로 정성 항목만 보내고, 75%·평가 불가·0%를 15점·null·0점으로 계산해 원장 결과로 남긴다")
	void 정성_가격_공고는_비율_계약으로_채점한다() {
		var ratios = new HashMap<String, Integer>();
		ratios.put(RATIO_A.toString(), 75);
		ratios.put(RATIO_C.toString(), 0); // RATIO_B는 평가 불가
		answerRatios(ratios);
		var recorded = new LlmAssessmentServiceTest.FakeRecorded(gateway);

		var result = service.run(ratioRequest(ratioSeed("QUALITATIVE"), recorded));

		assertThat(result.outcome()).isEqualTo(AssessmentResult.Outcome.SCORED);
		assertThat(result.qualitativeRatio()).isTrue();
		ChatCompletionGateway.ChatRequest sent = gateway.calls.get(1);
		var prompt = new AssessmentPromptRegistry().require(QualitativeRatioContract.PROMPT_VERSION);
		assertThat(sent.systemPrompt()).isEqualTo(prompt.text());
		assertThat(sent.responseSchemaVersion()).isEqualTo(QualitativeRatioContract.RESPONSE_SCHEMA_VERSION);
		var data = data(sent.userPrompt());
		QualitativeRatioContract.validateRequest(data);
		assertThat(data.path("policy").asString()).isEqualTo("NO_NON_PRICE_QUANTITATIVE_LEAVES");
		assertThat(data.path("bonusItems").isEmpty()).isTrue();
		var refs = new TreeSet<String>();
		data.path("officialItems").forEach(i -> {
			refs.add(i.path("itemRef").asString());
			assertThat(i.path("method").asString()).isEqualTo("QUALITATIVE");
			assertThat(i.path("rubricId").asString()).isEqualTo("official-qualitative-ratio-v1");
			i.path("allowedEvidence").forEach(e -> assertThat(e.path("evidenceStatus").asString()).isEqualTo("USABLE"));
		});
		assertThat(refs).as("PRICE는 요청에 없다").containsExactlyInAnyOrder(RATIO_A.toString(), RATIO_B.toString(), RATIO_C.toString());

		var scores = result.scoring().officialScores();
		assertThat(scores.get(RATIO_A.toString()).score()).isEqualByComparingTo("15");
		assertThat(scores.get(RATIO_B.toString()).status()).isEqualTo(EvaluationStatus.NOT_EVALUABLE);
		assertThat(scores.get(RATIO_B.toString()).score()).isNull();
		assertThat(scores.get(RATIO_C.toString()).score()).isEqualByComparingTo("0");
		assertThat(scores.get(RATIO_PRICE.toString()).status()).as("가격은 서버 보류 경로").isEqualTo(EvaluationStatus.NOT_EVALUABLE);
		assertThat(result.scoring().summary().officialScore()).isEqualByComparingTo("15");
		assertThat(result.scoring().summary().officialEvaluated()).isEqualTo(2);

		// 원장 결과: 기존 항목 모양(itemRef·status·score·reason·evidence), 계획의 평가 가능 항목 순서, 비율 칸 없음
		var ledger = recorded.recorded.get(Stage.SCORING).result();
		assertThat(ledger.path("officialScores").size()).isEqualTo(3);
		ledger.path("officialScores").forEach(s -> assertThat(new TreeSet<>(s.propertyNames()))
			.containsExactly("evidence", "itemRef", "reason", "score", "status"));
		// 최종화 매퍼가 같은 분기로 다시 검증한다
		assertThat(new AssessmentResultMapper().map(result).official()).containsKeys(RATIO_A.toString(), RATIO_PRICE.toString());
	}

	@Test
	@DisplayName("배점 0.01 × 25%는 반올림 0.00점이어도 양수 비율이라 그 근거의 추천 이유를 거절하지 않는다")
	void 반올림_0점인_양수_비율_항목의_추천_이유는_유효하다() {
		var base = ratioSeed("QUALITATIVE");
		var official = new java.util.ArrayList<ClassificationInput.OfficialCriterion>();
		for (var c : base.officialCriteria())
			official.add(c.criterionId().equals(RATIO_A) || c.criterionId().equals(RATIO_PRICE) // 배점 합 100 유지
				? new ClassificationInput.OfficialCriterion(c.criterionId(), c.parentId(), c.title(),
					new BigDecimal(c.criterionId().equals(RATIO_A) ? "0.01" : "79.99"), c.unit(), c.method(), c.detail(), c.noticeEvidence())
				: c);
		var seed = new ClassificationInput(base.classificationRequestId(), base.analysisId(), base.inputHash(), base.companyId(), base.dataBasis(),
			base.applicationContext(), base.fixedVersions(), base.criteriaCatalogVersion(), base.classificationPolicyVersion(), base.promptVersion(),
			base.criteriaCatalog(), base.eligibilityRules(), official, base.tasks(), base.company(), base.allowedEvidence(), base.evidenceSelection(),
			base.inputCoverage());
		var ratios = new HashMap<String, Integer>();
		ratios.put(RATIO_A.toString(), 25);
		ratios.put(RATIO_C.toString(), 0);
		gateway.overrides.put(Stage.SCORING, r -> ScriptedGateway.completion(r, withSummary(ratioAnswer(data(r.userPrompt()), ratios), RATIO_A.toString()), MODEL));
		var recorded = new LlmAssessmentServiceTest.FakeRecorded(gateway);

		var result = service.run(ratioRequest(seed, recorded));

		var a = result.scoring().officialScores().get(RATIO_A.toString());
		assertThat(a.status()).isEqualTo(EvaluationStatus.EVALUATED);
		assertThat(a.score()).as("0.01 × 25% = 0.0025 → HALF_UP 0.00").isEqualByComparingTo("0");
		assertThat(result.scoring().response().recommendationSummary()).isNotNull();
		assertThat(result.scoring().response().recommendationSummary().evidence()).isEqualTo(a.evidence());
		// 최종화 매퍼가 같은 분기로 다시 검증해도 통과한다
		assertThat(new AssessmentResultMapper().map(result).official()).containsKey(RATIO_A.toString());

		// 0% 항목 근거만 쓴 추천 이유의 거절은 QualitativeRatioContractTest(추천_이유는_양수_비율_항목이_인용한_근거만_쓴다)가 본다
	}

	/** 비율 응답에 추천 이유 한 문장을 넣는다(근거: itemRef 항목의 첫 근거). */
	static String withSummary(String answer, String itemRef) {
		var mapper = new tools.jackson.databind.json.JsonMapper();
		var root = (tools.jackson.databind.node.ObjectNode) mapper.readTree(answer);
		var summary = root.putObject("recommendationSummary");
		summary.put("text", "운영 대응 경험을 보여 주는 회사 근거가 있습니다.");
		for (var score : root.path("officialScores"))
			if (score.path("itemRef").asString().equals(itemRef)) summary.putArray("evidence").add(score.path("evidence").path(0).deepCopy());
		return mapper.writeValueAsString(root);
	}

	@Test
	@DisplayName("혼합 공고(PRICE 외 정량 잎 있음): 비율 구성이 있어도 기존 점수 방식(scoring-v1)으로 정량만 보낸다")
	void 혼합_공고는_기존_점수_방식이다() {
		var result = service.run(ratioRequest(ratioSeed("QUANTITATIVE"), null));
		assertThat(result.qualitativeRatio()).isFalse();
		var sent = gateway.calls.get(1);
		assertThat(sent.systemPrompt()).isEqualTo(new AssessmentPromptRegistry().require("scoring-v1").text());
		var items = data(sent.userPrompt()).path("officialItems");
		assertThat(items.size()).isEqualTo(1);
		assertThat(items.path(0).path("itemRef").asString()).isEqualTo(RATIO_A.toString());
		assertThat(result.scoring().officialScores().get(RATIO_B.toString()).status()).isEqualTo(EvaluationStatus.NOT_EVALUABLE);
	}

	@Test
	@DisplayName("비율 구성이 없는 이전 실행 구성은 비율 분기를 쓰지 않는다(정성 대상 없음 → 호출 없음)")
	void 비율_구성이_없으면_기존_경로() {
		var seed = ratioSeed("QUALITATIVE");
		var result = service.run(new LlmAssessmentService.Request(seed, manifest(), JudgmentStatus.SATISFIED, judgments(), SCORING_REQUEST, policy(seed)));
		assertThat(result.qualitativeRatio()).isFalse();
		assertThat(gateway.calls).hasSize(1);
		assertThat(result.scoring().summary().officialEvaluated()).isZero();
	}

	@Test
	@DisplayName("정성 대상 0개(가격만): 비율 분기여도 모델을 부르지 않고 평가 불가만 남는다")
	void 정성_대상이_없으면_부르지_않는다() {
		var base = ratioSeed("QUALITATIVE");
		var priceOnly = List.of(new ClassificationInput.OfficialCriterion(RATIO_PRICE, null, "입찰 가격", new BigDecimal("100"), "점", "PRICE", List.of()));
		var seed = new ClassificationInput(base.classificationRequestId(), base.analysisId(), base.inputHash(), base.companyId(), base.dataBasis(),
			base.applicationContext(), base.fixedVersions(), base.criteriaCatalogVersion(), base.classificationPolicyVersion(), base.promptVersion(),
			base.criteriaCatalog(), base.eligibilityRules(), priceOnly, base.tasks(), base.company(), base.allowedEvidence(), base.evidenceSelection(),
			base.inputCoverage());
		var result = service.run(ratioRequest(seed, null));
		assertThat(result.qualitativeRatio()).isTrue();
		assertThat(gateway.calls).as("분류만").hasSize(1);
		assertThat(executions.statuses(Stage.SCORING)).isEmpty();
		assertThat(result.scoring().summary().officialEvaluated()).isZero();
		assertThat(result.scoring().officialScores().get(RATIO_PRICE.toString()).status()).isEqualTo(EvaluationStatus.NOT_EVALUABLE);
	}

	@Test
	@DisplayName("비율 응답 검증 실패는 원장에 REJECTED로 남고 평가 불가·0점으로 바뀌지 않는다")
	void 비율_응답_위반은_실패다() {
		gateway.overrides.put(Stage.SCORING, r -> ScriptedGateway.completion(r,
			ratioAnswer(data(r.userPrompt()), Map.of(RATIO_A.toString(), 75)).replace("\"ratioPercent\":75", "\"ratioPercent\":70"), MODEL));
		var recorded = new LlmAssessmentServiceTest.FakeRecorded(gateway);
		assertThatThrownBy(() -> service.run(ratioRequest(ratioSeed("QUALITATIVE"), recorded))).isInstanceOfSatisfying(AssessmentFailure.class,
			f -> assertThat(f.kind()).isEqualTo(AssessmentFailure.Kind.MALFORMED));
		assertThat(recorded.recorded.get(Stage.SCORING).status()).isEqualTo(a509.sai42.analysis.llm.api.RecordedChatCalls.Status.REJECTED);
		assertThat(recorded.recorded.get(Stage.SCORING).result()).isNull();
	}

	@Test
	@DisplayName("비율 구성의 프롬프트·루브릭이 등록 내용과 다르면 유료 호출 전에 거절한다")
	void 비율_구성_검증() {
		var manifest = ratioManifest();
		var ratio = manifest.qualitativeRatio();
		var wrongRubric = manifest.withQualitativeRatio(new a509.sai42.analysis.llm.api.AssessmentExecutionManifest.QualitativeRatio(ratio.scoring(),
			ratio.rubricVersion(), "0".repeat(64)));
		assertThatThrownBy(() -> service.validateConfiguration(wrongRubric)).isInstanceOf(AssessmentFailure.class);
		var wrongPrompt = manifest.withQualitativeRatio(new a509.sai42.analysis.llm.api.AssessmentExecutionManifest.QualitativeRatio(manifest.scoring(),
			ratio.rubricVersion(), ratio.rubricChecksum()));
		assertThatThrownBy(() -> service.validateConfiguration(wrongPrompt)).isInstanceOf(AssessmentFailure.class);
		service.validateConfiguration(manifest);
		// 이전 구성(비율 칸 없음)의 체크섬은 비율 칸을 더해도 바뀌지 않는다(정규 JSON에 null 칸을 넣지 않음)
		assertThat(a509.sai42.analysis.llm.api.CanonicalHashing.canonicalJson(manifest()).contains("qualitativeRatio")).isFalse();
		assertThat(a509.sai42.analysis.llm.api.CanonicalHashing.canonicalJson(manifest).contains("qualitativeRatio")).isTrue();
	}
}

package a509.sai42.analysis.llm.application;

import static a509.sai42.analysis.llm.AssessmentFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import a509.sai42.analysis.eligibility.JudgmentStatus;
import a509.sai42.analysis.llm.AssessmentFixtures.InMemoryArtifacts;
import a509.sai42.analysis.llm.AssessmentFixtures.InMemoryExecutions;
import a509.sai42.analysis.llm.AssessmentFixtures.InMemoryPlans;
import a509.sai42.analysis.llm.AssessmentFixtures.ScriptedGateway;
import a509.sai42.analysis.llm.api.AssessmentExecutionManifest;
import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.llm.api.AssessmentFailure.Stage;
import a509.sai42.analysis.llm.api.ClassificationInput;
import a509.sai42.analysis.llm.api.EvidenceDomain;
import a509.sai42.analysis.llm.api.QualitativeEstimateBand;
import a509.sai42.analysis.llm.api.ScoringResponse.EvaluationStatus;
import a509.sai42.analysis.llm.config.AssessmentPromptRegistry;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 정성 추정 채점(scoring-v6, 11-16 BE3 결정).
 * <ul>
 *   <li>정량 항목은 그대로, 정성 항목도 모델에 보내 배점의 65%(올림)~90%(내림) 범위로 예상 점수를 받는다.</li>
 *   <li>근거 없는 정성 점수는 최저점만 허용하고, 모델에 보내지 않은 정성 항목은 서버가 최저점을 준다(근거는 그 기준의 공고 근거).</li>
 *   <li>추정을 쓰면 정성 비율 경로는 고르지 않는다.</li>
 * </ul>
 */
class QualitativeEstimateScoringTest {

	static final JsonMapper MAPPER = new JsonMapper();
	static final String V6 = QualitativeEstimateBand.PROMPT_VERSION;

	InMemoryPlans plans = new InMemoryPlans();
	InMemoryExecutions executions = new InMemoryExecutions();
	InMemoryArtifacts artifacts = new InMemoryArtifacts();
	ScriptedGateway gateway = new ScriptedGateway(judgments());
	LlmAssessmentService service = estimateService();

	static AssessmentExecutionManifest estimateManifest() {
		var prompts = new AssessmentPromptRegistry();
		var classification = prompts.require("classification-v1");
		var scoring = prompts.require(V6);
		return new AssessmentExecutionManifest(
			new AssessmentExecutionManifest.EvidenceSelection(AssessmentExecutionManifest.SelectionMethod.RULES, RuleBasedEvidenceSelector.VERSION, null),
			new AssessmentExecutionManifest.ProviderStage("GMS", MODEL, classification.name(), classification.checksum(), classification.responseSchemaVersion()),
			new AssessmentExecutionManifest.ProviderStage("GMS", MODEL, scoring.name(), scoring.checksum(), scoring.responseSchemaVersion()),
			"criteria-catalog-v1", "classification-policy-v1", "assessment-rubric-v1", new AssessmentExecutionManifest.Budget(120_000, 20, 20, 4096), "NONE_V1")
			.withConfiguration(rubrics().require("assessment-rubric-v1").checksum(), new AssessmentExecutionManifest.ExecutionOptions(null, "json_object"));
	}

	/** 비율 단계까지 고정한 운영 모양의 구성(ThreeStageManifestFactory와 같음). 추정이 있으면 비율을 고르지 않아야 한다. */
	static AssessmentExecutionManifest estimateManifestWithRatio() {
		var prompt = new AssessmentPromptRegistry().require(QualitativeRatioContract.PROMPT_VERSION);
		return estimateManifest().withQualitativeRatio(new AssessmentExecutionManifest.QualitativeRatio(
			new AssessmentExecutionManifest.ProviderStage("GMS", MODEL, prompt.name(), prompt.checksum(), prompt.responseSchemaVersion()),
			QualitativeRatioContract.RUBRIC_VERSION, rubrics().require(QualitativeRatioContract.RUBRIC_VERSION).checksum()));
	}

	LlmAssessmentService estimateService() {
		var prompts = new AssessmentPromptRegistry(); var rubrics = rubrics(); var settings = new LlmProviderSettings("GMS", MODEL, 4096, 120_000);
		return new LlmAssessmentService(new RuleBasedEvidenceSelector(),
			new LlmClassificationProvider(gateway, new ClassificationPromptFactory(prompts), new ClassificationResponseParser(), settings),
			new ClassificationResponseValidator(), new ScoringPlanFactory(rubrics), new ScoringPlanValidator(),
			new LlmScoringProvider(gateway, new AssessmentPromptFactory(prompts, rubrics, V6), new AssessmentResponseParser(), settings),
			new QualitativeRatioScoringProvider(gateway, prompts, settings),
			new AssessmentResponseValidator(), rubrics, plans, executions, artifacts, Clock.fixed(Instant.parse("2026-11-16T09:00:00Z"), ZoneOffset.UTC));
	}

	LlmAssessmentService.Request request(ClassificationInput seed, AssessmentExecutionManifest manifest) {
		return new LlmAssessmentService.Request(seed, manifest, JudgmentStatus.SATISFIED, judgments(), SCORING_REQUEST, policy(seed));
	}

	/** 점수 응답(scoring-response-v2). scores: itemRef → 점수(null이면 NOT_EVALUABLE), withEvidence에 든 항목만 첫 허용 근거를 인용한다. */
	static String answer(JsonNode data, Map<String, String> scores, java.util.Set<String> withEvidence) {
		List<Object> official = new ArrayList<>();
		for (JsonNode item : data.path("officialItems")) {
			String ref = item.path("itemRef").asString();
			String score = scores.get(ref);
			Map<String, Object> s = new LinkedHashMap<>();
			s.put("itemRef", ref);
			s.put("status", score == null ? "NOT_EVALUABLE" : "EVALUATED");
			s.put("score", score == null ? null : new BigDecimal(score));
			s.put("reason", "제출 전 추정 시험");
			s.put("evidence", score != null && withEvidence.contains(ref)
				? List.of(MAPPER.convertValue(item.path("allowedEvidence").path(0).path("ref"), Map.class)) : List.of());
			official.add(s);
		}
		Map<String, Object> answer = new LinkedHashMap<>();
		answer.put("scoringRequestId", data.path("scoringRequestId").asString());
		answer.put("planHash", data.path("planHash").asString());
		answer.put("officialScores", official);
		answer.put("bonusScores", List.of());
		answer.put("inputLimitations", List.of());
		answer.put("recommendationSummary", null);
		return json(answer);
	}

	void answerScores(Map<String, String> scores, java.util.Set<String> withEvidence) {
		gateway.overrides.put(Stage.SCORING, r -> ScriptedGateway.completion(r, answer(data(r.userPrompt()), scores, withEvidence), MODEL));
	}

	@Test
	@DisplayName("범위 계산: 최저점은 배점×65% 올림, 최고점은 배점×90% 내림, 소수 둘째 자리. 배점 0 이하는 범위 없음")
	void 범위는_배점의_5에서_90퍼센트() {
		assertThat(QualitativeEstimateBand.of(new BigDecimal("10")).orElseThrow()).isEqualTo(new QualitativeEstimateBand(new BigDecimal("6.50"), new BigDecimal("9.00")));
		assertThat(QualitativeEstimateBand.of(new BigDecimal("20")).orElseThrow()).isEqualTo(new QualitativeEstimateBand(new BigDecimal("13.00"), new BigDecimal("18.00")));
		assertThat(QualitativeEstimateBand.of(new BigDecimal("5")).orElseThrow()).isEqualTo(new QualitativeEstimateBand(new BigDecimal("3.25"), new BigDecimal("4.50")));
		assertThat(QualitativeEstimateBand.of(new BigDecimal("7.3")).orElseThrow()).isEqualTo(new QualitativeEstimateBand(new BigDecimal("4.75"), new BigDecimal("6.57")));
		assertThat(QualitativeEstimateBand.of(new BigDecimal("0.01")).orElseThrow()).as("최고점이 최저점보다 작으면 최저점과 같게")
			.isEqualTo(new QualitativeEstimateBand(new BigDecimal("0.01"), new BigDecimal("0.01")));
		assertThat(QualitativeEstimateBand.of(BigDecimal.ZERO)).isEmpty();
		assertThat(QualitativeEstimateBand.applies("scoring-v6")).isTrue();
		assertThat(QualitativeEstimateBand.applies("scoring-v5")).isFalse();
	}

	@Test
	@DisplayName("정량+정성+가격 공고: 정성 항목도 v6 프롬프트로 범위와 함께 보내고, 범위 안 점수·근거 없는 최저점을 받아들인다")
	void 혼합_공고는_정성도_범위로_채점한다() {
		// RATIO_A 정량 20점, RATIO_B·C 정성 10점, 가격 60점
		answerScores(Map.of(RATIO_A.toString(), "15", RATIO_B.toString(), "9.00", RATIO_C.toString(), "6.50"),
			java.util.Set.of(RATIO_A.toString(), RATIO_B.toString()));

		var result = service.run(request(ratioSeed("QUANTITATIVE"), estimateManifestWithRatio()));

		assertThat(result.outcome()).isEqualTo(AssessmentResult.Outcome.SCORED);
		assertThat(result.qualitativeEstimate()).isTrue();
		assertThat(result.qualitativeRatio()).isFalse();
		var sent = gateway.calls.get(1);
		assertThat(sent.systemPrompt()).isEqualTo(new AssessmentPromptRegistry().require(V6).text());
		var data = data(sent.userPrompt());
		var refs = new TreeSet<String>();
		data.path("officialItems").forEach(i -> {
			refs.add(i.path("itemRef").asString());
			if ("QUALITATIVE".equals(i.path("method").asString())) {
				assertThat(i.path("estimateBand").path("minimum").decimalValue()).isEqualByComparingTo("6.50");
				assertThat(i.path("estimateBand").path("maximum").decimalValue()).isEqualByComparingTo("9.00");
			} else assertThat(i.has("estimateBand")).as("정량 항목에는 범위가 없다").isFalse();
		});
		assertThat(refs).as("정량·정성 모두 보내고 가격은 보내지 않는다")
			.containsExactlyInAnyOrder(RATIO_A.toString(), RATIO_B.toString(), RATIO_C.toString());

		var scores = result.scoring().officialScores();
		assertThat(scores.get(RATIO_A.toString()).score()).isEqualByComparingTo("15");
		assertThat(scores.get(RATIO_B.toString()).score()).isEqualByComparingTo("9.00");
		assertThat(scores.get(RATIO_C.toString()).score()).isEqualByComparingTo("6.50");
		assertThat(scores.get(RATIO_C.toString()).evidence()).as("근거 없는 최저점에는 그 기준의 공고 근거를 붙인다")
			.isNotEmpty().allMatch(ref -> ref.domain() == EvidenceDomain.NOTICE);
		assertThat(scores.get(RATIO_PRICE.toString()).status()).isEqualTo(EvaluationStatus.NOT_EVALUABLE);
		assertThat(result.scoring().summary().officialScore()).isEqualByComparingTo("30.50");

		// 결과 매퍼의 재검증도 같은 값이 나온다
		var candidate = new AssessmentResultMapper().map(result);
		assertThat(candidate.official()).isEqualTo(scores);
		// 11-17: 정성 추정 항목만 제출 전 추정으로 표시한다(정량·가격은 아님)
		assertThat(candidate.estimated()).containsExactlyInAnyOrder(RATIO_B.toString(), RATIO_C.toString());
	}

	@Test
	@DisplayName("정성 전용 공고도 추정이면 비율 경로가 아니라 v6 범위 채점이다")
	void 정성_전용_공고도_추정_경로() {
		answerScores(Map.of(RATIO_A.toString(), "14", RATIO_B.toString(), "7", RATIO_C.toString(), "6.50"),
			java.util.Set.of(RATIO_A.toString(), RATIO_B.toString()));

		var result = service.run(request(ratioSeed("QUALITATIVE"), estimateManifestWithRatio()));

		assertThat(result.qualitativeRatio()).isFalse();
		assertThat(result.qualitativeEstimate()).isTrue();
		assertThat(gateway.calls.get(1).systemPrompt()).isEqualTo(new AssessmentPromptRegistry().require(V6).text());
		assertThat(result.scoring().officialScores().get(RATIO_A.toString()).score()).isEqualByComparingTo("14");
	}

	@Test
	@DisplayName("범위 밖 점수(최고점 초과·0점)와 최저점이 아닌 근거 없는 점수는 응답 전체를 거절한다")
	void 범위_밖_점수는_거절() {
		answerScores(Map.of(RATIO_A.toString(), "15", RATIO_B.toString(), "9.50", RATIO_C.toString(), "6.50"),
			java.util.Set.of(RATIO_A.toString(), RATIO_B.toString()));
		assertThatThrownBy(() -> service.run(request(ratioSeed("QUANTITATIVE"), estimateManifest())))
			.isInstanceOf(AssessmentFailure.class).hasMessageContaining("outside its band");

		gateway.calls.clear(); plans.saved.clear();
		answerScores(Map.of(RATIO_A.toString(), "15", RATIO_B.toString(), "0", RATIO_C.toString(), "6.50"),
			java.util.Set.of(RATIO_A.toString(), RATIO_B.toString()));
		assertThatThrownBy(() -> service.run(request(ratioSeed("QUANTITATIVE"), estimateManifest())))
			.isInstanceOf(AssessmentFailure.class).hasMessageContaining("outside its band");

		gateway.calls.clear(); plans.saved.clear();
		answerScores(Map.of(RATIO_A.toString(), "15", RATIO_B.toString(), "7", RATIO_C.toString(), "6.50"),
			java.util.Set.of(RATIO_A.toString()));
		assertThatThrownBy(() -> service.run(request(ratioSeed("QUANTITATIVE"), estimateManifest())))
			.isInstanceOf(AssessmentFailure.class).hasMessageContaining("Positive score without evidence");
	}

	@Test
	@DisplayName("분류가 평가 불가로 둔 정성 항목은 모델에 보내지 않고 서버가 최저점(배점의 65%)을 공고 근거와 함께 준다")
	void 보내지_않은_정성_항목은_서버_최저점() {
		gateway.overrides.put(Stage.CLASSIFICATION, r -> {
			var tree = (ObjectNode) MAPPER.readTree(classificationAnswer(data(r.userPrompt()), judgments()));
			for (JsonNode o : tree.path("officialMappings"))
				if (o.path("criterionId").asString().equals(RATIO_C.toString())) {
					((ObjectNode) o).put("evaluable", false);
					((ObjectNode) o).set("companyEvidence", MAPPER.createArrayNode());
				}
			return ScriptedGateway.completion(r, MAPPER.writeValueAsString(tree), MODEL);
		});
		answerScores(Map.of(RATIO_A.toString(), "15", RATIO_B.toString(), "7"), java.util.Set.of(RATIO_A.toString(), RATIO_B.toString()));

		var result = service.run(request(ratioSeed("QUANTITATIVE"), estimateManifest()));

		var refs = new TreeSet<String>();
		data(gateway.calls.get(1).userPrompt()).path("officialItems").forEach(i -> refs.add(i.path("itemRef").asString()));
		assertThat(refs).containsExactlyInAnyOrder(RATIO_A.toString(), RATIO_B.toString());
		var floor = result.scoring().officialScores().get(RATIO_C.toString());
		assertThat(floor.status()).isEqualTo(EvaluationStatus.EVALUATED);
		assertThat(floor.score()).isEqualByComparingTo("6.50");
		assertThat(floor.evidence()).isNotEmpty().allMatch(ref -> ref.domain() == EvidenceDomain.NOTICE);
		assertThat(result.scoring().summary().officialScore()).isEqualByComparingTo("28.50");
	}

	@Test
	@DisplayName("모델에 보낼 항목이 하나도 없으면 채점을 부르지 않고 서버 최저점도 주지 않는다(검증된 채점 호출 없이 점수를 게시하지 않음)")
	void 보낼_항목이_없으면_최저점_없이_평가_불가() {
		gateway.overrides.put(Stage.CLASSIFICATION, r -> {
			var tree = (ObjectNode) MAPPER.readTree(classificationAnswer(data(r.userPrompt()), judgments()));
			for (JsonNode o : tree.path("officialMappings")) {
				((ObjectNode) o).put("evaluable", false);
				((ObjectNode) o).set("companyEvidence", MAPPER.createArrayNode());
			}
			return ScriptedGateway.completion(r, MAPPER.writeValueAsString(tree), MODEL);
		});

		var result = service.run(request(ratioSeed("QUALITATIVE"), estimateManifest()));

		assertThat(gateway.calls).as("분류만 부르고 채점은 부르지 않는다").hasSize(1);
		assertThat(result.outcome()).isEqualTo(AssessmentResult.Outcome.SCORED);
		assertThat(result.qualitativeEstimate()).isFalse();
		assertThat(result.scoring().officialScores().values()).allMatch(s -> s.status() == EvaluationStatus.NOT_EVALUABLE);
		assertThat(result.scoring().summary().officialEvaluated()).isZero();
	}

	@Test
	@DisplayName("v5 구성은 기존 동작 그대로: 정성 항목을 보내지 않고 평가 불가로 둔다")
	void v5는_기존_동작() {
		var manifest = new AssessmentExecutionManifest(estimateManifest().evidenceSelection(), estimateManifest().classification(),
			stage("scoring-v5"), "criteria-catalog-v1", "classification-policy-v1", "assessment-rubric-v1",
			new AssessmentExecutionManifest.Budget(120_000, 20, 20, 4096), "NONE_V1")
			.withConfiguration(rubrics().require("assessment-rubric-v1").checksum(), new AssessmentExecutionManifest.ExecutionOptions(null, "json_object"));
		var prompts = new AssessmentPromptRegistry(); var rubrics = rubrics(); var settings = new LlmProviderSettings("GMS", MODEL, 4096, 120_000);
		var v5 = new LlmAssessmentService(new RuleBasedEvidenceSelector(),
			new LlmClassificationProvider(gateway, new ClassificationPromptFactory(prompts), new ClassificationResponseParser(), settings),
			new ClassificationResponseValidator(), new ScoringPlanFactory(rubrics), new ScoringPlanValidator(),
			new LlmScoringProvider(gateway, new AssessmentPromptFactory(prompts, rubrics, "scoring-v5"), new AssessmentResponseParser(), settings),
			new AssessmentResponseValidator(), rubrics, plans, executions, artifacts, Clock.fixed(Instant.parse("2026-11-16T09:00:00Z"), ZoneOffset.UTC));
		answerScores(Map.of(RATIO_A.toString(), "15"), java.util.Set.of(RATIO_A.toString()));

		var result = v5.run(request(ratioSeed("QUANTITATIVE"), manifest));

		assertThat(result.qualitativeEstimate()).isFalse();
		var refs = new TreeSet<String>();
		data(gateway.calls.get(1).userPrompt()).path("officialItems").forEach(i -> refs.add(i.path("itemRef").asString()));
		assertThat(refs).containsExactly(RATIO_A.toString());
		data(gateway.calls.get(1).userPrompt()).path("officialItems").forEach(i -> assertThat(i.has("detail")).as("v5 요청 모양은 그대로").isFalse());
		assertThat(result.scoring().officialScores().get(RATIO_B.toString()).status()).isEqualTo(EvaluationStatus.NOT_EVALUABLE);
	}

	@Test
	@DisplayName("v6은 회사 근거에 그 근거가 속한 실적 요약(record, 연구 목표·요약·키워드)을 옆 칸으로 싣고 근거 문구는 그대로 둔다")
	void v6는_회사_근거에_실적_요약을_싣는다() {
		var base = ratioSeed("QUANTITATIVE");
		var companyRefs = base.allowedEvidence().stream().filter(e -> e.ref().domain() == EvidenceDomain.COMPANY).map(e -> e.ref()).toList();
		var ids = companyRefs.stream().map(r -> "\"" + r.evidenceId() + "\"").collect(java.util.stream.Collectors.joining(","));
		String projection = "{\"records\":[{\"agencyName\":\"한국산업기술기획평가원\",\"amount\":3555464000,\"amountScope\":\"TOTAL_CONTRACT\","
			+ "\"endDate\":\"2024-12-31\",\"evidenceIds\":[" + ids + "],\"recordId\":\"" + UUID_OF_RECORD + "\","
			+ "\"research\":{\"goal\":\"병원 업무 효율화 서비스 실증\",\"goalTruncated\":true,\"keywords\":[\"메디컬 AI 어시스턴트\",\"Nursing Care\"],"
			+ "\"summary\":\"간호 비서 서비스\",\"summaryTruncated\":false},\"startDate\":\"2021-04-01\","
			+ "\"title\":\"메디컬 AI 어시스턴트 솔루션 개발 및 실증\",\"type\":\"RND_PROJECT\",\"verificationStatus\":\"VERIFIED\"}]}";
		var fact = new ClassificationInput.CompanyFact("fixed-company-json", "PROFILE_PROJECTION", "assessmentCompany", Map.of(), projection,
			"BE1_FROZEN_PROFILE", "MIXED_SEE_ITEM_STATUS", companyRefs);
		var seed = new ClassificationInput(base.classificationRequestId(), base.analysisId(), base.inputHash(), base.companyId(), base.dataBasis(),
			base.applicationContext(), base.fixedVersions(), base.criteriaCatalogVersion(), base.classificationPolicyVersion(), base.promptVersion(),
			base.criteriaCatalog(), base.eligibilityRules(), base.officialCriteria(), base.tasks(), List.of(fact), base.allowedEvidence(),
			base.evidenceSelection(), base.inputCoverage());
		answerScores(Map.of(RATIO_A.toString(), "3", RATIO_B.toString(), "6.50", RATIO_C.toString(), "6.50"), java.util.Set.of(RATIO_A.toString()));

		service.run(request(seed, estimateManifest()));

		var items = data(gateway.calls.get(1).userPrompt()).path("officialItems");
		int withRecord = 0;
		for (JsonNode item : items) for (JsonNode e : item.path("allowedEvidence")) {
			assertThat(e.path("ref").path("domain").asString()).isEqualTo("COMPANY");
			assertThat(e.path("text").isString()).as("근거 문구는 그대로").isTrue();
			var record = e.path("record");
			assertThat(record.path("title").asString()).isEqualTo("메디컬 AI 어시스턴트 솔루션 개발 및 실증");
			assertThat(record.path("research").path("goal").asString()).isEqualTo("병원 업무 효율화 서비스 실증");
			assertThat(record.path("research").path("goalTruncated").asBoolean()).isTrue();
			assertThat(record.has("evidenceIds")).as("근거 ID 목록은 싣지 않는다").isFalse();
			withRecord++;
		}
		assertThat(withRecord).isPositive();
		for (JsonNode item : items) for (JsonNode e : item.path("noticeEvidence"))
			assertThat(e.has("record")).as("공고 근거에는 붙지 않는다").isFalse();
	}

	@Test
	@DisplayName("실적 색인: 투영을 읽을 수 없거나 실적이 없으면 빈 색인")
	void 실적_색인_빈_경우() {
		var base = ratioSeed("QUANTITATIVE");
		var broken = new ClassificationInput.CompanyFact("fixed-company-json", "PROFILE_PROJECTION", "assessmentCompany", Map.of(), "{not json",
			"BE1_FROZEN_PROFILE", "MIXED_SEE_ITEM_STATUS", List.of());
		var seed = new ClassificationInput(base.classificationRequestId(), base.analysisId(), base.inputHash(), base.companyId(), base.dataBasis(),
			base.applicationContext(), base.fixedVersions(), base.criteriaCatalogVersion(), base.classificationPolicyVersion(), base.promptVersion(),
			base.criteriaCatalog(), base.eligibilityRules(), base.officialCriteria(), base.tasks(), List.of(broken), base.allowedEvidence(),
			base.evidenceSelection(), base.inputCoverage());
		assertThat(EvidenceRecordIndex.from(seed)).isEmpty();
		assertThat(EvidenceRecordIndex.from(base)).isEmpty();
	}

	@Test
	@DisplayName("회사 근거가 있는 평가 가능 정량 항목은 근거 없는 양수 점수를 받지 못한다(만점이든 원문 구간이든 응답 전체 거절)")
	void v6_평가_가능_정량_항목은_근거_없는_점수_거절() {
		var seed = withDetail(ratioSeed("QUANTITATIVE"), RATIO_A, "40% 미만 3.5점, 40% 이상 20점");
		answerScores(Map.of(RATIO_A.toString(), "20", RATIO_B.toString(), "6.50", RATIO_C.toString(), "6.50"), java.util.Set.of());
		assertThatThrownBy(() -> service.run(request(seed, estimateManifest())))
			.isInstanceOf(AssessmentFailure.class).hasMessageContaining("Positive score without evidence");

		gateway.calls.clear(); plans.saved.clear();
		answerScores(Map.of(RATIO_A.toString(), "3.5", RATIO_B.toString(), "6.50", RATIO_C.toString(), "6.50"), java.util.Set.of());
		assertThatThrownBy(() -> service.run(request(seed, estimateManifest())))
			.isInstanceOf(AssessmentFailure.class).hasMessageContaining("Positive score without evidence");
	}

	@Test
	@DisplayName("원문 구간 값 대조: 채점 방식에 적힌 숫자와 같은 점수만 원문 구간 점수로 본다. 설명이 없으면 대조할 구간이 없다")
	void 원문_구간_값_대조() {
		String detail = "40% 미만 3.5점, 40% 이상 60% 미만 7점, 미제출 시 3.5점";
		assertThat(AssessmentResponseValidator.sourceBandValue(detail, new BigDecimal("3.50"))).isTrue();
		assertThat(AssessmentResponseValidator.sourceBandValue(detail, new BigDecimal("7"))).isTrue();
		assertThat(AssessmentResponseValidator.sourceBandValue(detail, new BigDecimal("20"))).isFalse();
		assertThat(AssessmentResponseValidator.sourceBandValue(null, new BigDecimal("3.5"))).isFalse();
	}

	static ClassificationInput withDetail(ClassificationInput base, java.util.UUID criterion, String detail) {
		var official = new ArrayList<ClassificationInput.OfficialCriterion>();
		for (var c : base.officialCriteria()) official.add(c.criterionId().equals(criterion)
			? new ClassificationInput.OfficialCriterion(c.criterionId(), c.parentId(), c.title(), c.maxScore(), c.unit(), c.method(), detail, c.noticeEvidence()) : c);
		return new ClassificationInput(base.classificationRequestId(), base.analysisId(), base.inputHash(), base.companyId(), base.dataBasis(),
			base.applicationContext(), base.fixedVersions(), base.criteriaCatalogVersion(), base.classificationPolicyVersion(), base.promptVersion(),
			base.criteriaCatalog(), base.eligibilityRules(), official, base.tasks(), base.company(), base.allowedEvidence(), base.evidenceSelection(),
			base.inputCoverage());
	}

	@Test
	@DisplayName("v6은 회사 근거가 없어 평가 불가로 계획된 정량 항목도 빈 허용 근거로 보내고, 원문 최저 구간 점수에 공고 근거를 붙인다. v5는 보내지 않는다")
	void v6_근거_없는_정량_항목도_보낸다() {
		gateway.overrides.put(Stage.CLASSIFICATION, r -> {
			ObjectNode answer = (ObjectNode) MAPPER.readTree(classificationAnswer(data(r.userPrompt()), judgments()));
			answer.path("officialMappings").forEach(o -> {
				if (o.path("criterionId").asString().equals(RATIO_A.toString()))
					((ObjectNode) o).put("evaluable", false).set("companyEvidence", MAPPER.createArrayNode());
			});
			return ScriptedGateway.completion(r, answer.toString(), MODEL);
		});
		var seed = withDetail(ratioSeed("QUANTITATIVE"), RATIO_A, "신용등급 A 이상 20점, BBB 15점, 그 외 또는 미제출 3.5점");
		// 원문 구간에 없는 값(18)을 근거 없이 주면 거절한다
		answerScores(Map.of(RATIO_A.toString(), "18", RATIO_B.toString(), "6.50", RATIO_C.toString(), "6.50"), java.util.Set.of());
		assertThatThrownBy(() -> service.run(request(seed, estimateManifest())))
			.isInstanceOf(AssessmentFailure.class).hasMessageContaining("source band values");
		gateway.calls.clear(); plans.saved.clear();
		answerScores(Map.of(RATIO_A.toString(), "3.5", RATIO_B.toString(), "6.50", RATIO_C.toString(), "6.50"), java.util.Set.of());

		var result = service.run(request(seed, estimateManifest()));

		var sent = data(gateway.calls.get(1).userPrompt()).path("officialItems");
		JsonNode quant = null;
		for (JsonNode i : sent) if (i.path("itemRef").asString().equals(RATIO_A.toString())) quant = i;
		assertThat(quant).as("근거 없는 정량 항목도 보낸다").isNotNull();
		assertThat(quant.path("allowedEvidence")).isEmpty();
		assertThat(quant.has("estimateBand")).isFalse();
		var score = result.scoring().officialScores().get(RATIO_A.toString());
		assertThat(score.status()).isEqualTo(EvaluationStatus.EVALUATED);
		assertThat(score.score()).isEqualByComparingTo("3.5");
		assertThat(score.evidence()).isNotEmpty().allMatch(ref -> ref.domain() == EvidenceDomain.NOTICE);
		// 11-17: 원문 구간 값만으로 받은 양수 점수도 제출 전 추정으로 표시한다
		assertThat(new AssessmentResultMapper().map(result).estimated()).contains(RATIO_A.toString(), RATIO_B.toString(), RATIO_C.toString());

		var plan = result.plan();
		var v5 = new a509.sai42.analysis.llm.api.ScoringProvider.ScoringRequest(SCORING_REQUEST, plan, Map.of(), false,
			ratioSeed("QUANTITATIVE").officialCriteria(), policy(ratioSeed("QUANTITATIVE")));
		assertThat(v5.modelOfficialItems()).as("v5 이전은 평가 가능 항목만").noneMatch(i -> i.criterionId().equals(RATIO_A));
	}

	static final java.util.UUID UUID_OF_RECORD =java.util.UUID.nameUUIDFromBytes("record".getBytes());

	@Test
	@DisplayName("v6은 문맥의 공고 날짜를 noticeDates 객체로 함께 보내고, 날짜가 없으면 칸을 싣지 않는다")
	void v6는_공고_날짜를_보낸다() {
		String dates = "{\"bidDeadlineDate\":\"2026-11-26\",\"noticeDate\":\"2026-11-12\",\"noticePublishedDate\":\"2026-11-12\"}";
		var base = ratioSeed("QUANTITATIVE");
		var context = new java.util.TreeMap<String, String>(base.applicationContext());
		context.put(AssessmentPromptFactory.NOTICE_DATES_CONTEXT_KEY, dates);
		var seed = new ClassificationInput(base.classificationRequestId(), base.analysisId(), base.inputHash(), base.companyId(), base.dataBasis(),
			context, base.fixedVersions(), base.criteriaCatalogVersion(), base.classificationPolicyVersion(), base.promptVersion(),
			base.criteriaCatalog(), base.eligibilityRules(), base.officialCriteria(), base.tasks(), base.company(), base.allowedEvidence(), base.evidenceSelection(),
			base.inputCoverage());
		answerScores(Map.of(RATIO_A.toString(), "3", RATIO_B.toString(), "6.50", RATIO_C.toString(), "6.50"), java.util.Set.of(RATIO_A.toString()));

		service.run(request(seed, estimateManifest()));

		var sent = data(gateway.calls.get(1).userPrompt()).path("noticeDates");
		assertThat(sent.path("noticeDate").asString()).isEqualTo("2026-11-12");
		assertThat(sent.path("bidDeadlineDate").asString()).isEqualTo("2026-11-26");

		gateway.calls.clear(); plans.saved.clear();
		service.run(request(ratioSeed("QUANTITATIVE"), estimateManifest()));
		assertThat(data(gateway.calls.get(1).userPrompt()).has("noticeDates")).as("날짜가 없으면 싣지 않는다").isFalse();
	}

	@Test
	@DisplayName("v6은 평가 기준 설명(detail, 채점 방식 원문)을 항목마다 함께 보낸다. 없으면 null")
	void v6는_평가_기준_설명을_보낸다() {
		String detail = "AI 관련 사업실적(최근 3년간) 건수 / 입찰 공고일 기준 최근 3년간 유관 기관 사업수행실적: 5건 이상 5, 4건 이상 4, 3건 3, 2건 이하 2";
		var base = ratioSeed("QUANTITATIVE");
		var official = new ArrayList<ClassificationInput.OfficialCriterion>();
		for (var c : base.officialCriteria()) official.add(c.criterionId().equals(RATIO_A)
			? new ClassificationInput.OfficialCriterion(c.criterionId(), c.parentId(), c.title(), c.maxScore(), c.unit(), c.method(), detail, c.noticeEvidence()) : c);
		var seed = new ClassificationInput(base.classificationRequestId(), base.analysisId(), base.inputHash(), base.companyId(), base.dataBasis(),
			base.applicationContext(), base.fixedVersions(), base.criteriaCatalogVersion(), base.classificationPolicyVersion(), base.promptVersion(),
			base.criteriaCatalog(), base.eligibilityRules(), official, base.tasks(), base.company(), base.allowedEvidence(), base.evidenceSelection(),
			base.inputCoverage());
		answerScores(Map.of(RATIO_A.toString(), "3", RATIO_B.toString(), "6.50", RATIO_C.toString(), "6.50"), java.util.Set.of(RATIO_A.toString()));

		service.run(request(seed, estimateManifest()));

		data(gateway.calls.get(1).userPrompt()).path("officialItems").forEach(i -> {
			assertThat(i.has("detail")).isTrue();
			if (i.path("itemRef").asString().equals(RATIO_A.toString())) assertThat(i.path("detail").asString()).isEqualTo(detail);
			else assertThat(i.path("detail").isNull()).isTrue();
		});
	}

	@Test
	@DisplayName("v6은 핵심 과업(coreTasks)과 문맥의 기업 규모(companyScale)를 참고 문맥으로 보내고, 없으면 칸을 싣지 않는다")
	void v6는_핵심과업과_기업규모를_보낸다() {
		String scale = "{\"companySize\":[{\"sourceType\":\"G2B_REGISTERED\",\"value\":\"SMALL_MEDIUM\",\"verificationStatus\":\"PUBLIC_SOURCE_CONFIRMED\"}]}";
		var base = ratioSeed("QUANTITATIVE");
		var context = new java.util.TreeMap<String, String>(base.applicationContext());
		context.put(AssessmentPromptFactory.COMPANY_SCALE_CONTEXT_KEY, scale);
		context.put(AssessmentPromptFactory.NOTICE_SCALE_CONTEXT_KEY, "{\"ESTIMATED_PRICE\":{\"amount\":\"726363636\",\"currency\":\"KRW\"}}");
		var task = new ClassificationInput.Task(java.util.UUID.nameUUIDFromBytes("task".getBytes()), "AI 조교 구축", "LLM, RAG", "질의응답 시스템", null, List.of());
		var seed = new ClassificationInput(base.classificationRequestId(), base.analysisId(), base.inputHash(), base.companyId(), base.dataBasis(),
			context, base.fixedVersions(), base.criteriaCatalogVersion(), base.classificationPolicyVersion(), base.promptVersion(),
			base.criteriaCatalog(), base.eligibilityRules(), base.officialCriteria(), List.of(task), base.company(), base.allowedEvidence(), base.evidenceSelection(),
			base.inputCoverage());
		answerScores(Map.of(RATIO_A.toString(), "3", RATIO_B.toString(), "6.50", RATIO_C.toString(), "6.50"), java.util.Set.of(RATIO_A.toString()));

		service.run(request(seed, estimateManifest()));

		var sent = data(gateway.calls.get(1).userPrompt());
		assertThat(sent.path("coreTasks")).hasSize(1);
		var sentTask = sent.path("coreTasks").path(0);
		assertThat(sentTask.path("purpose").asString()).isEqualTo("AI 조교 구축");
		assertThat(sentTask.path("technology").asString()).isEqualTo("LLM, RAG");
		assertThat(sentTask.path("deliverables").asString()).isEqualTo("질의응답 시스템");
		assertThat(sentTask.path("scope").isNull()).isTrue();
		assertThat(sentTask.has("taskId")).as("과업 ID는 보내지 않는다").isFalse();
		assertThat(sent.path("companyScale").path("companySize").path(0).path("value").asString()).isEqualTo("SMALL_MEDIUM");
		assertThat(sent.path("noticeScale").path("ESTIMATED_PRICE").path("amount").asString()).as("공고 금액을 사업 규모로 싣는다(11-17)").isEqualTo("726363636");

		gateway.calls.clear(); plans.saved.clear();
		service.run(request(ratioSeed("QUANTITATIVE"), estimateManifest()));
		var none = data(gateway.calls.get(1).userPrompt());
		assertThat(none.has("companyScale")).as("규모가 없으면 싣지 않는다").isFalse();
		assertThat(none.has("noticeScale")).as("공고 금액이 없으면 싣지 않는다").isFalse();
		assertThat(none.has("coreTasks") && !none.path("coreTasks").isEmpty() ? none.path("coreTasks").size() : 0)
			.as("과업이 없으면 싣지 않는다").isEqualTo(ratioSeed("QUANTITATIVE").tasks().size());
	}

	static AssessmentExecutionManifest.ProviderStage stage(String name) {
		var p = new AssessmentPromptRegistry().require(name);
		return new AssessmentExecutionManifest.ProviderStage("GMS", MODEL, p.name(), p.checksum(), p.responseSchemaVersion());
	}

	LlmAssessmentService.Request request(ClassificationInput seed, AssessmentExecutionManifest manifest, JudgmentStatus summary) {
		return new LlmAssessmentService.Request(seed, manifest, summary, judgments(), SCORING_REQUEST, policy(seed));
	}

	@Test
	@DisplayName("11-17: 자격 요약이 정보 필요(판정 불가)여도 제출 전 추정(scoring-v6)으로 채점하고, 자격 요약은 계획에 그대로 남는다")
	void 자격_정보_필요여도_채점한다() {
		answerScores(Map.of(RATIO_A.toString(), "15", RATIO_B.toString(), "7", RATIO_C.toString(), "7"),
			java.util.Set.of(RATIO_A.toString(), RATIO_B.toString(), RATIO_C.toString()));

		var result = service.run(request(ratioSeed("QUANTITATIVE"), estimateManifest(), JudgmentStatus.COMPANY_INFO_REQUIRED));

		assertThat(result.outcome()).isEqualTo(AssessmentResult.Outcome.SCORED);
		assertThat(gateway.calls).as("분류와 채점을 모두 부른다").hasSize(2);
		assertThat(result.plan().eligibility().summary()).isEqualTo(JudgmentStatus.COMPANY_INFO_REQUIRED);
		assertThat(result.scoring().summary().officialScore()).isNotNull();
	}

	@Test
	@DisplayName("11-17: 자격 정보 필요인데 모델에 보낼 항목이 없으면 미평가가 아니라 지금처럼 자격 결과(검토 필요)로 닫는다")
	void 자격_정보_필요이고_보낼_항목이_없으면_자격_결과() {
		gateway.overrides.put(Stage.CLASSIFICATION, r -> {
			var tree = (ObjectNode) MAPPER.readTree(classificationAnswer(data(r.userPrompt()), judgments()));
			for (JsonNode o : tree.path("officialMappings")) {
				((ObjectNode) o).put("evaluable", false);
				((ObjectNode) o).set("companyEvidence", MAPPER.createArrayNode());
			}
			return ScriptedGateway.completion(r, MAPPER.writeValueAsString(tree), MODEL);
		});

		var result = service.run(request(ratioSeed("QUALITATIVE"), estimateManifest(), JudgmentStatus.COMPANY_INFO_REQUIRED));

		assertThat(result.outcome()).isEqualTo(AssessmentResult.Outcome.REVIEW_REQUIRED);
		assertThat(result.scoring()).isNull();
		assertThat(gateway.calls).hasSize(1);
	}

	@Test
	@DisplayName("11-17: 참가 제한·원문 검토 필요는 지금처럼 채점하지 않는다")
	void 참가_제한과_원문_검토는_채점하지_않는다() {
		var restricted = service.run(request(ratioSeed("QUANTITATIVE"), estimateManifest(), JudgmentStatus.PARTICIPATION_RESTRICTED));
		assertThat(restricted.outcome()).isEqualTo(AssessmentResult.Outcome.PLAN_BLOCKED);
		gateway.calls.clear(); plans.saved.clear();
		var review = service.run(request(ratioSeed("QUANTITATIVE"), estimateManifest(), JudgmentStatus.SOURCE_REVIEW_REQUIRED));
		assertThat(review.outcome()).isEqualTo(AssessmentResult.Outcome.REVIEW_REQUIRED);
		assertThat(gateway.calls).as("분류만 부른다").hasSize(1);
	}
}

package a509.sai42.analysis.llm.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.TreeSet;
import java.util.function.Consumer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.llm.api.ScoringResponse.EvaluationStatus;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 정성 비율 채점 계약 v1(AI 11-12) 응답 해석·검증. AI 표본({@code contracts/qualitative-ratio-v1/}, ai-lab 원본 그대로)과
 * AI 참조 구현 contract.py의 거절 규칙을 BE3 해석기가 똑같이 따르는지 본다. 거절은 평가 불가·0점으로 바뀌지 않고 실패다.
 */
class QualitativeRatioContractTest {

	static final JsonMapper JSON = new JsonMapper();
	static final String A = "10000000-0000-4000-8000-00000000000a", B = "10000000-0000-4000-8000-00000000000b", C = "10000000-0000-4000-8000-00000000000c";

	static JsonNode resource(String name) {
		try (var in = QualitativeRatioContractTest.class.getResourceAsStream("/contracts/qualitative-ratio-v1/" + name)) {
			return JSON.readTree(in.readAllBytes());
		} catch (java.io.IOException e) {
			throw new IllegalStateException(e);
		}
	}

	static ObjectNode request() { return (ObjectNode) resource("mixed-request.json"); }
	static ObjectNode response() { return (ObjectNode) resource("mixed-response.json"); }

	@Test
	@DisplayName("AI 표본: 75%·평가 불가·0%가 BE3 계산 15점·null·0점이 되고, scenario.json의 반올림 전 기대값과 같다")
	void 표본_응답은_배점_곱_비율로_계산된다() {
		var parsed = QualitativeRatioContract.parse(request(), response().toString());
		var scenario = resource("scenario.json").path("expectedUnroundedPointsByItem");
		var byRef = new java.util.HashMap<String, a509.sai42.analysis.llm.api.ScoringResponse.ItemScore>();
		parsed.officialScores().forEach(s -> byRef.put(s.itemRef(), s));
		// scenario.json의 키 10·11·12는 itemRef 끝자리(0a·0b·0c, 16진수)다
		assertThat(byRef.get(A).score()).isEqualByComparingTo(scenario.path("10").asString());
		assertThat(byRef.get(B).score()).isNull();
		assertThat(scenario.path("11").isNull()).isTrue();
		assertThat(byRef.get(B).status()).as("평가 불가는 0점이 아니다").isEqualTo(EvaluationStatus.NOT_EVALUABLE);
		assertThat(byRef.get(C).score()).isEqualByComparingTo(scenario.path("12").asString());
		assertThat(byRef.get(C).status()).isEqualTo(EvaluationStatus.EVALUATED);
		assertThat(parsed.bonusScores()).isEmpty();
		assertThat(parsed.recommendationSummary()).isNull();
		assertThat(parsed.inputLimitations()).hasSize(1);
		assertThat(resource("scenario.json").path("notEvaluableMustNotBecomeZero").asBoolean()).isTrue();
	}

	@Test
	@DisplayName("점수 계산: 배점 × 비율 ÷ 100, 소수 둘째 자리 HALF_UP, 지수 표기 없음")
	void 점수_계산_규칙() {
		assertThat(QualitativeRatioContract.points(new BigDecimal("20"), 75)).isEqualByComparingTo("15");
		assertThat(QualitativeRatioContract.points(new BigDecimal("10"), 0)).isEqualByComparingTo("0");
		assertThat(QualitativeRatioContract.points(new BigDecimal("7.5"), 25)).isEqualByComparingTo("1.88");
		assertThat(QualitativeRatioContract.points(new BigDecimal("0.03"), 50)).isEqualByComparingTo("0.02");
		assertThat(QualitativeRatioContract.points(new BigDecimal("100"), 100).toString()).isEqualTo("100");
		assertThat(QualitativeRatioContract.points(new BigDecimal("12.50"), 50).toString()).isEqualTo("6.25");
		assertThatThrownBy(() -> QualitativeRatioContract.points(BigDecimal.TEN, 30)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	@DisplayName("AI 표본 요청은 요청 검사를 통과하고, 근거 text가 바뀌면 해시 불일치로 거절된다")
	void 요청_검사() {
		QualitativeRatioContract.validateRequest(request());
		var changed = request();
		((ObjectNode) changed.withArray("officialItems").get(0).withArray("allowedEvidence").get(0)).put("text", "다른 본문");
		assertThatThrownBy(() -> QualitativeRatioContract.validateRequest(changed)).isInstanceOf(AssessmentFailure.class)
			.hasMessageContaining("EVIDENCE_TEXT_HASH_MISMATCH");
		var duplicated = request();
		duplicated.withArray("officialItems").add(duplicated.withArray("officialItems").get(0).deepCopy());
		assertThatThrownBy(() -> QualitativeRatioContract.validateRequest(duplicated)).hasMessageContaining("DUPLICATE_ITEM");
		var bonus = request();
		bonus.withArray("bonusItems").addObject();
		assertThatThrownBy(() -> QualitativeRatioContract.validateRequest(bonus)).isInstanceOf(AssessmentFailure.class);
		var quantitative = request();
		((ObjectNode) quantitative.withArray("officialItems").get(0)).put("method", "QUANTITATIVE");
		assertThatThrownBy(() -> QualitativeRatioContract.validateRequest(quantitative)).isInstanceOf(AssessmentFailure.class);
	}

	// ---- 거절 규칙(contract.py parse_response) ----

	@Test void 중복_JSON_키는_거절한다() {
		String text = response().toString().replaceFirst("\"schemaVersion\":", "\"planHash\":\"" + "a".repeat(64) + "\",\"schemaVersion\":");
		rejects(text, AssessmentFailure.Kind.MALFORMED);
	}

	@Test void JSON이_아니거나_뒤에_토큰이_있거나_NaN이면_거절한다() {
		rejects("not json", AssessmentFailure.Kind.MALFORMED);
		rejects(response().toString() + " {}", AssessmentFailure.Kind.MALFORMED);
		rejects(response().toString().replace("\"ratioPercent\":75", "\"ratioPercent\":NaN"), AssessmentFailure.Kind.MALFORMED);
		rejects("```json\n" + response() + "\n```", AssessmentFailure.Kind.MALFORMED);
	}

	@Test void 상태와_비율_조합이_틀리면_거절한다() {
		rejects(score(0, s -> s.putNull("ratioPercent")), AssessmentFailure.Kind.MALFORMED);
		rejects(score(1, s -> s.put("ratioPercent", 0)), AssessmentFailure.Kind.MALFORMED);
		rejects(score(0, s -> s.put("ratioPercent", 30)), AssessmentFailure.Kind.MALFORMED);
		rejects(score(0, s -> s.put("ratioPercent", new BigDecimal("75.0"))), AssessmentFailure.Kind.MALFORMED);
		rejects(score(0, s -> s.put("ratioPercent", true)), AssessmentFailure.Kind.MALFORMED);
		rejects(score(0, s -> s.put("reasonCode", "EVIDENCE_CONFLICT")), AssessmentFailure.Kind.MALFORMED);
		rejects(score(1, s -> s.put("reasonCode", "RUBRIC_MATCH")), AssessmentFailure.Kind.MALFORMED);
		rejects(score(1, s -> s.put("status", "NOT_SCORED")), AssessmentFailure.Kind.MALFORMED);
		rejects(score(0, s -> s.withArray("evidence").removeAll()), AssessmentFailure.Kind.MALFORMED);
	}

	@Test void 점수_칸이나_모르는_칸이_있으면_거절한다() {
		rejects(score(0, s -> s.put("score", 15)), AssessmentFailure.Kind.MALFORMED);
		rejects(root(r -> r.put("total", 15)), AssessmentFailure.Kind.MALFORMED);
		rejects(root(r -> r.remove("inputLimitations")), AssessmentFailure.Kind.MALFORMED);
		rejects(root(r -> r.withArray("bonusScores").addObject()), AssessmentFailure.Kind.MALFORMED);
	}

	@Test void 버전이_다르면_거절한다() {
		rejects(root(r -> r.put("schemaVersion", "scoring-response-v2")), AssessmentFailure.Kind.MALFORMED);
		rejects(root(r -> r.put("promptVersion", "scoring-v5")), AssessmentFailure.Kind.MALFORMED);
		rejects(root(r -> r.put("rubricVersion", "assessment-rubric-v1")), AssessmentFailure.Kind.MALFORMED);
	}

	@Test void 요청_ID나_계획_해시가_다르면_거절한다() {
		rejects(root(r -> r.put("scoringRequestId", "10000000-0000-4000-8000-0000000000ff")), AssessmentFailure.Kind.VALIDATION);
		rejects(root(r -> r.put("planHash", "b".repeat(64))), AssessmentFailure.Kind.VALIDATION);
	}

	@Test void 항목이_추가_누락_중복되면_거절한다() {
		rejects(root(r -> ((ObjectNode) r.withArray("officialScores").addObject().setAll((ObjectNode) r.withArray("officialScores").get(1).deepCopy()))
			.put("itemRef", "10000000-0000-4000-8000-0000000000dd")), AssessmentFailure.Kind.VALIDATION);
		rejects(root(r -> r.withArray("officialScores").remove(2)), AssessmentFailure.Kind.VALIDATION);
		rejects(root(r -> r.withArray("officialScores").set(2, r.withArray("officialScores").get(1).deepCopy())), AssessmentFailure.Kind.VALIDATION);
	}

	@Test void 다른_항목의_근거나_해시가_바뀐_근거는_거절한다() {
		// 항목 A가 항목 C의 회사 근거를 인용
		JsonNode other = response().path("officialScores").path(2).path("evidence").path(0).deepCopy();
		rejects(score(0, s -> s.withArray("evidence").set(0, other)), AssessmentFailure.Kind.VALIDATION);
		rejects(score(0, s -> ((ObjectNode) s.withArray("evidence").get(0)).put("textSha256", "0".repeat(64))), AssessmentFailure.Kind.VALIDATION);
		rejects(score(0, s -> s.withArray("evidence").add(s.withArray("evidence").get(0).deepCopy())), AssessmentFailure.Kind.VALIDATION);
		rejects(score(0, s -> ((ObjectNode) s.withArray("evidence").get(0)).put("domain", "NOTICE")), AssessmentFailure.Kind.MALFORMED);
	}

	@Test void 사용_가능하지_않은_회사_근거로는_평가할_수_없다() {
		var request = request();
		((ObjectNode) request.withArray("officialItems").get(0).withArray("allowedEvidence").get(0)).put("evidenceStatus", "CONFLICT");
		assertThatThrownBy(() -> QualitativeRatioContract.parse(request, response().toString())).isInstanceOf(AssessmentFailure.class)
			.hasMessageContaining("EVALUATED_REQUIRES_USABLE_COMPANY_EVIDENCE");
	}

	@Test void 추천_이유는_양수_비율_항목이_인용한_근거만_쓴다() {
		JsonNode positive = response().path("officialScores").path(0).path("evidence").path(0).deepCopy();
		JsonNode zero = response().path("officialScores").path(2).path("evidence").path(0).deepCopy();
		var ok = QualitativeRatioContract.parse(request(), summary(positive).toString());
		assertThat(ok.recommendationSummary()).isNotNull();
		assertThat(ok.recommendationSummary().evidence()).hasSize(1);
		rejects(summary(zero).toString(), AssessmentFailure.Kind.VALIDATION);
		var tooLong = summary(positive);
		((ObjectNode) tooLong.path("recommendationSummary")).put("text", "가".repeat(81));
		rejects(tooLong.toString(), AssessmentFailure.Kind.MALFORMED);
		var duplicated = summary(positive);
		((ObjectNode) duplicated.path("recommendationSummary")).withArray("evidence").add(positive.deepCopy());
		rejects(duplicated.toString(), AssessmentFailure.Kind.VALIDATION);
	}

	@Test
	@DisplayName("BE3가 만든 요청 DATA의 칸이 request.schema.json의 필수 칸과 정확히 같다(추가 칸 없음)")
	void 요청_모양은_스키마와_같다() {
		var schema = resource("request.schema.json");
		var data = request();
		assertThat(names(data)).isEqualTo(required(schema));
		var item = schema.path("properties").path("officialItems").path("items");
		assertThat(names(data.path("officialItems").path(0))).isEqualTo(required(item));
		assertThat(names(data.path("officialItems").path(0).path("noticeEvidence").path(0)))
			.isEqualTo(required(item.path("properties").path("noticeEvidence").path("items")));
		assertThat(names(data.path("officialItems").path(0).path("allowedEvidence").path(0)))
			.isEqualTo(required(item.path("properties").path("allowedEvidence").path("items")));
		var response = resource("response.schema.json");
		assertThat(names(response())).isEqualTo(required(response));
		assertThat(names(response().path("officialScores").path(0)))
			.isEqualTo(required(response.path("properties").path("officialScores").path("items")));
	}

	static TreeSet<String> names(JsonNode node) { return new TreeSet<>(node.propertyNames()); }

	static TreeSet<String> required(JsonNode schema) {
		var out = new TreeSet<String>();
		schema.path("required").forEach(n -> out.add(n.asString()));
		assertThat(out).isEqualTo(new TreeSet<>(schema.path("properties").propertyNames()));
		return out;
	}

	static ObjectNode summary(JsonNode ref) {
		var r = response();
		var s = r.putObject("recommendationSummary");
		s.put("text", "운영 대응 경험을 직접 수행한 기록이 있습니다.");
		s.putArray("evidence").add(ref.deepCopy());
		return r;
	}

	static String score(int index, Consumer<ObjectNode> change) {
		var r = response();
		change.accept((ObjectNode) r.withArray("officialScores").get(index));
		return r.toString();
	}

	static String root(Consumer<ObjectNode> change) {
		var r = response();
		change.accept(r);
		return r.toString();
	}

	static void rejects(String text, AssessmentFailure.Kind kind) {
		assertThatThrownBy(() -> QualitativeRatioContract.parse(request(), text)).isInstanceOfSatisfying(AssessmentFailure.class,
			f -> {
				assertThat(f.kind()).isEqualTo(kind);
				assertThat(f.stage()).isEqualTo(AssessmentFailure.Stage.SCORING);
			});
	}

}

package a509.sai42.analysis.eligibility.comparison;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import a509.sai42.analysis.eligibility.ServerEligibilityJudgments;
import a509.sai42.analysis.input.NoticeFixedInputSource.EligibilityRule;
import a509.sai42.analysis.input.NoticeFixedInputSource.NoticeDates;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.company.api.PerformanceRecord;

/**
 * AI 합성 FINAL 표본(v5.1 / postprocess v3, 11-12 수령, `contracts/be3-comparison-v51`) 대조.
 * 15개 조건 사례의 저장 매핑({@code predicate_json.comparison}·{@code required_value_json})을 BE2 어댑터 규칙대로 010 규칙으로 만들고,
 * 26개 합성 기업·기준일 시나리오를 운영 판정 경로({@link ServerEligibilityJudgments})로 돌려 AI가 BE3 소스에서 도출한 예상값과 맞춘다.
 * <ul>
 *   <li>해석: {@link ComparisonCondition#parse}의 지원 여부·미지원 사유</li>
 *   <li>판정: 상태·사유 코드·기준일·끝 기준일·실적 기간 시작일, 미지원이면 사유 문자열</li>
 * </ul>
 * 표본은 합성이고 사람 검수 정답이 아니다(AI_DRAFT). 이 시험은 "AI가 읽은 BE3 규칙 = 실제 BE3 실행"을 고정한다.
 */
class V51SyntheticFinalComparisonTest {

	static final JsonMapper JSON = new JsonMapper();
	static final String PATH = "/contracts/be3-comparison-v51/be3-comparison-fixtures-v51.json";

	static JsonNode fixtures() throws Exception {
		try (InputStream in = V51SyntheticFinalComparisonTest.class.getResourceAsStream(PATH)) {
			return JSON.readTree(in);
		}
	}

	/** BE2 어댑터 규칙: comparison이 객체가 아니면 null, required_value_json 원문 그대로. */
	static EligibilityRule rule(JsonNode testCase) {
		JsonNode comparison = testCase.path("predicate_json").get("comparison");
		return new EligibilityRule(UUID.randomUUID(), null, "CONDITION", null, true, testCase.path("expectedRequirementKo").asString(""),
			"ALL", comparison != null && comparison.isObject() ? comparison : null, testCase.get("required_value_json"),
			"postprocess/v3", "v5.1", List.of());
	}

	static Stream<Arguments> scenarios() throws Exception {
		List<Arguments> found = new ArrayList<>();
		for (JsonNode testCase : fixtures().path("cases")) {
			for (JsonNode scenario : testCase.path("scenarios")) {
				found.add(Arguments.of(testCase.path("id").asString() + "/" + scenario.path("id").asString(), testCase, scenario));
			}
		}
		return found.stream();
	}

	@Test
	void 표본_메타와_개수가_수령본과_같다() throws Exception {
		var root = fixtures();
		assertThat(root.path("profile").asString()).isEqualTo("v5.1");
		assertThat(root.path("postprocessSchemaVersion").asString()).isEqualTo("postprocess/v3");
		assertThat(root.path("dictionaryVersion").asString()).as("인증 사전 버전이 판정기와 같다").isEqualTo(CertificationJudge.CERTIFICATION_DICTIONARY_VERSION);
		assertThat(root.path("synthetic").asBoolean()).isTrue();
		assertThat(root.path("cases")).hasSize(root.path("caseCount").asInt()).hasSize(15);
		assertThat(scenarios().count()).isEqualTo(root.path("scenarioCount").asLong()).isEqualTo(26);
	}

	@Test
	void 해석_기대값이_실제_해석과_같다() throws Exception {
		for (JsonNode testCase : fixtures().path("cases")) {
			var rule = rule(testCase);
			var parsed = ComparisonCondition.parse(rule.comparison(), rule.requiredValue());
			var expected = testCase.path("expectedInterpretation");
			assertThat(parsed.supported()).as(testCase.path("id").asString()).isEqualTo(expected.path("supported").asBoolean());
			if (!parsed.supported()) {
				assertThat(parsed.unsupported()).as(testCase.path("id").asString()).isEqualTo(expected.path("unsupportedReason").asString());
			}
		}
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("scenarios")
	void 판정_기대값이_운영_판정_경로와_같다(String name, JsonNode testCase, JsonNode scenario) throws Exception {
		var company = scenario.path("company");
		List<PerformanceRecord> performance = new ArrayList<>();
		for (JsonNode record : company.path("performanceRecords")) performance.add(JSON.treeToValue(record, PerformanceRecord.class));
		List<CertificationJudge.CompanyCertification> certifications = new ArrayList<>();
		for (JsonNode cert : company.path("certifications")) certifications.add(JSON.treeToValue(cert, CertificationJudge.CompanyCertification.class));
		var dates = JSON.treeToValue(scenario.path("noticeDates"), NoticeDates.class);
		var inputs = new ServerEligibilityJudgments.Inputs(performance, certifications, company.path("companySize").asString(null),
			company.path("sizeMemberInput").asBoolean(), dates, DataBasis.valueOf(company.path("dataBasis").asString()), null);

		var rule = rule(testCase);
		var result = new ServerEligibilityJudgments().judge(List.of(rule), inputs);
		var leaf = result.leaves().get(rule.ruleId());
		var expected = scenario.path("expected");

		assertThat(leaf.status().name()).as(name + " 상태").isEqualTo(expected.path("status").asString());
		assertThat(leaf.reasonCode()).as(name + " 사유").isEqualTo(expected.path("reasonCode").asString());
		assertThat(leaf.detail().get("referenceDate")).as(name + " 기준일").isEqualTo(expected.path("referenceDate").asString(null));
		assertThat(leaf.detail().get("endReferenceDate")).as(name + " 끝 기준일").isEqualTo(expected.path("endReferenceDate").asString(null));
		assertThat(leaf.detail().get("windowStart")).as(name + " 실적 기간 시작").isEqualTo(expected.path("windowStart").asString(null));
		if ("COMPARISON_UNSUPPORTED".equals(leaf.reasonCode())) {
			assertThat(leaf.detail().get("unsupported")).as(name + " 미지원 사유").isEqualTo(expected.path("interpretationKo").asString());
		}
		// 잎 하나짜리 트리라 요약 = 잎 판정
		assertThat(result.outcome().summary().name()).as(name + " 요약").isEqualTo(expected.path("status").asString());
	}
}

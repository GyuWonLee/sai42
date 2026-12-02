package a509.sai42.notice.structuring;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import a509.sai42.notice.structuring.PostprocessRequest.Extraction;
import a509.sai42.notice.structuring.PostprocessResponseValidator.Phase;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * AI v3 전달 표본(AI 11-12 검증본: 18사례, 단계별 request/response 54쌍, major 3 스펙)을 BE2 검사기로 그대로 재생한다.
 * 지문(resultId·내용 SHA)·다음 모델 요청 송신 SHA를 다시 계산해 AI 값과 같아야 하고, 요약·공동실적 조건 해석이 표본 기대값과 같아야 한다.
 * 실제 AI·GMS 호출 없음.
 *
 * <p>표본에 없는 것: 공동실적 CONDITIONAL 조건 검사 실패를 OTHER로 바꾼 응답. AI 현재 구현은 그 경우 영역 INVALID(tree=null)로
 * 보낸다(coverage.json missingKo) — BE2는 그 응답도 받되 자격 영역은 INVALID로 막힌다.</p>
 */
class PostprocessV3SampleContractTest {

	private static final String BASE = "/contracts/ai-structuring-v3/";
	private static final JsonMapper JSON = JsonMapper.builder().build();
	private static final List<String> PHASES = List.of("01-preparing-stage1", "02-preparing-stage2", "03-final");
	private final PostprocessResponseValidator validator = new PostprocessResponseValidator(JSON);

	static Stream<String> cases() throws IOException {
		List<String> names = new ArrayList<>();
		read("coverage.json").path("cases").forEach(c -> names.add(c.path("case").asString()));
		return names.stream();
	}

	@Test
	void 표본은_18사례_54쌍이고_합성_데이터다() throws IOException {
		JsonNode coverage = read("coverage.json");
		assertThat(coverage.path("synthetic").asBoolean()).isTrue();
		assertThat(coverage.path("paidCalls").asInt()).isZero();
		assertThat(coverage.path("cases").size()).isEqualTo(18);
		assertThat(coverage.path("postprocessPairs").asInt()).isEqualTo(54);
	}

	@ParameterizedTest
	@MethodSource("cases")
	void 사례의_세_단계를_검증하고_지문과_요약_공동실적_조건이_AI_기대값과_같다(String name) throws IOException {
		JsonNode expected = expected(name);
		for (String phase : PHASES) {
			String dir = "cases/" + name + "/" + phase + "/";
			PostprocessRequest request = JSON.treeToValue(read(dir + "request.json"), PostprocessRequest.class);
			JsonNode response = read(dir + "response.json");
			assertThat(request.postprocessSchemaMajor()).as(dir).isEqualTo(3);
			assertThat(request.extraction().profile()).as(dir).isEqualTo("v5");
			assertThat(response.path("postprocessSchemaVersion").asString()).as(dir).isEqualTo("postprocess/v3");

			var validated = validator.validate(request, response);

			if (phase.equals("03-final")) {
				assertThat(validated.phase()).as(dir).isEqualTo(Phase.FINAL);
				assertThat(validated.resultId()).as(dir).hasToString(expected.path("resultId").asString());
				assertThat(validated.resultContentSha256()).as(dir).isEqualTo(expected.path("resultContentSha256").asString());
				assertThat(PostprocessResultStore.processorVersion(request, response)).as(dir)
					.startsWith("v5|notice-structure-0.2|seg-v2|")
					.contains("|transmissionPolicyVersion=transmission-ko-1.0");
				checkSummary(dir, response, expected);
				checkJointPerformance(dir, response, expected);
			} else {
				assertThat(validated.phase()).as(dir).isEqualTo(Phase.PREPARING);
				StructuringModelRequest model = StructuringModelRequest.prepare(validated.nextModelRequest());
				assertThat(model.stage()).as(dir).isEqualTo(phase.endsWith("stage1") ? "stage1" : "stage2");
				assertThat(model.sendSha256()).as(dir)
					.isEqualTo(validated.nextModelRequest().get("wireRequestSha256").asString());
			}
		}
	}

	@Test
	void major_3_스펙을_받아_표본_요청과_같은_추출_버전으로_요청한다() throws IOException {
		JsonNode spec = read("spec/response.json");
		assertThat(spec.path("extraction").path("requiredSchemaMajor").asInt()).isEqualTo(3);

		Extraction extraction = AiSpecExtractionSource.parse(spec).orElseThrow();

		assertThat(extraction.schemaMajor()).isEqualTo(3);
		PostprocessRequest sample = JSON.treeToValue(read("cases/joint-normal/03-final/request.json"), PostprocessRequest.class);
		assertThat(extraction).isEqualTo(new Extraction(sample.extraction().profile(), sample.extraction().schemaVersion(),
			sample.extraction().segmentationVersion(), sample.extraction().stage1PromptVersion(),
			sample.extraction().stage2PromptVersion(), 3));
	}

	/** 요약: AI_DRAFT는 문장(앞뒤 공백 제거·100자 이내, 개행은 원문 그대로), INVALID는 문장 없이 상태만. */
	private static void checkSummary(String dir, JsonNode response, JsonNode expected) {
		ResultSummary summary = ResultSummary.from(response);
		assertThat(summary).as(dir).isNotNull();
		assertThat(summary.status()).as(dir).isEqualTo(expected.path("summaryStatus").asString());
		if (ResultSummary.AI_DRAFT.equals(summary.status())) {
			assertThat(summary.text()).as(dir).isEqualTo(expected.path("summaryText").asString().strip());
			assertThat(summary.text().codePointCount(0, summary.text().length())).isLessThanOrEqualTo(100);
		} else {
			assertThat(summary.text()).as(dir).isNull();
		}
	}

	/**
	 * 공동실적: 트리가 있으면 노드의 jointPerformance가 기대값과 같고 CONDITIONAL은 조건(문장·노드 근거 안의 키)이 있다(검사기 통과로 확인됨).
	 * 조건 검사 실패 사례(joint-missing·joint-unverified·joint-wrong-evidence)와 공통 무결성 오류는 AI가 트리 없이 INVALID로 보낸다.
	 */
	private static void checkJointPerformance(String dir, JsonNode response, JsonNode expected) {
		JsonNode tree = response.path("eligibilityTree");
		String status = expected.path("treeStatus").asString();
		assertThat(tree.path("status").asString()).as(dir).isEqualTo(status);
		if ("INVALID".equals(status)) {
			assertThat(tree.path("tree").isNull() || tree.path("tree").isMissingNode()).as(dir).isTrue();
			return;
		}
		List<String> joint = new ArrayList<>();
		for (JsonNode node : tree.path("tree").path("nodes")) {
			JsonNode comparison = node.path("comparison");
			if (!comparison.isObject() || !"PERFORMANCE".equals(comparison.path("subject").asString())) {
				continue;
			}
			JsonNode value = comparison.path("jointPerformance");
			joint.add(value.isString() ? value.asString() : null);
			if ("CONDITIONAL".equals(value.asString(null))) {
				assertThat(comparison.path("jointPerformanceCondition").path("text").asString()).as(dir).isNotBlank();
			}
		}
		List<String> expectedJoint = new ArrayList<>();
		expected.path("jointPerformance").forEach(v -> expectedJoint.add(v.isString() ? v.asString() : null));
		// 기대값이 [null]이면 실적 노드가 없어야 하고, 그 밖엔 항상 대조한다(실적 노드가 빠지는 회귀도 잡는다, BE3 P3)
		if (expectedJoint.equals(java.util.Collections.singletonList(null))) {
			assertThat(joint).as(dir).isEmpty();
		} else {
			assertThat(joint).as(dir).isEqualTo(expectedJoint);
		}
	}

	private static JsonNode expected(String name) throws IOException {
		for (JsonNode c : read("coverage.json").path("cases")) {
			if (name.equals(c.path("case").asString())) {
				return c;
			}
		}
		throw new AssertionError(name);
	}

	private static JsonNode read(String name) throws IOException {
		try (InputStream in = Objects.requireNonNull(PostprocessV3SampleContractTest.class.getResourceAsStream(BASE + name),
			name)) {
			return JSON.readTree(in);
		}
	}
}

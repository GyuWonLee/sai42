package a509.sai42.notice.structuring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Objects;

import org.junit.jupiter.api.Test;

import a509.sai42.notice.structuring.PostprocessResponseValidator.Rejected;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 010 postprocess/v3(AI 11-12 계약 초안·최종 기준) BE2 수용: 요청 major 3 ↔ 응답 postprocess/v3, v2 검사 그대로 적용,
 * 공동실적 조건 검사. 실제 v3 전체 표본이 오기 전이라 v2 계약 표본을 v3 머리로 바꿔 다시 서명한 응답으로 확인한다.
 */
class PostprocessV3ContractTest {

	private static final String BASE = "/contracts/ai-structuring-v2/";
	private static final JsonMapper JSON = JsonMapper.builder().build();
	private final PostprocessResponseValidator validator = new PostprocessResponseValidator(JSON);

	@Test
	void major_3_요청은_postprocess_v3_응답만_받고_major_2_요청은_지금처럼_v2만_받는다() throws IOException {
		PostprocessRequest v2Request = JSON.treeToValue(read("normal/03.request.json"), PostprocessRequest.class);
		PostprocessRequest v3Request = withMajor(v2Request, 3);
		ObjectNode v3Final = resign(asVersion((ObjectNode) read("normal/03.response.json"), "postprocess/v3"));

		var validated = validator.validate(v3Request, v3Final);
		assertThat(validated.phase()).isEqualTo(PostprocessResponseValidator.Phase.FINAL);

		// 시도별 major 보존: v2로 보낸 시도에 v3 응답이 오거나 그 반대면 거절
		assertThat(code(() -> validator.validate(v2Request, v3Final))).isEqualTo("SCHEMA_VERSION_MISMATCH");
		assertThat(code(() -> validator.validate(v3Request, read("normal/03.response.json")))).isEqualTo("SCHEMA_VERSION_MISMATCH");
		// v2 시도는 그대로 처리
		assertThat(validator.validate(v2Request, read("normal/03.response.json")).phase())
			.isEqualTo(PostprocessResponseValidator.Phase.FINAL);
		// 지원하지 않는 major
		assertThat(code(() -> validator.validate(withMajor(v2Request, 4), v3Final))).isEqualTo("REQUEST_SCHEMA_MAJOR_UNSUPPORTED");
	}

	@Test
	void v3에도_v2_정책_버전_검사를_그대로_적용한다() throws IOException {
		PostprocessRequest v3Request = withMajor(JSON.treeToValue(read("normal/03.request.json"), PostprocessRequest.class), 3);
		ObjectNode response = asVersion((ObjectNode) read("normal/03.response.json"), "postprocess/v3");
		((ObjectNode) response.get("versions")).put("transmissionPolicyVersion", "transmission-ko-0.9");
		assertThat(code(() -> validator.validate(v3Request, resign(response)))).isEqualTo("POLICY_VERSION_UNSUPPORTED");
	}

	@Test
	void 공동실적_CONDITIONAL은_조건_문장과_노드_근거_안의_키가_있어야_한다() {
		// 정상: 문장 있음, 키가 노드 근거의 부분집합
		PostprocessResponseValidator.checkJointPerformanceConditions(tree(node("CONDITIONAL",
			condition("공동실적은 해당 업체 지분만 인정한다.", "E1"), "E1", "E2")));
		// 해석 불가·검사 실패는 AI가 OTHER + null로 보낸다 → 통과(영역 차단 없음)
		PostprocessResponseValidator.checkJointPerformanceConditions(tree(node("OTHER", null, "E1")));
		PostprocessResponseValidator.checkJointPerformanceConditions(tree(node(null, null, "E1")));

		// 변환되지 않은 잘못된 CONDITIONAL은 거절
		assertJointRejected(node("CONDITIONAL", null, "E1"), "JOINT_PERFORMANCE_CONDITION_INVALID");
		assertJointRejected(node("CONDITIONAL", condition("   ", "E1"), "E1"), "JOINT_PERFORMANCE_CONDITION_INVALID");
		assertJointRejected(node("CONDITIONAL", condition("지분만 인정", "E9"), "E1"), "JOINT_PERFORMANCE_CONDITION_INVALID");
		assertJointRejected(node("CONDITIONAL", condition("지분만 인정"), "E1"), "JOINT_PERFORMANCE_CONDITION_INVALID");
		// CONDITIONAL이 아닌데 조건이 붙어 오면 거절
		assertJointRejected(node("ALLOWED", condition("지분만 인정", "E1"), "E1"), "JOINT_PERFORMANCE_CONDITION_UNEXPECTED");
	}

	@Test
	void 요청_major는_스펙에서_정해지고_요청_JSON의_extraction에는_실리지_않는다() throws IOException {
		var v3 = new PostprocessRequest.Extraction("v5", "notice-structure-0.2", "seg-v2", "s1", "s2", 3);
		JsonNode wire = JSON.valueToTree(v3);
		assertThat(wire.has("schemaMajor")).isFalse();
		assertThat(wire.path("profile").asString()).isEqualTo("v5");
		// 표본 요청을 읽으면(칸 없음) 기본 major 2
		assertThat(JSON.treeToValue(read("normal/01.request.json"), PostprocessRequest.class).extraction().schemaMajor()).isEqualTo(2);
	}

	private static void assertJointRejected(ObjectNode node, String code) {
		assertThatThrownBy(() -> PostprocessResponseValidator.checkJointPerformanceConditions(tree(node)))
			.isInstanceOfSatisfying(Rejected.class, e -> {
				assertThat(e.code()).isEqualTo(code);
				assertThat(e.detail()).containsEntry("nodeId", "n1");
			});
	}

	private static ObjectNode tree(ObjectNode node) {
		ObjectNode response = JSON.createObjectNode();
		response.putObject("eligibilityTree").putObject("tree").putArray("nodes").add(node);
		return response;
	}

	private static ObjectNode node(String jointPerformance, ObjectNode condition, String... evidenceKeys) {
		ObjectNode node = JSON.createObjectNode().put("id", "n1").put("kind", "CONDITION");
		ArrayNode keys = node.putArray("evidenceKeys");
		for (String k : evidenceKeys) {
			keys.add(k);
		}
		ObjectNode comparison = node.putObject("comparison").put("subject", "PERFORMANCE");
		if (jointPerformance == null) {
			comparison.putNull("jointPerformance");
		} else {
			comparison.put("jointPerformance", jointPerformance);
		}
		if (condition == null) {
			comparison.putNull("jointPerformanceCondition");
		} else {
			comparison.set("jointPerformanceCondition", condition);
		}
		return node;
	}

	private static ObjectNode condition(String text, String... keys) {
		ObjectNode c = JSON.createObjectNode().put("text", text);
		ArrayNode arr = c.putArray("evidenceKeys");
		for (String k : keys) {
			arr.add(k);
		}
		return c;
	}

	private static PostprocessRequest withMajor(PostprocessRequest r, int major) {
		return new PostprocessRequest(r.requestId(), major, r.noticeVersionId(), r.structuringAttemptId(), r.extraction(),
			r.requestedAreas(), r.sourceScope(), r.sourceManifest(), r.blocks(), r.stages(), r.requestedInputs());
	}

	private static ObjectNode asVersion(ObjectNode response, String version) {
		response.put("postprocessSchemaVersion", version);
		return response;
	}

	/** 바뀐 본문으로 resultId·내용 SHA를 다시 계산해 넣는다. */
	private static ObjectNode resign(ObjectNode response) {
		TypeReference<LinkedHashMap<String, Object>> map = new TypeReference<>() {
		};
		response.put("resultId", PostprocessResponseValidator.resultId(JSON.convertValue(response, map)).toString());
		response.put("resultContentSha256", PostprocessResponseValidator.contentSha256(JSON.convertValue(response, map)));
		return response;
	}

	private static String code(ThrowingRunnable call) {
		try {
			call.run();
		} catch (Rejected e) {
			return e.code();
		} catch (Exception e) {
			throw new AssertionError(e);
		}
		throw new AssertionError("거절되지 않았습니다");
	}

	@FunctionalInterface
	private interface ThrowingRunnable {
		void run() throws Exception;
	}

	private static JsonNode read(String name) throws IOException {
		try (InputStream in = Objects.requireNonNull(PostprocessV3ContractTest.class.getResourceAsStream(BASE + name), name)) {
			return JSON.readTree(in);
		}
	}
}

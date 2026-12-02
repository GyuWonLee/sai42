package a509.sai42.notice.structuring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import a509.sai42.notice.structuring.PostprocessResponseValidator.Phase;
import a509.sai42.notice.structuring.PostprocessResponseValidator.Rejected;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * AI 구조화 v2 계약(AI 11-10, 표본 {@code contracts/ai-structuring-v2})을 BE2 소비 코드로 재생한다.
 * <ul>
 *   <li>요청 표본을 BE2 요청 레코드로 읽을 수 있다(major 2, v4.2).</li>
 *   <li>준비 응답: 다음 모델 요청 형식 검증 → BE가 만든 송신 바이트 SHA가 AI {@code wireRequestSha256}과 같다(Java·Python 직렬화 일치).</li>
 *   <li>FINAL 응답: 결과 지문·resultId 재계산이 맞고, 다음 모델 요청이 없다(stage2 생략 포함).</li>
 *   <li>처리 버전에 응답 정책 버전(전송 보호, 근거 저장 기준)이 들어간다.</li>
 * </ul>
 */
class PostprocessV2ContractTest {

	private static final String BASE = "/contracts/ai-structuring-v2/";
	private static final JsonMapper JSON = JsonMapper.builder().build();
	private final PostprocessResponseValidator validator = new PostprocessResponseValidator(JSON);

	@ParameterizedTest
	@CsvSource({
		"normal/01, normal/01, PREPARING, stage1",
		"normal/02, normal/02, PREPARING, stage2",
		"normal/03, normal/03, FINAL, ",
		"stage2-skip/01, stage2-skip/01, PREPARING, stage1",
		"stage2-skip/02, stage2-skip/02, FINAL, ",
		"whitespace/mixed-final, whitespace/mixed-final, FINAL, "})
	void v2_표본_응답을_검증하고_준비_응답은_AI와_같은_송신_바이트를_만든다(String requestName, String responseName, Phase phase,
		String stage) throws IOException {
		PostprocessRequest request = JSON.treeToValue(read(requestName + ".request.json"), PostprocessRequest.class);
		assertThat(request.postprocessSchemaMajor()).isEqualTo(PostprocessRequest.SCHEMA_MAJOR);
		assertThat(request.extraction().profile()).isEqualTo("v4.2");
		JsonNode response = read(responseName + ".response.json");

		var validated = validator.validate(request, response);

		assertThat(validated.phase()).isEqualTo(phase);
		if (phase == Phase.PREPARING) {
			StructuringModelRequest model = StructuringModelRequest.prepare(validated.nextModelRequest());
			assertThat(model.stage()).isEqualTo(stage);
			assertThat(model.sendSha256()).isEqualTo(validated.nextModelRequest().get("wireRequestSha256").asString());
			assertThat(model.bytes().length).isPositive().isLessThanOrEqualTo(StructuringModelRequest.MAX_REQUEST_BYTES);
		} else {
			assertThat(validated.resultId()).isNotNull();
			assertThat(validated.resultContentSha256()).isEqualTo(response.get("resultContentSha256").asString());
			assertThat(PostprocessResultStore.processorVersion(request, response))
				.contains("|transmissionPolicyVersion=transmission-ko-1.0")
				.contains("|evidenceEligibilityVersion=be2-009-btrim-1");
		}
	}

	@Test
	void major_2_요청에_v1_응답이나_다음_요청이_붙은_FINAL은_거절한다() throws IOException {
		PostprocessRequest request = JSON.treeToValue(read("normal/03.request.json"), PostprocessRequest.class);
		ObjectNode v1 = (ObjectNode) read("normal/03.response.json");
		v1.put("postprocessSchemaVersion", PostprocessResponseValidator.SCHEMA_VERSION_V1);
		assertThat(code(() -> validator.validate(request, v1))).isEqualTo("SCHEMA_VERSION_MISMATCH");

		ObjectNode finalWithNext = (ObjectNode) read("normal/03.response.json");
		finalWithNext.set("nextModelRequest", read("normal/01.response.json").get("nextModelRequest"));
		assertThat(code(() -> validator.validate(request, finalWithNext))).isEqualTo("FINAL_HAS_NEXT_MODEL_REQUEST");
	}

	@Test
	void 준비_응답의_다음_요청이_형식에_맞지_않으면_거절한다() throws IOException {
		PostprocessRequest request = JSON.treeToValue(read("normal/01.request.json"), PostprocessRequest.class);
		ObjectNode response = (ObjectNode) read("normal/01.response.json");
		((ObjectNode) response.get("nextModelRequest")).put("wireRequestSha256", "not-a-sha");
		assertThat(code(() -> validator.validate(request, response))).isEqualTo("NEXT_MODEL_REQUEST_INVALID");
	}

	@Test
	void 송신_바이트가_wire_SHA와_다르거나_store가_false가_아니면_보내지_않는다() throws IOException {
		JsonNode next = read("normal/01.response.json").get("nextModelRequest");

		ObjectNode changed = (ObjectNode) next.deepCopy();
		((ObjectNode) changed.get("request")).put("input", next.get("request").get("input").asString() + " ");
		assertThatThrownBy(() -> StructuringModelRequest.prepare(changed))
			.isInstanceOfSatisfying(StructuringModelRequest.NotSendable.class,
				e -> assertThat(e.code()).isEqualTo("WIRE_SHA_MISMATCH"));

		ObjectNode stored = (ObjectNode) next.deepCopy();
		((ObjectNode) stored.get("request")).put("store", true);
		assertThatThrownBy(() -> StructuringModelRequest.prepare(stored))
			.isInstanceOfSatisfying(StructuringModelRequest.NotSendable.class,
				e -> assertThat(e.code()).isEqualTo("STORE_NOT_FALSE"));
	}

	@ParameterizedTest
	@CsvSource({"MISSING", "NULL", "NUMBER", "OBJECT", "UNKNOWN"})
	void 다음_요청의_stage가_없거나_null이거나_문자열이_아니거나_모르는_값이면_예외_없이_거절한다(String kind) throws IOException {
		PostprocessRequest request = JSON.treeToValue(read("normal/01.request.json"), PostprocessRequest.class);
		ObjectNode response = (ObjectNode) read("normal/01.response.json");
		ObjectNode next = (ObjectNode) response.get("nextModelRequest");
		switch (kind) {
			case "MISSING" -> next.remove("stage");
			case "NULL" -> next.putNull("stage");
			case "NUMBER" -> next.put("stage", 1);
			case "OBJECT" -> next.putObject("stage");
			default -> next.put("stage", "stage3");
		}
		assertThat(code(() -> validator.validate(request, response))).isEqualTo("NEXT_MODEL_REQUEST_INVALID");
	}

	@ParameterizedTest
	@CsvSource({
		"normal/03, evidenceEligibilityVersion, ",
		"normal/03, evidenceEligibilityVersion, be2-009-isspace-1",
		"normal/03, transmissionPolicyVersion, ",
		"normal/03, transmissionPolicyVersion, transmission-ko-0.9",
		"normal/01, evidenceEligibilityVersion, "})
	void v2_응답의_정책_버전이_빠지거나_지원하지_않는_값이면_지문이_맞아도_거절한다(String name, String field, String value)
		throws IOException {
		PostprocessRequest request = JSON.treeToValue(read(name + ".request.json"), PostprocessRequest.class);
		ObjectNode response = (ObjectNode) read(name + ".response.json");
		ObjectNode versions = (ObjectNode) response.get("versions");
		if (value == null) {
			versions.remove(field);
		} else {
			versions.put(field, value);
		}
		// 지문도 바뀐 본문으로 다시 계산해 넣는다(잘못된 정책으로 자체 지문을 계산한 응답을 흉내 냄)
		if (response.has("resultContentSha256")) {
			var body = JSON.convertValue(response, new tools.jackson.core.type.TypeReference<java.util.LinkedHashMap<String, Object>>() {
			});
			response.put("resultContentSha256", PostprocessResponseValidator.contentSha256(body));
		}
		assertThatThrownBy(() -> validator.validate(request, response))
			.isInstanceOfSatisfying(Rejected.class, e -> {
				assertThat(e.code()).isEqualTo("POLICY_VERSION_UNSUPPORTED");
				assertThat(e.detail()).containsKey(field);
			});
	}

	@Test
	void 검증한_송신_바이트는_꺼내서_바꿔도_객체의_바이트와_SHA가_그대로다() throws IOException {
		StructuringModelRequest model = StructuringModelRequest.prepare(read("normal/01.response.json").get("nextModelRequest"));
		byte[] copy = model.bytes();
		copy[0] = (byte) (copy[0] + 1);
		assertThat(model.bytes()).isNotEqualTo(copy);
		assertThat(StructuringModelRequest.sha256(model.bytes())).isEqualTo(model.sendSha256())
			.isEqualTo(model.wireRequestSha256());
		// 검증 없는 생성 경로가 없다(공개 생성자 없음)
		assertThat(StructuringModelRequest.class.getConstructors()).isEmpty();
	}

	@Test
	void AI_422_거절_본문은_재시도하지_않는_오류_코드로_온다() throws IOException {
		JsonNode mismatch = read("rejected/01.response.json");
		assertThat(mismatch.at("/error/code").asString()).isEqualTo("MODEL_REQUEST_MISMATCH");
		assertThat(mismatch.at("/error/retryable").asBoolean()).isFalse();
		JsonNode legacy = read("legacy-rejected/01.response.json");
		assertThat(legacy.at("/error/code").asString()).isEqualTo("SECURE_CONTRACT_REQUIRED");
		assertThat(legacy.at("/error/retryable").asBoolean()).isFalse();
	}

	private static String code(Runnable call) {
		try {
			call.run();
		} catch (Rejected e) {
			return e.code();
		}
		throw new AssertionError("거절되지 않았습니다");
	}

	private static JsonNode read(String name) throws IOException {
		try (InputStream in = Objects.requireNonNull(PostprocessV2ContractTest.class.getResourceAsStream(BASE + name), name)) {
			return JSON.readTree(in);
		}
	}
}

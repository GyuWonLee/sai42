package a509.sai42.analysis.taskfit.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.InputStream;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import a509.sai42.analysis.taskfit.TaskRelevance;
import a509.sai42.analysis.taskfit.integration.TaskMatchClient.Project;
import a509.sai42.analysis.taskfit.integration.TaskMatchClient.Request;
import a509.sai42.analysis.taskfit.integration.TaskMatchClient.Task;
import a509.sai42.common.domain.DataBasis;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * AI 9.6 {@code task-match-1.0} 공유 표본(작업286, 11-09, 합성) 재생. 실 GMS 응답이 아니다.
 * 01~03 정상(직접·근거 없음·비교 불가), 04~07 업무 거절(과업 집합·근거 범위), 08~10 잘림·거절·추출 실패.
 */
class TaskMatchWireContractTest {

	final JsonMapper json = new JsonMapper();
	final TaskMatchWire wire = new TaskMatchWire(json);
	final TaskMatchResponseValidator validator = new TaskMatchResponseValidator();

	JsonNode read(String path) throws Exception {
		try (InputStream in = getClass().getResourceAsStream("/contracts/ai-task-match/" + path)) {
			return json.readTree(in);
		}
	}


	static final String WIRE_SHA = "a".repeat(64);

	/** 1.2 인계 표본(AI 11-10, task-match-1.2). */
	JsonNode read12(String path) throws Exception {
		try (InputStream in = getClass().getResourceAsStream("/contracts/ai-task-match-1.2/" + path)) {
			return json.readTree(in);
		}
	}

	byte[] bytes12(String path) throws Exception {
		try (InputStream in = getClass().getResourceAsStream("/contracts/ai-task-match-1.2/" + path)) {
			return in.readAllBytes();
		}
	}

	/**
	 * 11-09 1.0 표본(검증·거절 사례)을 1.2 형식으로 바꾼다. 응답 판정 규칙은 버전과 무관해 그대로 재사용한다:
	 * 요청은 과업마다 evidenceSource=ADOPTED_013·evidenceFallbackReason=null, 응답은 schemaVersion 1.2와 송신 지문을 단다.
	 */
	JsonNode as12(JsonNode node) {
		var copy = (tools.jackson.databind.node.ObjectNode) node.deepCopy();
		if (copy.has("schemaVersion")) copy.put("schemaVersion", TaskMatchWire.SCHEMA_VERSION);
		if (copy.has("fixedInput")) {
			var fixed = (tools.jackson.databind.node.ObjectNode) copy.get("fixedInput");
			fixed.get("tasks").forEach(t -> ((tools.jackson.databind.node.ObjectNode) t).put("evidenceSource", "ADOPTED_013"));
			fixed.putNull("evidenceFallbackReason");
		}
		if (copy.has("matches")) copy.put("wireRequestSha256", WIRE_SHA);
		return copy;
	}

	/** 실제로 보내는 바이트로 비교한다(트리의 정수 노드 종류 차이는 wire에 나타나지 않는다). */
	JsonNode wired(JsonNode built) {
		return json.readTree(json.writeValueAsString(built));
	}

	/** 표본 fixedInput → BE3 소비 요청. 다시 wire로 바꾸면 같은 JSON이어야 한다. */
	Request request(JsonNode fixed) {
		List<Task> tasks = new ArrayList<>();
		for (JsonNode t : fixed.get("tasks"))
			tasks.add(new Task(UUID.fromString(t.get("id").asString()), t.get("text").asString(), ids(t.get("noticeEvidenceIds")),
				t.has("evidenceSource") ? TaskMatchClient.EvidenceSource.valueOf(t.get("evidenceSource").asString())
					: TaskMatchClient.EvidenceSource.ADOPTED_013));
		List<Project> projects = new ArrayList<>();
		for (JsonNode p : fixed.get("projects"))
			projects.add(new Project(UUID.fromString(p.get("id").asString()), p.get("title").asString(), p.get("description").asString(),
				p.get("sourceType").asString(), ids(p.get("companyEvidenceIds"))));
		return new Request(UUID.fromString(fixed.get("companyId").asString()), DataBasis.valueOf(fixed.get("dataBasis").asString()),
			UUID.fromString(fixed.get("profileRevisionId").asString()), fixed.get("companyProfileVersion").asLong(),
			UUID.fromString(fixed.get("noticeVersionId").asString()), tasks, projects, fixed.get("companyComparisonCompleted").asBoolean(),
			fixed.path("evidenceFallbackReason").isString() ? fixed.get("evidenceFallbackReason").asString() : null);
	}

	static LinkedHashSet<UUID> ids(JsonNode array) {
		var ids = new LinkedHashSet<UUID>();
		array.forEach(id -> ids.add(UUID.fromString(id.asString())));
		return ids;
	}

	@Test
	void 준비_요청과_응답이_공유_표본과_같고_원장_고정값을_꺼낸다() throws Exception {
		JsonNode expected = read12("fixtures/adopted/prepare.request.json");
		Request request = request(expected.get("fixedInput"));
		assertThat(wired(wire.prepareRequest("synthetic-evidence-323", "synthetic-model", request))).isEqualTo(expected);

		var prepared = wire.prepared(read12("fixtures/adopted/prepare.response.json"));
		assertThat(prepared.promptVersion()).isEqualTo("task-match-prompt-1.2-secure1");
		assertThat(prepared.modelRequestSha256()).hasSize(64);
		assertThat(prepared.modelRequest().get("response_format").get("type").asString()).isEqualTo("json_object");
		assertThat(prepared.modelRequest().get("stream").asBoolean()).isFalse();

		assertThat(prepared.modelRequest().get("max_completion_tokens").asInt()).isEqualTo(8000);
		// 실 GMS가 거절한 옛 max_tokens 본문, 출력 상한 없음은 원장에 등록하지 않는다(AI 11-09 실측)
		var legacy = (tools.jackson.databind.node.ObjectNode) read12("fixtures/adopted/prepare.response.json");
		((tools.jackson.databind.node.ObjectNode) legacy.get("modelRequest")).put("max_tokens", 8000);
		assertThatThrownBy(() -> wire.prepared(legacy)).hasMessageContaining("max_tokens");
		var unbounded = (tools.jackson.databind.node.ObjectNode) read12("fixtures/adopted/prepare.response.json");
		((tools.jackson.databind.node.ObjectNode) unbounded.get("modelRequest")).remove("max_completion_tokens");
		assertThatThrownBy(() -> wire.prepared(unbounded)).hasMessageContaining("max_completion_tokens");

		// AI가 GMS를 불렀다는 준비 응답은 받지 않는다
		var called = (tools.jackson.databind.node.ObjectNode) read12("fixtures/adopted/prepare.response.json");
		called.put("modelCalls", 1);
		assertThatThrownBy(() -> wire.prepared(called)).isInstanceOf(IllegalStateException.class);
	}

	/** 준비·검증 응답 모두 modelCalls가 정수 0이어야 한다(BE_LEDGER_ONLY). 누락·0 아님·잘못된 타입은 소비하지 않는다. */
	@Test
	void 준비와_검증_응답의_modelCalls가_정수_0이_아니면_거절한다() throws Exception {
		List<java.util.function.Consumer<tools.jackson.databind.node.ObjectNode>> violations = List.of(
			n -> n.remove("modelCalls"),
			n -> n.put("modelCalls", 1),
			n -> n.put("modelCalls", -1),
			n -> n.put("modelCalls", 0.0),
			n -> n.put("modelCalls", "0"),
			n -> n.putNull("modelCalls"),
			n -> n.put("modelCalls", true),
			n -> n.put("modelCalls", new java.math.BigInteger("18446744073709551616")));
		for (var violate : violations) {
			var validated = (tools.jackson.databind.node.ObjectNode) as12(read("wire-cases/01-normal.json").get("response"));
			violate.accept(validated);
			assertThatThrownBy(() -> wire.response(validated)).isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("modelCalls");
			var prepared = (tools.jackson.databind.node.ObjectNode) read12("fixtures/adopted/prepare.response.json");
			violate.accept(prepared);
			assertThatThrownBy(() -> wire.prepared(prepared)).isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("modelCalls");
		}
		// 원래 표본(정수 0)은 그대로 받는다
		assertThat(wire.response(as12(read("wire-cases/01-normal.json").get("response"))).matches()).hasSize(1);
	}

	@Test
	void 정상_표본_세_가지를_같은_wire로_보내고_응답을_103_입력으로_받는다() throws Exception {
		Map<String, TaskRelevance.Relevance> expected = new java.util.LinkedHashMap<>();
		expected.put("01-normal.json", TaskRelevance.Relevance.DIRECT);
		expected.put("02-no-evidence.json", TaskRelevance.Relevance.NO_EVIDENCE);
		expected.put("03-not-comparable.json", null);
		for (var entry : expected.entrySet()) {
			JsonNode sample = read("wire-cases/" + entry.getKey());
			assertThat(sample.get("httpStatus").asInt()).isEqualTo(200);
			JsonNode sent = as12(sample.get("request"));
			Request request = request(sent.get("fixedInput"));
			assertThat(wired(wire.validateRequest(sent.get("requestId").asString(), sent.get("model").asString(), request,
				sent.get("modelRequestSha256").asString(), sent.get("modelResponse")))).isEqualTo(sent);

			var response = wire.response(as12(sample.get("response")));
			assertThat(response.promptVersion()).isEqualTo("task-match-prompt-1.0.1");
			var weights = Map.of(request.tasks().getFirst().id(), BigDecimal.ONE);
			var relevance = validator.validateForTaskMatching(request, response, weights);
			assertThat(relevance).hasSize(1);
			assertThat(relevance.getFirst().relevance()).isEqualTo(entry.getValue());
			if (entry.getValue() == null)
				assertThat(relevance.getFirst().nonComparableReason()).isEqualTo("COMPANY_INFORMATION_INSUFFICIENT");
		}
	}

	@Test
	void 업무_거절_표본은_모두_재시도_불가_오류로_받고_103을_만들지_않는다() throws Exception {
		Map<String, String> expected = new java.util.LinkedHashMap<>();
		expected.put("04-wrong-task.json", "TASK_SET_MISMATCH");
		expected.put("05-missing.json", "TASK_SET_MISMATCH");
		expected.put("06-duplicate.json", "TASK_SET_MISMATCH");
		expected.put("07-foreign-evidence.json", "EVIDENCE_NOT_ALLOWED");
		expected.put("08-truncated.json", "MODEL_RESPONSE_INCOMPLETE");
		expected.put("09-refused.json", "MODEL_REFUSAL");
		expected.put("10-extraction-failed.json", "EXTRACTION_FAILED");
		for (var entry : expected.entrySet()) {
			JsonNode sample = read("wire-cases/" + entry.getKey());
			var rejected = wire.rejected(sample.get("httpStatus").asInt(), sample.get("response"));
			assertThat(rejected.httpStatus()).isEqualTo(422);
			assertThat(rejected.code()).isEqualTo(entry.getValue());
			assertThat(rejected.retryable()).isFalse();
			// 같은 요청 wire를 그대로 만들 수 있어야 원장 보관본과 대조할 수 있다
			JsonNode sent = as12(sample.get("request"));
			assertThat(wired(wire.validateRequest(sent.get("requestId").asString(), sent.get("model").asString(),
				request(sent.get("fixedInput")), sent.get("modelRequestSha256").asString(), sent.get("modelResponse")))).isEqualTo(sent);
		}
		// 정상 응답을 오류로, 오류를 정상으로 읽지 않는다
		assertThatThrownBy(() -> wire.rejected(200, read("wire-cases/01-normal.json").get("response")))
			.isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(() -> wire.response(as12(read("wire-cases/04-wrong-task.json").get("response"))))
			.isInstanceOf(IllegalStateException.class);
	}

	/** 1.2(AI 11-10): 출처별 표본 두 쌍. 요청 wire, 송신 바이트(model-request.bin)와 SHA, 검증 요청·응답의 지문이 AI와 같다. */
	@Test
	void 출처별_표본의_준비_검증_요청과_송신_바이트가_AI와_같다() throws Exception {
		for (String source : List.of("adopted", "extraction")) {
			JsonNode prepareRequest = read12("fixtures/" + source + "/prepare.request.json");
			Request request = request(prepareRequest.get("fixedInput"));
			assertThat(wired(wire.prepareRequest(prepareRequest.get("requestId").asString(), "synthetic-model", request)))
				.as(source).isEqualTo(prepareRequest);

			JsonNode prepareResponse = read12("fixtures/" + source + "/prepare.response.json");
			var prepared = wire.prepared(prepareResponse);
			assertThat(prepared.wireBody()).as(source + " 송신 바이트").isEqualTo(bytes12("fixtures/" + source + "/model-request.bin"));
			assertThat(prepared.wireRequestSha256()).isEqualTo(prepareResponse.get("wireRequestSha256").asString());
			assertThat(prepared.modelRequest().get("store").asBoolean()).isFalse();

			JsonNode finishRequest = read12("fixtures/" + source + "/finish.request.json");
			assertThat(wired(wire.validateRequest(finishRequest.get("requestId").asString(), "synthetic-model", request,
				prepared.modelRequestSha256(), finishRequest.get("modelResponse")))).as(source).isEqualTo(finishRequest);

			JsonNode finishResponse = read12("fixtures/" + source + "/finish.response.json");
			var response = wire.response(finishResponse);
			assertThat(finishResponse.get("wireRequestSha256").asString()).isEqualTo(prepared.wireRequestSha256());
			assertThat(response.promptVersion()).isEqualTo("task-match-prompt-1.2-secure1");
			var weights = new java.util.LinkedHashMap<UUID, BigDecimal>();
			request.tasks().forEach(t -> weights.put(t.id(), BigDecimal.ONE));
			assertThat(validator.validateForTaskMatching(request, response, weights)).hasSize(2);
		}
	}

	/** 1.2: 준비 응답의 송신 지문이 본문과 다르거나 store가 false가 아니면 원장·GMS로 가지 않는다. */
	@Test
	void 송신_지문이_다르거나_store가_false가_아니면_준비_응답을_받지_않는다() throws Exception {
		var tampered = (tools.jackson.databind.node.ObjectNode) read12("fixtures/adopted/prepare.response.json");
		tampered.put("wireRequestSha256", "0".repeat(64));
		assertThatThrownBy(() -> wire.prepared(tampered)).hasMessageContaining("wireRequestSha256");
		var stored = (tools.jackson.databind.node.ObjectNode) read12("fixtures/adopted/prepare.response.json");
		((tools.jackson.databind.node.ObjectNode) stored.get("modelRequest")).put("store", true);
		assertThatThrownBy(() -> wire.prepared(stored)).hasMessageContaining("store");
		var missing = (tools.jackson.databind.node.ObjectNode) read12("fixtures/adopted/finish.response.json");
		missing.remove("wireRequestSha256");
		assertThatThrownBy(() -> wire.response(missing)).hasMessageContaining("wireRequestSha256");
	}

	/** 1.2 거절 표본(AI 422) 중 요청 쪽 규칙은 BE3가 보내기 전에 막는다: 출처 혼합, 대체 사유 불일치, 근거 0건 과업. */
	@Test
	void 출처_혼합과_근거_0건_과업은_보내기_전에_막는다() throws Exception {
		JsonNode mixed = read12("fixtures/rejected/mixed-sources.request.json");
		assertThatThrownBy(() -> request(mixed.get("fixedInput"))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("mixed");
		JsonNode empty = read12("fixtures/rejected/empty-task-evidence.request.json");
		Request emptyRequest = request(empty.get("fixedInput"));
		assertThatThrownBy(() -> wire.prepareRequest("r", "synthetic-model", emptyRequest)).hasMessageContaining("no allowed notice evidence");
		// 대체 출처인데 사유가 없거나, 비대체인데 사유가 있으면 거절
		JsonNode extraction = read12("fixtures/extraction/prepare.request.json").get("fixedInput");
		var noReason = (tools.jackson.databind.node.ObjectNode) extraction.deepCopy();
		noReason.putNull("evidenceFallbackReason");
		assertThatThrownBy(() -> request(noReason)).hasMessageContaining("fallback reason");
		var adopted = (tools.jackson.databind.node.ObjectNode) read12("fixtures/adopted/prepare.request.json").get("fixedInput").deepCopy();
		adopted.put("evidenceFallbackReason", "ADOPTION_HAS_NO_013");
		assertThatThrownBy(() -> request(adopted)).hasMessageContaining("fallback reason");
		assertThat(read12("fixtures/rejected/expected.json").get("mixed-sources").get("code").asString()).isEqualTo("VALIDATION_ERROR");
	}
}

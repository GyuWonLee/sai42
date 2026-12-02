package a509.sai42.analysis.taskfit.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.llm.persistence.LedgerCallAdapter;
import a509.sai42.analysis.llm.persistence.LlmLedgerCommands;
import a509.sai42.analysis.taskfit.TaskRelevance;
import a509.sai42.analysis.taskfit.integration.TaskMatchClient.Project;
import a509.sai42.analysis.taskfit.integration.TaskMatchClient.Request;
import a509.sai42.analysis.taskfit.integration.TaskMatchClient.Task;
import a509.sai42.common.domain.DataBasis;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 9.6 원장 3단계(준비 → 원장 CALL·GMS·원응답 보관 → 검증)의 순서를 테스트 대역으로 확인한다(AI 합성 표본 task-match-prompt-1.0.1).
 * 원장 명령은 대역이고 실제 원장 SQL 경로는 기존 LedgerCallAdapter·원장 테스트가 다룬다.
 */
class LedgerTaskMatchClientTest {

	final JsonMapper json = new JsonMapper();
	final TaskMatchWire wire = new TaskMatchWire(json);
	LlmLedgerCommands commands;
	LedgerTaskMatchClient.AiEndpoint ai;
	LedgerTaskMatchClient.GmsTransport gms;
	LlmLedgerCommands.Attempt attempt;
	LlmLedgerCommands.Claim claim;
	JsonNode sample;
	Request request;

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

	@BeforeEach
	void setUp() throws Exception {
		commands = mock(LlmLedgerCommands.class);
		ai = mock(LedgerTaskMatchClient.AiEndpoint.class);
		gms = mock(LedgerTaskMatchClient.GmsTransport.class);
		attempt = new LlmLedgerCommands.Attempt(UUID.randomUUID(), 1);
		claim = new LlmLedgerCommands.Claim(attempt, UUID.randomUUID(), 1L);
		doReturn(UUID.randomUUID()).when(commands).registerCall(any(), any());
		doReturn(claim).when(commands).claim(any(), anyString(), anyInt());
		// 11-11: 9.6은 송신 전 시도만 보낸다(executePrepared가 등록 행의 단계·상태를 읽음)
		doReturn(json.createObjectNode().put("stage", "TASK_MATCH").put("transport_status", "PREPARED")).when(commands).readCall(any(), any());
		sample = read12("fixtures/adopted/finish.request.json");
		request = request(sample.get("fixedInput"));
	}

	LedgerTaskMatchClient client() {
		var registration = json.createObjectNode().put("analysisId", UUID.randomUUID().toString());
		return new LedgerTaskMatchClient(wire, ai, gms, "synthetic-model",
			new LedgerTaskMatchClient.Binding(new LedgerCallAdapter(commands, 1_000_000), attempt, registration, "worker-1", 60));
	}

	void prepareOk() throws Exception {
		doReturn(new LedgerTaskMatchClient.AiEndpoint.Reply(200, read12("fixtures/adopted/prepare.response.json"))).when(ai).prepare(any());
	}

	byte[] gmsBody() {
		return json.writeValueAsString(sample.get("modelResponse")).getBytes(StandardCharsets.UTF_8);
	}

	/** 1.2 재검토 후속(11-10): 계약 상한을 넘는 요청은 AI·원장·GMS에 닿기 전에 보류한다(잘라 보내지 않음). */
	@Test
	void 계약_상한을_넘는_요청은_보내기_전에_보류한다() {
		var task = request.tasks().getFirst();
		var manyEvidence = new java.util.HashSet<UUID>();
		for (int i = 0; i <= LedgerTaskMatchClient.MAX_TASK_EVIDENCE; i++) manyEvidence.add(UUID.randomUUID());
		var overEvidence = new TaskMatchClient.Request(request.companyId(), request.dataBasis(), request.profileRevisionId(),
			request.companyProfileVersion(), request.noticeVersionId(), List.of(new TaskMatchClient.Task(task.id(), task.text(), manyEvidence)),
			request.projects(), request.companyComparisonCompleted(), request.evidenceFallbackReason());
		assertThatThrownBy(() -> client().match(overEvidence)).isInstanceOf(a509.sai42.analysis.llm.api.AssessmentFailure.class)
			.hasMessageStartingWith("TASK_MATCH_INPUT_OVER_LIMIT: tasks.noticeEvidenceIds");
		var longTitle = new TaskMatchClient.Request(request.companyId(), request.dataBasis(), request.profileRevisionId(),
			request.companyProfileVersion(), request.noticeVersionId(), request.tasks(),
			List.of(new TaskMatchClient.Project(UUID.randomUUID(), "가".repeat(LedgerTaskMatchClient.MAX_PROJECT_TITLE + 1), null, "G2B_CONTRACT", java.util.Set.of())),
			request.companyComparisonCompleted(), request.evidenceFallbackReason());
		assertThatThrownBy(() -> client().match(longTitle)).hasMessageStartingWith("TASK_MATCH_INPUT_OVER_LIMIT: projects.title");
		org.mockito.Mockito.verifyNoInteractions(ai, gms, commands);
		// 상한 그대로는 통과(코드 포인트 기준: 이모지 하나는 한 글자)
		LedgerTaskMatchClient.requireWithinContractLimits(new TaskMatchClient.Request(request.companyId(), request.dataBasis(),
			request.profileRevisionId(), request.companyProfileVersion(), request.noticeVersionId(), request.tasks(),
			List.of(new TaskMatchClient.Project(UUID.randomUUID(), "😀".repeat(LedgerTaskMatchClient.MAX_PROJECT_TITLE), null, "G2B_CONTRACT",
				java.util.Set.of())), request.companyComparisonCompleted(), request.evidenceFallbackReason()));
	}

	/** 인프라 11-11: 후처리 중 멈춘 시도는 GMS를 다시 보내지 않고 보관한 원응답으로 후처리만 다시 불러 끝낸다(RECOVERY 연결). */
	@Test
	void 저장_응답_재검증은_GMS를_다시_보내지_않고_후처리만_다시_부른다() throws Exception {
		prepareOk();
		doReturn(new LedgerTaskMatchClient.AiEndpoint.Reply(200, read12("fixtures/adopted/finish.response.json"))).when(ai).validate(any());
		var recovery = mock(LlmLedgerCommands.class);
		UUID rowId = UUID.randomUUID();
		doReturn(claim).when(recovery).resumeValidation(attempt, "worker-1", 60);
		doReturn(rowId).when(recovery).callRowId(attempt);
		// 원래 등록·송신한 요청의 지문(입력 체크섬 = AI 준비 지문, request_sha256 = 보낸 바이트 지문)
		String modelRequestSha = read12("fixtures/adopted/prepare.response.json").path("modelRequestSha256").asString();
		String sentSha = a509.sai42.common.idempotency.RequestHasher.sha256(bytes12("fixtures/adopted/model-request.bin"));
		doReturn(json.createObjectNode().put("stage", "TASK_MATCH").put("response_envelope", new String(gmsBody(), StandardCharsets.UTF_8))
			.put("input_checksum", modelRequestSha).put("request_sha256", sentSha)).when(recovery).readCall(rowId, attempt);
		var response = client().resumeStored(recovery, request);
		assertThat(response.matches()).hasSize(2);
		verify(gms, never()).send(any());
		verify(recovery).validate(eq(claim), eq(LlmLedgerCommands.ValidationStatus.VALIDATED), any(), any(), isNull());

		// 후처리가 거절하면 원장에 REJECTED로 남기고 같은 실패를 올린다
		doReturn(new LedgerTaskMatchClient.AiEndpoint.Reply(422, json.readTree("{\"error\":{\"code\":\"REJECTED\"}}"))).when(ai).validate(any());
		assertThatThrownBy(() -> client().resumeStored(recovery, request)).isInstanceOf(a509.sai42.analysis.llm.api.AssessmentFailure.class);
		verify(recovery).validate(eq(claim), eq(LlmLedgerCommands.ValidationStatus.REJECTED), isNull(), isNull(), eq("VALIDATION"));
		verify(commands, never()).registerCall(any(), any());

		// 다시 준비한 요청이 원래 보낸 요청과 다르면 옛 응답을 검증하지 않는다(후처리 호출 없이 REJECTED)
		org.mockito.Mockito.clearInvocations(ai, recovery);
		doReturn(json.createObjectNode().put("stage", "TASK_MATCH").put("response_envelope", new String(gmsBody(), StandardCharsets.UTF_8))
			.put("input_checksum", modelRequestSha).put("request_sha256", "0".repeat(64))).when(recovery).readCall(rowId, attempt);
		assertThatThrownBy(() -> client().resumeStored(recovery, request)).hasMessageContaining("belongs to another request");
		verify(ai, never()).validate(any());
		verify(recovery).validate(eq(claim), eq(LlmLedgerCommands.ValidationStatus.REJECTED), isNull(), isNull(), eq("VALIDATION"));
	}

	@Test
	void 정상이면_준비_원장_송신준비_GMS_원응답보관_검증_순서로_진행하고_응답을_돌려준다() throws Exception {
		prepareOk();
		doReturn(new LedgerTaskMatchClient.GmsTransport.Reply(200, gmsBody())).when(gms).send(any());
		doReturn(new LedgerTaskMatchClient.AiEndpoint.Reply(200, read12("fixtures/adopted/finish.response.json"))).when(ai).validate(any());

		var response = client().match(request);
		assertThat(response.matches()).hasSize(2).allSatisfy(m -> assertThat(m.relevance()).isEqualTo(TaskRelevance.Relevance.DIRECT));
		assertThat(response.promptVersion()).isEqualTo("task-match-prompt-1.2-secure1");

		var order = inOrder(ai, commands, gms);
		order.verify(ai).prepare(any());
		order.verify(commands).registerCall(eq(attempt), any());
		order.verify(commands).claim(eq(attempt), eq("worker-1"), eq(60));
		order.verify(commands).prepareSend(eq(claim), any());
		order.verify(gms).send(any());
		order.verify(commands).receive(eq(claim), any(), eq(true), anyLong());
		order.verify(ai).validate(any());
		order.verify(commands).validate(eq(claim), eq(LlmLedgerCommands.ValidationStatus.VALIDATED), any(), any(), isNull());
		// 11-11: 원장 REGISTER는 닫힌 키만 받으므로 준비 지문·버전은 등록값에 넣지 않는다(검증 응답에서 대조).
		// 송신 바이트는 준비 본문 그대로(옛 max_tokens 없음)
		var registered = org.mockito.ArgumentCaptor.forClass(JsonNode.class);
		verify(commands).registerCall(eq(attempt), registered.capture());
		assertThat(registered.getValue().has("modelRequestSha256")).isFalse();
		assertThat(registered.getValue().has("schemaVersion")).isFalse();
		assertThat(registered.getValue().path("stage").asString()).isEqualTo("TASK_MATCH");
		assertThat(registered.getValue().path("inputChecksum").asString()).as("입력 체크섬은 AI 준비 지문")
			.isEqualTo(read12("fixtures/adopted/prepare.response.json").path("modelRequestSha256").asString());
		var sent = org.mockito.ArgumentCaptor.forClass(byte[].class);
		verify(gms).send(sent.capture());
		// 1.2: AI가 준비한 송신 바이트 그대로 보낸다(SHA가 wireRequestSha256과 같다)
		assertThat(sent.getValue()).isEqualTo(bytes12("fixtures/adopted/model-request.bin"));
		assertThat(json.readTree(sent.getValue()).has("max_tokens")).isFalse();
	}

	@Test
	void 준비가_실패하면_원장도_GMS도_건드리지_않는다() throws Exception {
		doReturn(new LedgerTaskMatchClient.AiEndpoint.Reply(422, read("wire-cases/04-wrong-task.json").get("response")))
			.when(ai).prepare(any());
		assertThatThrownBy(() -> client().match(request)).isInstanceOfSatisfying(AssessmentFailure.class,
			f -> assertThat(f.kind()).isEqualTo(AssessmentFailure.Kind.PLAN_NOT_READY));
		doThrow(new IllegalStateException("connection refused")).when(ai).prepare(any());
		assertThatThrownBy(() -> client().match(request)).isInstanceOf(AssessmentFailure.class);
		var legacy = (tools.jackson.databind.node.ObjectNode) read12("fixtures/adopted/prepare.response.json");
		((tools.jackson.databind.node.ObjectNode) legacy.get("modelRequest")).put("max_tokens", 8000);
		doReturn(new LedgerTaskMatchClient.AiEndpoint.Reply(200, legacy)).when(ai).prepare(any());
		assertThatThrownBy(() -> client().match(request)).isInstanceOf(AssessmentFailure.class);

		verify(commands, never()).registerCall(any(), any());
		verify(gms, never()).send(any());
		verify(ai, never()).validate(any());
	}

	@Test
	void 송신_준비_커밋이_실패하면_GMS_HTTP를_보내지_않는다() throws Exception {
		prepareOk();
		doThrow(new IllegalStateException("prepareSend commit failed")).when(commands).prepareSend(any(), any());
		assertThatThrownBy(() -> client().match(request)).hasMessageContaining("prepareSend");
		verify(commands).registerCall(eq(attempt), any());
		verify(gms, never()).send(any());
		verify(ai, never()).validate(any());
	}

	@Test
	void 검증이_거절하면_원장에_REJECTED를_남기고_응답을_돌려주지_않는다() throws Exception {
		prepareOk();
		doReturn(new LedgerTaskMatchClient.GmsTransport.Reply(200, gmsBody())).when(gms).send(any());
		for (String rejected : List.of("04-wrong-task.json", "07-foreign-evidence.json", "10-extraction-failed.json")) {
			JsonNode error = read("wire-cases/" + rejected).get("response");
			doReturn(new LedgerTaskMatchClient.AiEndpoint.Reply(422, error)).when(ai).validate(any());
			assertThatThrownBy(() -> client().match(request)).isInstanceOfSatisfying(AssessmentFailure.class, f -> {
				assertThat(f.kind()).isEqualTo(AssessmentFailure.Kind.VALIDATION);
				assertThat(f.getMessage()).contains(error.path("error").path("code").asString());
			});
		}
		verify(commands, org.mockito.Mockito.times(3)).validate(eq(claim), eq(LlmLedgerCommands.ValidationStatus.REJECTED), isNull(), isNull(),
			eq("VALIDATION"));
		verify(commands, never()).validate(eq(claim), eq(LlmLedgerCommands.ValidationStatus.VALIDATED), any(), any(), any());

		// GMS 오류 응답도 원응답을 보관한 뒤 REJECTED, 검증 HTTP는 부르지 않는다
		org.mockito.Mockito.clearInvocations(ai, commands);
		doReturn(new LedgerTaskMatchClient.GmsTransport.Reply(400, "{\"error\":\"unsupported\"}".getBytes(StandardCharsets.UTF_8)))
			.when(gms).send(any());
		assertThatThrownBy(() -> client().match(request)).isInstanceOfSatisfying(AssessmentFailure.class,
			f -> assertThat(f.kind()).isEqualTo(AssessmentFailure.Kind.PROVIDER_REJECTED));
		verify(commands).receive(eq(claim), any(), eq(true), anyLong());
		verify(commands).validate(eq(claim), eq(LlmLedgerCommands.ValidationStatus.REJECTED), isNull(), isNull(), eq("PROVIDER_REJECTED"));
		verify(ai, never()).validate(any());
	}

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

	/** 1.2: 검증 응답의 wireRequestSha256이 준비 때와 다르면 다른 송신 요청에 대한 검증이라 거절한다. */
	@Test
	void 검증_응답의_송신_지문이_준비와_다르면_거절한다() throws Exception {
		prepareOk();
		doReturn(new LedgerTaskMatchClient.GmsTransport.Reply(200, gmsBody())).when(gms).send(any());
		var other = (tools.jackson.databind.node.ObjectNode) read12("fixtures/adopted/finish.response.json");
		other.put("wireRequestSha256", "0".repeat(64));
		doReturn(new LedgerTaskMatchClient.AiEndpoint.Reply(200, other)).when(ai).validate(any());
		assertThatThrownBy(() -> client().match(request)).isInstanceOfSatisfying(AssessmentFailure.class,
			f -> assertThat(f.kind()).isEqualTo(AssessmentFailure.Kind.VALIDATION));
		verify(commands, never()).validate(eq(claim), eq(LlmLedgerCommands.ValidationStatus.VALIDATED), any(), any(), any());
	}

	/** 1.2: 허용 009가 없는 과업이 있으면 AI·원장·GMS에 닿기 전에 보류한다. */
	@Test
	void 근거_0건_과업이_있으면_유료_단계_전에_보류한다() throws Exception {
		var empty = new Request(request.companyId(), request.dataBasis(), request.profileRevisionId(), request.companyProfileVersion(),
			request.noticeVersionId(), List.of(new Task(UUID.randomUUID(), "근거 없는 과업", java.util.Set.of())), request.projects(),
			request.companyComparisonCompleted());
		assertThatThrownBy(() -> client().match(empty)).isInstanceOfSatisfying(AssessmentFailure.class,
			f -> assertThat(f.kind()).isEqualTo(AssessmentFailure.Kind.PLAN_NOT_READY));
		org.mockito.Mockito.verifyNoInteractions(ai, gms);
		verify(commands, never()).registerCall(any(), any());
	}

	// ---- 9.6 후처리 복구(11-11 설계 v2) ----

	final String analysisId = UUID.randomUUID().toString();

	LedgerTaskMatchClient client(LlmLedgerCommands recovery) {
		var registration = json.createObjectNode().put("analysisId", analysisId);
		return new LedgerTaskMatchClient(wire, ai, gms, "synthetic-model",
			new LedgerTaskMatchClient.Binding(new LedgerCallAdapter(commands, 1_000_000), attempt, registration, "worker-1", 300, recovery));
	}

	/** 원장에 보관된 이 시도의 행(같은 고정 요청). */
	tools.jackson.databind.node.ObjectNode storedRow(String validation) throws Exception {
		var row = json.createObjectNode().put("stage", "TASK_MATCH").put("analysis_id", analysisId).put("transport_status", "RECEIVED")
			.put("response_capture_complete", true).put("validation_status", validation)
			.put("input_checksum", read12("fixtures/adopted/prepare.response.json").path("modelRequestSha256").asString())
			.put("request_sha256", a509.sai42.common.idempotency.RequestHasher.sha256(bytes12("fixtures/adopted/model-request.bin")))
			.put("response_envelope", new String(gmsBody(), StandardCharsets.UTF_8));
		if ("VALIDATED".equals(validation)) row.set("validated_result_json", read12("fixtures/adopted/finish.response.json"));
		return row;
	}

	void stored(tools.jackson.databind.node.ObjectNode row) {
		UUID rowId = UUID.randomUUID();
		doReturn(java.util.Optional.of(rowId)).when(commands).findCallRowId(attempt);
		doReturn(row).when(commands).readCall(rowId, attempt);
	}

	@Test
	void 후처리_연결_오류와_일시_장애는_원장을_RECEIVED로_두고_후처리_대기로_넘긴다() throws Exception {
		prepareOk();
		doReturn(new LedgerTaskMatchClient.GmsTransport.Reply(200, gmsBody())).when(gms).send(any());
		doThrow(new org.springframework.web.client.ResourceAccessException("Call exceeded its total deadline of 30000 ms")).when(ai).validate(any());
		assertThatThrownBy(() -> client(null).match(request)).isInstanceOfSatisfying(TaskMatchPostprocessInterrupted.class, f -> {
			assertThat(f.reason()).isEqualTo(TaskMatchPostprocessInterrupted.Reason.PENDING);
			assertThat(f.status()).isZero();
		});
		for (int status : List.of(429, 500, 502, 503, 504)) {
			doReturn(new LedgerTaskMatchClient.AiEndpoint.Reply(status, json.readTree("{\"error\":{\"code\":\"AI_INTERNAL_ERROR\",\"retryable\":true}}")))
				.when(ai).validate(any());
			assertThatThrownBy(() -> client(null).match(request)).as("HTTP " + status).isInstanceOfSatisfying(TaskMatchPostprocessInterrupted.class,
				f -> assertThat(f.reason()).isEqualTo(TaskMatchPostprocessInterrupted.Reason.PENDING));
		}
		for (int status : List.of(401, 403)) {
			doReturn(new LedgerTaskMatchClient.AiEndpoint.Reply(status, json.readTree("{\"error\":{\"code\":\"UNAUTHORIZED\"}}"))).when(ai).validate(any());
			assertThatThrownBy(() -> client(null).match(request)).isInstanceOfSatisfying(TaskMatchPostprocessInterrupted.class,
				f -> assertThat(f.reason()).isEqualTo(TaskMatchPostprocessInterrupted.Reason.AUTH));
		}
		// 응답 자체는 문제가 없으니 원장은 REJECTED로 바꾸지 않는다(검증 재개 대상)
		verify(commands, never()).validate(any(), any(), any(), any(), any());
		// 422는 지금처럼 거절(REJECTED·실패)
		doReturn(new LedgerTaskMatchClient.AiEndpoint.Reply(422, json.readTree("{\"error\":{\"code\":\"REJECTED\"}}"))).when(ai).validate(any());
		assertThatThrownBy(() -> client(null).match(request)).isInstanceOf(AssessmentFailure.class);
		verify(commands).validate(eq(claim), eq(LlmLedgerCommands.ValidationStatus.REJECTED), isNull(), isNull(), eq("VALIDATION"));
	}

	@Test
	void 검증까지_끝난_보관_결과가_있으면_GMS와_AI_후처리_없이_그대로_쓴다() throws Exception {
		prepareOk();
		stored(storedRow("VALIDATED"));
		var response = client(null).match(request);
		assertThat(response.matches()).hasSize(2);
		verify(gms, never()).send(any());
		verify(ai, never()).validate(any());
		verify(commands, never()).claim(any(), anyString(), anyInt());
		verify(commands, never()).registerCall(any(), any());

		// 다른 고정 요청의 보관 결과(입력 체크섬·송신 바이트 지문이 다름)는 받지 않는다
		stored(storedRow("VALIDATED").put("input_checksum", "0".repeat(64)));
		assertThatThrownBy(() -> client(null).match(request)).hasMessageContaining("different fixed request");
		stored(storedRow("VALIDATED").put("request_sha256", "0".repeat(64)));
		assertThatThrownBy(() -> client(null).match(request)).hasMessageContaining("belongs to another request");
		verify(gms, never()).send(any());
	}

	@Test
	void 검증_전에_멈춘_보관_응답은_복구_연결로만_재개하고_없으면_후처리_대기다() throws Exception {
		prepareOk();
		stored(storedRow("NOT_VALIDATED"));
		assertThatThrownBy(() -> client(null).match(request)).isInstanceOfSatisfying(TaskMatchPostprocessInterrupted.class,
			f -> assertThat(f.reason()).isEqualTo(TaskMatchPostprocessInterrupted.Reason.PENDING));

		var recovery = mock(LlmLedgerCommands.class);
		UUID rowId = UUID.randomUUID();
		doReturn(claim).when(recovery).resumeValidation(attempt, "worker-1", LedgerTaskMatchClient.RESUME_LEASE_SECONDS);
		doReturn(rowId).when(recovery).callRowId(attempt);
		doReturn(storedRow("NOT_VALIDATED")).when(recovery).readCall(rowId, attempt);
		doReturn(new LedgerTaskMatchClient.AiEndpoint.Reply(200, read12("fixtures/adopted/finish.response.json"))).when(ai).validate(any());
		assertThat(client(recovery).match(request).matches()).hasSize(2);
		verify(recovery).validate(eq(claim), eq(LlmLedgerCommands.ValidationStatus.VALIDATED), any(), any(), isNull());
		verify(gms, never()).send(any());

		// 복구 중 다시 연결 오류: 원장은 RECEIVED 그대로(REJECTED 없음), 다시 후처리 대기(인프라 요청 시험)
		org.mockito.Mockito.clearInvocations(recovery);
		doThrow(new org.springframework.web.client.ResourceAccessException("connection reset")).when(ai).validate(any());
		assertThatThrownBy(() -> client(recovery).match(request)).isInstanceOf(TaskMatchPostprocessInterrupted.class);
		verify(recovery, never()).validate(any(), any(), any(), any(), any());

		// 다른 복구가 아직 점유 중(55P03)이면 다음 간격으로 미룬다
		doThrow(new org.springframework.dao.CannotAcquireLockException("busy", new java.sql.SQLException("Call already claimed", "55P03")))
			.when(recovery).resumeValidation(any(), anyString(), anyInt());
		assertThatThrownBy(() -> client(recovery).match(request)).isInstanceOfSatisfying(TaskMatchPostprocessInterrupted.class,
			f -> assertThat(f.reason()).isEqualTo(TaskMatchPostprocessInterrupted.Reason.PENDING));
	}

	/**
	 * 재실행에서는 준비 API보다 원장을 먼저 본다. 보관 응답이 있는 시도에서 준비 API가 연결 실패·5xx·429면 일반 실패가 아니라
	 * 후처리 대기, 401·403이면 인증 대기로 넘긴다(AI 장애가 이어져도 복구가 끝나지 않게). 보관 응답이 없는 첫 실행은 지금처럼 실패다.
	 */
	@Test
	void 보관_응답이_있는_재실행에서_준비_API_장애는_후처리_대기로_넘긴다() throws Exception {
		for (String validation : List.of("NOT_VALIDATED", "VALIDATED")) {
			stored(storedRow(validation));
			doThrow(new org.springframework.web.client.ResourceAccessException("Connection refused")).when(ai).prepare(any());
			assertThatThrownBy(() -> client(null).match(request)).as(validation + " 연결 실패")
				.isInstanceOfSatisfying(TaskMatchPostprocessInterrupted.class, f -> {
					assertThat(f.reason()).isEqualTo(TaskMatchPostprocessInterrupted.Reason.PENDING);
					assertThat(f.status()).isZero();
				});
			for (int status : List.of(429, 500, 502, 503, 504)) {
				doReturn(new LedgerTaskMatchClient.AiEndpoint.Reply(status, json.readTree("{\"error\":{\"code\":\"AI_INTERNAL_ERROR\",\"retryable\":true}}")))
					.when(ai).prepare(any());
				assertThatThrownBy(() -> client(null).match(request)).as(validation + " HTTP " + status)
					.isInstanceOfSatisfying(TaskMatchPostprocessInterrupted.class,
						f -> assertThat(f.reason()).isEqualTo(TaskMatchPostprocessInterrupted.Reason.PENDING));
			}
			doReturn(new LedgerTaskMatchClient.AiEndpoint.Reply(403, json.readTree("{\"error\":{\"code\":\"FORBIDDEN\"}}"))).when(ai).prepare(any());
			assertThatThrownBy(() -> client(null).match(request)).isInstanceOfSatisfying(TaskMatchPostprocessInterrupted.class,
				f -> assertThat(f.reason()).isEqualTo(TaskMatchPostprocessInterrupted.Reason.AUTH));
		}
		verify(gms, never()).send(any());
		verify(commands, never()).validate(any(), any(), any(), any(), any());

		// 보관 응답이 없는 첫 실행: 준비 실패는 지금처럼 일반 실패(유료 단계 전이라 원장·GMS를 건드리지 않음)
		doReturn(java.util.Optional.empty()).when(commands).findCallRowId(attempt);
		doThrow(new org.springframework.web.client.ResourceAccessException("Connection refused")).when(ai).prepare(any());
		assertThatThrownBy(() -> client(null).match(request)).isInstanceOfSatisfying(AssessmentFailure.class,
			f -> assertThat(f.kind()).isEqualTo(AssessmentFailure.Kind.TRANSPORT));
		verify(commands, never()).registerCall(any(), any());
	}
}

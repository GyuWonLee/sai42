package a509.sai42.analysis.taskfit.integration;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.llm.api.AssessmentFailure.Kind;
import a509.sai42.analysis.llm.api.AssessmentFailure.Stage;
import a509.sai42.analysis.llm.persistence.LedgerCallAdapter;
import a509.sai42.analysis.llm.persistence.LlmLedgerCommands;
import a509.sai42.common.idempotency.RequestHasher;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * AI 9.6 {@code task-match-1.2}({@link TaskMatchWire#SCHEMA_VERSION}) 원장 3단계 구현체(AI 작업286·357, 11-11 확인):
 * <ol>
 *   <li>AI 준비 HTTP — GMS 본문 완성. 실패하면 원장 CALL을 만들지 않고 GMS도 부르지 않는다.</li>
 *   <li>원장 CALL 등록 → 송신 준비 커밋({@code prepareSend}) → GMS 송신 → 원응답 바이트 보관. 송신 준비가 실패하면 GMS HTTP를 보내지 않는다.</li>
 *   <li>AI 검증 HTTP — 보관한 원응답(JSON 객체)으로 검증. 거절이면 원장에 REJECTED를 남기고 응답을 돌려주지 않는다(103 미기록).</li>
 * </ol>
 * 원장 단계는 {@link Stage#TASK_MATCH}(9.6 전용 원장 단계, V202611111200_03). 준비 HTTP·검증 HTTP의 timeout·재시도(AI 초기 기본값)는
 * {@link AiEndpoint} 구현이 맡는다. GMS 유료 호출은 이 클래스가 한 번만 보내며 재송신하지 않는다.
 * <p>운영 등록(빈·주소·토큰·전용 DataSource)은 AI·BE2 통합 계약 뒤에 한다. AI 내부 사유({@code matches[].reason})는 103
 * {@code reason_text}가 8.2에 노출되므로 저장하지 않는다(보류).
 */
public final class LedgerTaskMatchClient implements TaskMatchClient {

	/** AI 준비·검증 HTTP. 상태 코드와 본문을 그대로 돌려준다(오류 봉투 포함). */
	public interface AiEndpoint {
		Reply prepare(ObjectNode body);

		Reply validate(ObjectNode body);

		record Reply(int status, JsonNode body) {}
	}

	/** GMS Chat Completions 송신. 준비된 본문 바이트를 그대로 보내고 원응답 바이트를 그대로 돌려준다. */
	public interface GmsTransport {
		Reply send(byte[] exactBody);

		record Reply(int status, byte[] body) {}
	}

	/** 이 분석 시도에 고정된 원장 CALL. */
	/**
	 * @param recovery RECOVERY 연결의 원장 명령(9.6 후처리 복구, 11-11). 있으면 보관 응답이 검증 전으로 멈춘 시도를 재실행에서
	 *                 {@link #resumeStored}로 끝낸다. 없으면(복구 스위치 꺼짐) 그런 시도는 후처리 대기로 멈춘다
	 */
	public record Binding(LedgerCallAdapter ledger, LlmLedgerCommands.Attempt attempt, JsonNode registration, String owner,
						  int leaseSeconds, LlmLedgerCommands recovery) {
		public Binding {
			Objects.requireNonNull(ledger);
			Objects.requireNonNull(attempt);
			Objects.requireNonNull(registration);
			Objects.requireNonNull(owner);
		}

		public Binding(LedgerCallAdapter ledger, LlmLedgerCommands.Attempt attempt, JsonNode registration, String owner, int leaseSeconds) {
			this(ledger, attempt, registration, owner, leaseSeconds, null);
		}
	}

	private final TaskMatchWire wire;
	private final AiEndpoint ai;
	private final GmsTransport gms;
	private final String model;
	private final Binding binding;
	private final JsonMapper json = new JsonMapper();

	public LedgerTaskMatchClient(TaskMatchWire wire, AiEndpoint ai, GmsTransport gms, String model, Binding binding) {
		this.wire = Objects.requireNonNull(wire);
		this.ai = Objects.requireNonNull(ai);
		this.gms = Objects.requireNonNull(gms);
		this.model = Objects.requireNonNull(model);
		this.binding = Objects.requireNonNull(binding);
	}

	@Override
	public Response match(Request request) {
		String requestId = binding.attempt().requestId().toString();
		// 1.2: 허용 009가 없는 과업이 있으면 AI·원장·GMS에 닿기 전에 보류한다(유료 단계 전)
		if (request.tasks().stream().anyMatch(t -> t.noticeEvidenceIds().isEmpty()))
			throw fail(Kind.PLAN_NOT_READY, "TASK_EVIDENCE_EMPTY: a task has no allowed notice evidence");
		requireWithinContractLimits(request);
		// 원장 REGISTER는 닫힌 키만 받는다(analysisId·stage·inputHash·inputChecksum·manifest·sourceRefs·planRowId). 준비 결과의
		// 스키마·프롬프트 버전·요청 지문은 검증 응답에서 대조하므로 등록값에 넣지 않는다(11-11 수정: 넣으면 등록이 거절됨).
		ObjectNode registration = (ObjectNode) binding.registration().deepCopy();
		if (!Stage.TASK_MATCH.name().equals(registration.path("stage").asString(Stage.TASK_MATCH.name())))
			throw fail(Kind.VALIDATION, "Task match registration belongs to another stage");
		registration.put("stage", Stage.TASK_MATCH.name());
		// 재실행이면 준비 API보다 원장을 먼저 본다. 보관 응답이 이미 있는 시도에서 준비 API가 연결 실패·429·5xx면
		// 일반 실패로 닫지 않고 후처리 대기로 넘긴다(AI 장애가 이어져도 복구가 끝나지 않게). 입력 체크섬 대조는 준비 뒤에 다시 한다
		boolean storedResponse = !registration.has("inputChecksum")
			&& binding.ledger().storedCall(binding.attempt(), registration, Stage.TASK_MATCH).state() != LedgerCallAdapter.StoredState.NOT_STORED;
		TaskMatchWire.Prepared prepared = prepare(requestId, request, storedResponse);
		// 9.6 요청 크기 최종 판정(task-match-input-budget-v1): AI가 준비한 실제 송신 바이트가 한도를 넘으면 원장 등록·GMS 송신 전에 보류한다
		if (prepared.wireBody().length > MAX_WIRE_BYTES) throw overLimit("wireBody");
		// 입력 체크섬: AI가 고정 입력으로 만든 모델 요청 지문(같은 고정 입력이면 같은 값, 재등록 대조에 쓰임). 운영 Bindings가 비워 둔다
		if (!registration.has("inputChecksum")) registration.put("inputChecksum", prepared.modelRequestSha256());
		// 재실행(9.6 후처리 복구 설계 §2-3·§2-5, 11-11): 같은 고정 시도의 보관 응답이 있으면 다시 보내지 않는다.
		// 검증까지 끝났으면 보관 검증 결과를, 검증 전에 멈췄으면 RECOVERY 연결의 검증 재개를 쓴다
		var stored = binding.ledger().storedCall(binding.attempt(), registration, Stage.TASK_MATCH);
		if (stored.state() == LedgerCallAdapter.StoredState.VALIDATED) return reuseValidated(stored.row(), prepared);
		if (stored.state() == LedgerCallAdapter.StoredState.AWAITING_VALIDATION) {
			if (binding.recovery() == null) {
				throw new TaskMatchPostprocessInterrupted(TaskMatchPostprocessInterrupted.Reason.PENDING, 0,
					"stored response awaits validation and the recovery connection is not bound", null);
			}
			return resume(binding.recovery(), requestId, request, prepared);
		}
		// 재시도 때 이미 송신된 시도는 다시 보내지 않는다(송신 전 시도만, 11-11)
		return binding.ledger().executePrepared(binding.attempt(), registration, binding.owner(), binding.leaseSeconds(), Stage.TASK_MATCH,
			store -> {
				// AI가 준비한 바이트 그대로 보낸다(wireRequestSha256 대조를 마친 바이트, 재직렬화하지 않음)
				byte[] bytes = prepared.wireBody();
				String body = new String(bytes, StandardCharsets.UTF_8);
				// 송신 준비를 원장에 먼저 커밋한다. 여기서 실패하면 아래 GMS 송신에 도달하지 않는다
				store.beforeSend(binding.attempt().requestId(), body, RequestHasher.sha256(bytes));
				GmsTransport.Reply reply = gms.send(bytes);
				store.receivedBytes(binding.attempt().requestId(), reply.status(), reply.body() == null ? new byte[0] : reply.body());
				if (reply.status() != 200) throw fail(Kind.PROVIDER_REJECTED, "GMS returned HTTP " + reply.status());
				return postProcess(requestId, request, prepared, reply.body());
			});
	}

	/** 보관한 GMS 원응답(200)으로 AI 후처리를 부르고 원장 검증 결과를 만든다. 첫 송신과 저장 응답 재검증이 같은 규칙을 쓴다. */
	private LedgerCallAdapter.Validated<Response> postProcess(String requestId, Request request, TaskMatchWire.Prepared prepared, byte[] stored) {
		JsonNode modelResponse;
		try {
			modelResponse = json.readTree(stored);
		} catch (RuntimeException ex) {
			throw fail(Kind.MALFORMED, "GMS response is not JSON");
		}
		if (modelResponse == null || !modelResponse.isObject()) throw fail(Kind.MALFORMED, "GMS response is not a JSON object");
		AiEndpoint.Reply verdict;
		try {
			verdict = ai.validate(wire.validateRequest(requestId, model, request, prepared.modelRequestSha256(), modelResponse));
		} catch (AssessmentFailure failure) {
			throw failure;
		} catch (RuntimeException unreachable) {
			// 연결 오류·시간 초과(CallDeadline 포함): 응답은 보관돼 있으니 원장을 그대로 두고 후처리 대기로 넘긴다(설계 §2-1)
			throw new TaskMatchPostprocessInterrupted(TaskMatchPostprocessInterrupted.Reason.PENDING, 0,
				"task match validation was unreachable (" + unreachable.getClass().getSimpleName() + ")", unreachable);
		}
		if (verdict == null) throw fail(Kind.MALFORMED, "Task match validation returned no reply");
		if (TaskMatchPostprocessInterrupted.transientStatus(verdict.status())) {
			throw new TaskMatchPostprocessInterrupted(TaskMatchPostprocessInterrupted.Reason.PENDING, verdict.status(),
				"task match validation returned HTTP " + verdict.status(), null);
		}
		if (TaskMatchPostprocessInterrupted.authStatus(verdict.status())) {
			throw new TaskMatchPostprocessInterrupted(TaskMatchPostprocessInterrupted.Reason.AUTH, verdict.status(),
				"task match validation returned HTTP " + verdict.status(), null);
		}
		if (verdict.status() != 200) {
			throw fail(Kind.VALIDATION, "Task match rejected: " + rejection(verdict));
		}
		Response response;
		try {
			response = wire.response(verdict.body());
		} catch (RuntimeException ex) {
			throw fail(Kind.MALFORMED, "Task match validation response is invalid");
		}
		// 검증 응답의 송신 지문은 준비 때와 같아야 한다(같은 고정 요청에서 다시 만든 값)
		if (!prepared.wireRequestSha256().equals(verdict.body().path("wireRequestSha256").asString(null)))
			throw fail(Kind.VALIDATION, "Task match validation refers to another wire request");
		String content = modelResponse.path("choices").path(0).path("message").path("content").asString(null);
		return new LedgerCallAdapter.Validated<>(response, LlmLedgerCommands.ValidationStatus.VALIDATED, verdict.body(), content, null);
	}

	/**
	 * 저장 응답 재검증(인프라 11-11 요청): 후처리 중 연결 오류·제한 초과로 원장이 RECEIVED·검증 전에 멈춘 시도를, GMS를 다시 보내지 않고
	 * 보관한 원응답으로 AI 후처리만 다시 불러 끝낸다. RECOVERY 연결의 원장 명령으로 점유하며(검증 재개 전이), 거절이면 REJECTED로 남긴다.
	 * 같은 고정 입력의 준비를 다시 불러(무료) 같은 송신 지문인지 확인한다.
	 */
	public Response resumeStored(LlmLedgerCommands recovery, Request request) {
		Objects.requireNonNull(recovery);
		String requestId = binding.attempt().requestId().toString();
		return resume(recovery, requestId, request, prepare(requestId, request, true));
	}

	/**
	 * 검증까지 끝난 보관 결과 재사용(설계 §2-5): 검증 성공 뒤 결과 저장이 실패하거나 워커가 재시작돼도 송신·AI 호출 없이 같은 응답을 쓴다.
	 * 보관 결과의 송신 지문과 실제 송신 바이트 지문이 지금 다시 준비한 요청과 같아야 한다(입력 체크섬은 {@code storedCall}이 대조).
	 */
	private Response reuseValidated(JsonNode row, TaskMatchWire.Prepared prepared) {
		JsonNode result = row.path("validated_result_json");
		if (!RequestHasher.sha256(prepared.wireBody()).equals(row.path("request_sha256").asString(null))
			|| !prepared.wireRequestSha256().equals(result.path("wireRequestSha256").asString(null))) {
			throw fail(Kind.VALIDATION, "Stored task match result belongs to another request");
		}
		try {
			return wire.response(result);
		} catch (RuntimeException ex) {
			throw fail(Kind.MALFORMED, "Stored task match result is invalid");
		}
	}

	private Response resume(LlmLedgerCommands recovery, String requestId, Request request, TaskMatchWire.Prepared prepared) {
		LlmLedgerCommands.Claim claim;
		try {
			claim = recovery.resumeValidation(binding.attempt(), binding.owner(), Math.min(binding.leaseSeconds(), RESUME_LEASE_SECONDS));
		} catch (org.springframework.dao.DataAccessException busy) {
			// 다른 복구가 아직 점유 중(원장 lease 남음, 55P03): 다음 간격으로 미룬다(설계 §2-2)
			if (busy.getMostSpecificCause() instanceof java.sql.SQLException sql && "55P03".equals(sql.getSQLState())) {
				throw new TaskMatchPostprocessInterrupted(TaskMatchPostprocessInterrupted.Reason.PENDING, 0,
					"stored response is being validated by another claim", busy);
			}
			throw busy;
		}
		JsonNode row = recovery.readCall(recovery.callRowId(binding.attempt()), binding.attempt());
		LedgerCallAdapter.Validated<Response> validated;
		try {
			if (!Stage.TASK_MATCH.name().equals(row.path("stage").asString()) || !row.path("response_envelope").isString()) {
				throw fail(Kind.VALIDATION, "Stored task match response is not available");
			}
			// 보관 응답은 그때 보낸 요청에 대한 것이다. 다시 준비한 요청이 원래 등록·송신한 요청과 같을 때만 검증한다
			// (입력 체크섬 = 등록 때의 AI 준비 지문, request_sha256 = 실제 보낸 바이트의 지문)
			if (!prepared.modelRequestSha256().equals(row.path("input_checksum").asString(null))
				|| !RequestHasher.sha256(prepared.wireBody()).equals(row.path("request_sha256").asString(null))) {
				throw fail(Kind.VALIDATION, "Stored task match response belongs to another request");
			}
			validated = postProcess(requestId, request, prepared, row.path("response_envelope").asString().getBytes(StandardCharsets.UTF_8));
		} catch (AssessmentFailure failure) {
			try {
				recovery.validate(claim, LlmLedgerCommands.ValidationStatus.REJECTED, null, null, failure.kind().name());
			} catch (RuntimeException recording) {
				failure.addSuppressed(recording);
			}
			throw failure;
		}
		recovery.validate(claim, validated.status(), validated.result(), validated.modelContent(), validated.failureKind());
		return validated.value();
	}

	/** 검증 재개 점유 lease(초). AI 후처리 기본 시간 제한(30초)보다 길고 첫 재시도 간격(1분)보다 짧게 둬 다음 재시도가 막히지 않게 한다. */
	static final int RESUME_LEASE_SECONDS = 60;

	/** 9.6 요청 송신 한도(원장 TASK_MATCH requestMaxBytes·AI 송신 보호와 같은 값). */
	static final int MAX_WIRE_BYTES = 1_000_000;

	/** task-match-1.2 요청 스키마 상한(계약 {@code request.schema.json}). 글자 수는 JSON Schema처럼 코드 포인트로 센다. */
	static final int MAX_TASKS = 200, MAX_PROJECTS = 500, MAX_TASK_TEXT = 20_000, MAX_TASK_EVIDENCE = 200,
		MAX_PROJECT_TITLE = 2_000, MAX_PROJECT_DESCRIPTION = 30_000, MAX_SOURCE_TYPE = 100, MAX_PROJECT_EVIDENCE = 200;

	/**
	 * 계약 상한을 넘는 요청은 AI·원장·GMS에 닿기 전에 보류한다(11-10 1.2 재검토 후속: 지금까지는 AI 422로만 걸렸다).
	 * 잘라 보내지 않는다(근거·과업을 빼면 판정이 달라진다). 사유 코드에 넘은 칸을 남긴다.
	 */
	static void requireWithinContractLimits(Request request) {
		if (request.tasks().size() > MAX_TASKS) throw overLimit("tasks");
		if (request.projects().size() > MAX_PROJECTS) throw overLimit("projects");
		for (var task : request.tasks()) {
			if (codePoints(task.text()) > MAX_TASK_TEXT) throw overLimit("tasks.text");
			if (task.noticeEvidenceIds().size() > MAX_TASK_EVIDENCE) throw overLimit("tasks.noticeEvidenceIds");
		}
		for (var project : request.projects()) {
			if (codePoints(project.title()) > MAX_PROJECT_TITLE) throw overLimit("projects.title");
			if (codePoints(project.description()) > MAX_PROJECT_DESCRIPTION) throw overLimit("projects.description");
			if (codePoints(project.sourceType()) > MAX_SOURCE_TYPE) throw overLimit("projects.sourceType");
			if (project.companyEvidenceIds().size() > MAX_PROJECT_EVIDENCE) throw overLimit("projects.companyEvidenceIds");
		}
	}

	private static int codePoints(String text) {
		return text == null ? 0 : text.codePointCount(0, text.length());
	}

	private static AssessmentFailure overLimit(String field) {
		return new AssessmentFailure(Stage.TASK_MATCH, Kind.PLAN_NOT_READY, "TASK_MATCH_INPUT_OVER_LIMIT: " + field + " exceeds the task-match-1.2 limit");
	}

	/** 준비 단계: 원장·GMS에 닿기 전이다. 실패는 유료 단계 전 보류다. */
	/**
	 * @param storedResponse 이 시도에 GMS 응답이 이미 보관돼 있는지(재실행). 그렇다면 준비 API의 일시 장애(연결 실패·시간 초과·429·500·502·503·504)는
	 * 후처리 대기로, 401·403은 인증 대기로 넘긴다(후처리 검증과 같은 분류). 첫 실행이면 지금처럼 실패다
	 */
	private TaskMatchWire.Prepared prepare(String requestId, Request request, boolean storedResponse) {
		AiEndpoint.Reply reply;
		try {
			reply = ai.prepare(wire.prepareRequest(requestId, model, request));
		} catch (RuntimeException ex) {
			if (storedResponse) {
				throw new TaskMatchPostprocessInterrupted(TaskMatchPostprocessInterrupted.Reason.PENDING, 0,
					"task match prepare was unreachable while a stored response awaits (" + ex.getClass().getSimpleName() + ")", ex);
			}
			throw new AssessmentFailure(Stage.TASK_MATCH, Kind.TRANSPORT, "Task match prepare call failed", ex);
		}
		if (reply == null) throw fail(Kind.MALFORMED, "Task match prepare returned no reply");
		if (storedResponse && TaskMatchPostprocessInterrupted.transientStatus(reply.status())) {
			throw new TaskMatchPostprocessInterrupted(TaskMatchPostprocessInterrupted.Reason.PENDING, reply.status(),
				"task match prepare returned HTTP " + reply.status() + " while a stored response awaits", null);
		}
		if (storedResponse && TaskMatchPostprocessInterrupted.authStatus(reply.status())) {
			throw new TaskMatchPostprocessInterrupted(TaskMatchPostprocessInterrupted.Reason.AUTH, reply.status(),
				"task match prepare returned HTTP " + reply.status() + " while a stored response awaits", null);
		}
		if (reply.status() != 200) {
			throw fail(Kind.PLAN_NOT_READY, "Task match prepare rejected: " + rejection(reply));
		}
		TaskMatchWire.Prepared prepared;
		try {
			prepared = wire.prepared(reply.body());
		} catch (RuntimeException ex) {
			throw fail(Kind.MALFORMED, "Task match prepare response is invalid: " + ex.getMessage());
		}
		// 준비 본문의 model이 요청한 model과 같아야 같은 준비 결과로 검증할 수 있다(별칭 허용 없음)
		if (!model.equals(prepared.modelRequest().path("model").asString(null))) {
			throw fail(Kind.VALIDATION, "Prepared model differs from the requested model");
		}
		return prepared;
	}

	/** 오류 봉투가 아니어도 AssessmentFailure로 바꿔 원장이 REJECTED를 남기게 한다. */
	private String rejection(AiEndpoint.Reply reply) {
		try {
			var rejected = wire.rejected(reply.status(), reply.body());
			return rejected.httpStatus() + " " + rejected.code() + (rejected.retryable() ? " retryable" : "");
		} catch (RuntimeException ex) {
			return reply.status() + " invalid-error-envelope";
		}
	}

	private static AssessmentFailure fail(Kind kind, String message) {
		return new AssessmentFailure(Stage.TASK_MATCH, kind, message);
	}
}

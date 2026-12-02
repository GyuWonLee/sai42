package a509.sai42.analysis.taskfit.integration;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import a509.sai42.analysis.taskfit.TaskRelevance.Relevance;
import a509.sai42.analysis.taskfit.integration.TaskMatchClient.Match;
import a509.sai42.analysis.taskfit.integration.TaskMatchClient.Request;
import a509.sai42.analysis.taskfit.integration.TaskMatchClient.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * AI 9.6 {@code task-match-1.2} wire 매핑(AI 11-10, 협의 5·6번. 1.0은 운영에서 막혔고 1.1은 새 칸으로 확장할 수 없다). 호출 흐름은 3단계다:
 * {@code POST /internal/v1/task-matches/prepare}(GMS 본문 준비) → BE3 원장이 GMS 호출·원응답 보관 →
 * {@code POST /internal/v1/task-matches}(보관 응답 검증). AI는 GMS를 부르지 않는다({@code BE_LEDGER_ONLY_NO_AI_SEND_OR_RETRY}).
 * <ul>
 *   <li>{@code fixedInput}은 {@link Request}와 칸이 같다. 과업 ID는 BE2 고정 채택 011 대표 UUID, 기업 근거는 BE1 056 UUID다.</li>
 *   <li>업무 거절(422·409)은 모두 {@code retryable=false}다. 같은 입력·응답 재검증이나 GMS 재호출로 풀지 않는다.</li>
 *   <li>원응답 바이트 전달(base64 + 바이트 SHA256)은 아직 계약 제안이라 쓰지 않는다. 검증 요청의 {@code modelResponse}는 JSON 객체다.</li>
 *   <li>101 집계·가중치는 BE3가 한다. AI 응답의 {@code aggregateOwner=BE3}·{@code weightsUsed=false}를 확인한다.</li>
 *   <li>1.2: 과업마다 {@code evidenceSource}(필수), 요청에 {@code evidenceFallbackReason}(키 필수, 비대체 null). 과업마다 허용 009가 1개 이상이어야 한다.</li>
 *   <li>1.2: {@code wireRequestSha256} = GMS에 보낼 {@code modelRequest} 본문 바이트({@link TaskMatchWireBytes})의 SHA-256. BE3가 같은 바이트를
 *       만들어 SHA를 대조하고 그 바이트를 그대로 보낸다. 준비·검증 응답의 값이 같아야 한다.</li>
 * </ul>
 * 운영 연결(원장 CALL·운영 주소·토큰)은 BE2 구조화 v1과 통합 계약이 나온 뒤에 한다.
 */
public final class TaskMatchWire {

	public static final String SCHEMA_VERSION = "task-match-1.2";
	public static final String CALL_POLICY = "BE_LEDGER_ONLY_NO_AI_SEND_OR_RETRY";

	/**
	 * 준비 응답: 원장에 고정할 값. {@code modelRequestSha256}은 AI canonical JSON 지문(검증 요청에 그대로 넣음),
	 * {@code wireRequestSha256}은 실제 송신 바이트({@code wireBody})의 SHA-256이다. 두 값의 의미는 다르다.
	 */
	public record Prepared(String schemaVersion, String promptVersion, JsonNode modelRequest, String modelRequestSha256,
						   String wireRequestSha256, byte[] wireBody) {
		public Prepared {
			Objects.requireNonNull(promptVersion);
			Objects.requireNonNull(modelRequest);
			Objects.requireNonNull(modelRequestSha256);
			Objects.requireNonNull(wireRequestSha256);
			wireBody = Objects.requireNonNull(wireBody).clone();
		}
		@Override public byte[] wireBody() { return wireBody.clone(); }
	}

	/** 9.6 업무 거절·인증·크기 오류. {@code retryable}은 같은 보관 응답의 검증 HTTP 재시도 여부일 뿐 GMS 재호출 허용이 아니다. */
	public static final class TaskMatchRejected extends RuntimeException {
		private final int httpStatus;
		private final String code;
		private final boolean retryable;

		public TaskMatchRejected(int httpStatus, String code, boolean retryable) {
			super("Task match rejected: " + httpStatus + " " + code);
			this.httpStatus = httpStatus;
			this.code = code;
			this.retryable = retryable;
		}

		public int httpStatus() { return httpStatus; }
		public String code() { return code; }
		public boolean retryable() { return retryable; }
	}

	private final JsonMapper json;

	public TaskMatchWire(JsonMapper json) {
		this.json = Objects.requireNonNull(json);
	}

	public ObjectNode fixedInput(Request request) {
		ObjectNode node = json.createObjectNode();
		node.put("companyId", request.companyId().toString());
		node.put("dataBasis", request.dataBasis().name());
		node.put("profileRevisionId", request.profileRevisionId().toString());
		node.put("companyProfileVersion", request.companyProfileVersion());
		node.put("noticeVersionId", request.noticeVersionId().toString());
		node.put("companyComparisonCompleted", request.companyComparisonCompleted());
		ArrayNode tasks = node.putArray("tasks");
		for (var task : request.tasks()) {
			// 1.2: 과업마다 허용 009가 1개 이상이어야 한다(AI는 422로 거절). 0건 과업은 9.6을 보내지 않고 보류한다
			if (task.noticeEvidenceIds().isEmpty()) throw new IllegalArgumentException("Task has no allowed notice evidence: " + task.id());
			ObjectNode t = tasks.addObject();
			t.put("id", task.id().toString());
			t.put("text", task.text());
			ids(t.putArray("noticeEvidenceIds"), task.noticeEvidenceIds());
			t.put("evidenceSource", task.evidenceSource().name());
		}
		ArrayNode projects = node.putArray("projects");
		for (var project : request.projects()) {
			ObjectNode p = projects.addObject();
			p.put("id", project.id().toString());
			p.put("title", project.title());
			p.put("description", project.description());
			p.put("sourceType", project.sourceType());
			ids(p.putArray("companyEvidenceIds"), project.companyEvidenceIds());
		}
		// 1.2: 키 필수. 비대체는 JSON null
		if (request.evidenceFallbackReason() == null) node.putNull("evidenceFallbackReason");
		else node.put("evidenceFallbackReason", request.evidenceFallbackReason());
		return node;
	}

	/** 준비 요청. {@code modelRequestSha256}·{@code modelResponse}는 넣지 않는다. */
	public ObjectNode prepareRequest(String requestId, String model, Request request) {
		ObjectNode node = json.createObjectNode();
		node.put("requestId", Objects.requireNonNull(requestId));
		node.put("schemaVersion", SCHEMA_VERSION);
		node.put("model", Objects.requireNonNull(model));
		node.set("fixedInput", fixedInput(request));
		return node;
	}

	public Prepared prepared(JsonNode response) {
		requireObject(response);
		if (!SCHEMA_VERSION.equals(text(response, "schemaVersion"))) throw invalid("schemaVersion");
		if (!CALL_POLICY.equals(text(response, "callPolicy"))) throw invalid("callPolicy");
		requireNoModelCalls(response);
		JsonNode modelRequest = response.get("modelRequest");
		if (modelRequest == null || !modelRequest.isObject()) throw invalid("modelRequest");
		if (modelRequest.path("stream").asBoolean(true)) throw invalid("modelRequest.stream");
		// 실 GMS는 max_tokens를 400으로 거절한다(AI 11-09 실측, task-match-prompt-1.0.1). 옛 본문은 원장에 등록하지 않는다
		if (modelRequest.has("max_tokens")) throw invalid("modelRequest.max_tokens");
		JsonNode limit = modelRequest.get("max_completion_tokens");
		if (limit == null || !limit.isIntegralNumber() || limit.bigIntegerValue().signum() <= 0) throw invalid("modelRequest.max_completion_tokens");
		// 회사 정보가 들어가는 요청이라 공급자 저장을 요청하지 않는 본문만 받는다(AI 송신 정책 transmission-ko-1.0)
		if (!modelRequest.path("store").isBoolean() || modelRequest.path("store").asBoolean()) throw invalid("modelRequest.store");
		String sha = text(response, "modelRequestSha256");
		if (sha == null || !sha.matches("[0-9a-f]{64}")) throw invalid("modelRequestSha256");
		String wireSha = text(response, "wireRequestSha256");
		if (wireSha == null || !wireSha.matches("[0-9a-f]{64}")) throw invalid("wireRequestSha256");
		byte[] wire = TaskMatchWireBytes.of(modelRequest);
		// BE3가 실제로 보낼 바이트가 AI가 준비한 바이트와 같아야 송신 지문이 맞는다. 다르면 보내지 않는다
		if (!wireSha.equals(a509.sai42.common.idempotency.RequestHasher.sha256(wire))) throw invalid("wireRequestSha256");
		return new Prepared(SCHEMA_VERSION, required(response, "promptVersion"), modelRequest, sha, wireSha, wire);
	}

	/** 검증 요청: 준비 때와 같은 고정 입력·model·준비 지문과 보관한 GMS 응답(JSON 객체). */
	public ObjectNode validateRequest(String requestId, String model, Request request, String modelRequestSha256, JsonNode modelResponse) {
		requireObject(modelResponse);
		ObjectNode node = prepareRequest(requestId, model, request);
		node.put("modelRequestSha256", Objects.requireNonNull(modelRequestSha256));
		node.set("modelResponse", modelResponse);
		return node;
	}

	/** 정상 검증 응답(HTTP 200) → 소비 응답. 과업 집합·근거 범위는 {@code TaskMatchResponseValidator}가 다시 본다. */
	public Response response(JsonNode body) {
		requireObject(body);
		if (!SCHEMA_VERSION.equals(text(body, "schemaVersion"))) throw invalid("schemaVersion");
		if (!"BE3".equals(text(body, "aggregateOwner"))) throw invalid("aggregateOwner");
		if (!body.path("weightsUsed").isBoolean() || body.path("weightsUsed").asBoolean()) throw invalid("weightsUsed");
		// 검증 단계에서도 AI는 GMS를 부르지 않는다(BE_LEDGER_ONLY). 누락·0 아님·정수 아님은 정책 위반으로 받지 않는다
		requireNoModelCalls(body);
		// 1.2: 검증 응답에도 송신 바이트 지문이 온다. 준비 응답의 값과 같은지는 호출자(원장 클라이언트)가 대조한다
		String wireSha = text(body, "wireRequestSha256");
		if (wireSha == null || !wireSha.matches("[0-9a-f]{64}")) throw invalid("wireRequestSha256");
		JsonNode matches = body.get("matches");
		if (matches == null || !matches.isArray()) throw invalid("matches");
		List<Match> result = new ArrayList<>();
		for (JsonNode m : matches) {
			requireObject(m);
			if (!m.path("comparable").isBoolean()) throw invalid("matches.comparable");
			JsonNode relevance = m.get("relevance");
			JsonNode reason = m.get("nonComparableReason");
			result.add(new Match(uuid(required(m, "taskId")), m.get("comparable").asBoolean(),
				relevance == null || relevance.isNull() ? null : Relevance.valueOf(relevance.asString()),
				reason == null || reason.isNull() ? null : reason.asString(),
				uuids(m, "noticeEvidenceIds"), uuids(m, "companyEvidenceIds"), uuids(m, "projectIds")));
		}
		return new Response(result, required(body, "modelVersion"), required(body, "promptVersion"));
	}

	/** 오류 봉투 {@code {success:false, error:{code, retryable, ...}}} → 예외. 봉투가 아니면 형식 오류다. */
	public TaskMatchRejected rejected(int httpStatus, JsonNode body) {
		if (body == null || !body.isObject() || !body.path("success").isBoolean() || body.path("success").asBoolean())
			throw invalid("error envelope");
		JsonNode error = body.get("error");
		if (error == null || !error.isObject()) throw invalid("error");
		return new TaskMatchRejected(httpStatus, required(error, "code"), error.path("retryable").asBoolean(false));
	}

	private void ids(ArrayNode array, Set<UUID> ids) {
		ids.stream().sorted(Comparator.comparing(UUID::toString)).forEach(id -> array.add(id.toString()));
	}

	private static Set<UUID> uuids(JsonNode node, String field) {
		JsonNode array = node.get(field);
		if (array == null || !array.isArray()) throw invalid(field);
		Set<UUID> ids = new LinkedHashSet<>();
		for (JsonNode id : array) {
			if (!id.isString() || !ids.add(uuid(id.asString()))) throw invalid(field);
		}
		return ids;
	}

	private static UUID uuid(String value) {
		UUID id = UUID.fromString(value);
		if (!id.toString().equals(value)) throw invalid("uuid");
		return id;
	}

	private static String text(JsonNode node, String field) {
		JsonNode value = node.get(field);
		return value != null && value.isString() ? value.asString() : null;
	}

	private static String required(JsonNode node, String field) {
		String value = text(node, field);
		if (value == null || value.isBlank()) throw invalid(field);
		return value;
	}

	/** {@code modelCalls}가 정수 0이어야 한다. 실수 {@code 0.0}·문자열 {@code "0"}·누락은 거절한다. */
	private static void requireNoModelCalls(JsonNode body) {
		JsonNode calls = body.get("modelCalls");
		// 큰 정수(예: 2^64)가 long으로 잘려 0이 되지 않도록 BigInteger로 비교한다
		if (calls == null || !calls.isIntegralNumber() || calls.bigIntegerValue().signum() != 0) throw invalid("modelCalls");
	}

	private static void requireObject(JsonNode node) {
		if (node == null || !node.isObject()) throw invalid("object");
	}

	private static IllegalStateException invalid(String what) {
		return new IllegalStateException("Task match wire field is missing or invalid: " + what);
	}
}

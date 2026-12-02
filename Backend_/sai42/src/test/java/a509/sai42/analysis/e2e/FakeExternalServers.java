package a509.sai42.analysis.e2e;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import a509.sai42.analysis.eligibility.JudgmentStatus;
import a509.sai42.analysis.taskfit.integration.TaskMatchWireBytes;
import a509.sai42.common.idempotency.RequestHasher;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 종단 시험의 외부 대역: GMS(1단계 추출 {@code /responses}, 분류·채점·9.6 {@code /chat/completions})와 AI 9.6(준비·후처리)을
 * 127.0.0.1의 실제 HTTP 서버로 띄운다. 유료 호출은 하나도 나가지 않으며, 호출 종류마다 횟수를 센다.
 * <ul>
 *   <li>분류 응답은 BE3 서버 판정(추출 승인 조립기가 만든 값, 시험이 {@link #judgments}로 넘김)을 그대로 따른다(010 규칙: 다르면 보류).</li>
 *   <li>채점 응답은 계획의 항목마다 근거 하나로 점수를 매긴다(scoring-v6 정성 항목은 범위 최저점). 정성 비율 요청(DATA schemaVersion
 *       {@code scoring-qualitative-ratio-request-v1})이면 점수 없이 비율로 답한다.</li>
 *   <li>9.6 준비는 고정 입력으로 GMS 본문을 만들고 송신 바이트 지문을 계산하며, 후처리는 요청의 과업·실적으로 대응 결과를 만든다.</li>
 * </ul>
 */
final class FakeExternalServers implements AutoCloseable {

	static final String MODEL = "e2e-synthetic-model";
	static final String API_KEY = "e2e-gms-key";
	static final String INTERNAL_TOKEN = "e2e-internal-token";
	/** 9.6 GMS 본문의 시스템 문장(분류·채점 본문과 구별하는 표지). */
	static final String TASK_MATCH_SYSTEM = "E2E task-match synthetic prompt";

	private static final JsonMapper JSON = new JsonMapper();

	final AtomicInteger extraction = new AtomicInteger();
	final AtomicInteger classification = new AtomicInteger();
	final AtomicInteger scoring = new AtomicInteger();
	final AtomicInteger taskMatchGms = new AtomicInteger();
	final AtomicInteger prepare = new AtomicInteger();
	final AtomicInteger finish = new AtomicInteger();
	final List<String> unexpected = new CopyOnWriteArrayList<>();

	/** 추출 응답 본문(요청 ID·문서 목록 해시는 요청 DATA에서 채움). 시나리오마다 시험이 정한다. */
	volatile Supplier<ObjectNode> extractionAnswer;
	/** 분류에 그대로 따를 BE3 서버 판정(규칙 ID → 판정, null = 해당 없음). */
	volatile Map<UUID, JudgmentStatus> judgments = Map.of();
	/** 9.6 후처리에서 비교 불가(사유 NOTICE_TEXT_AMBIGUOUS)로 돌려줄 과업 ID. */
	volatile Set<UUID> nonComparableTasks = Set.of();
	/** 9.6 후처리가 앞으로 몇 번 503을 돌려줄지(연결 장애 흉내). */
	final AtomicInteger finishFailures = new AtomicInteger();
	/** 정성 비율 요청 DATA 스키마 버전(이 값이면 비율 채점으로 답한다). */
	static final String RATIO_REQUEST_SCHEMA = "scoring-qualitative-ratio-request-v1";
	/** 비율 응답이 평가한 항목에 주는 비율. */
	static final int RATIO = 50;
	/** 비율 응답에서 평가 불가로 돌려줄 공식 항목 ID. */
	volatile Set<UUID> ratioNotEvaluable = Set.of();
	/** 받은 비율 요청 DATA(시험이 계약 모양·항목을 확인한다). */
	final List<JsonNode> ratioRequests = new CopyOnWriteArrayList<>();
	/** 받은 점수 채점 요청 DATA(scoring-v6: 정성 항목의 estimateBand를 시험이 확인한다). */
	final List<JsonNode> scoringRequests = new CopyOnWriteArrayList<>();
	/** 분류가 공식 항목을 평가 가능으로 대응할지(거짓이면 회사 근거가 있어도 평가 불가로 낸다). */
	volatile boolean officialEvaluable = true;

	private final HttpServer server;

	FakeExternalServers() {
		try {
			server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		} catch (IOException e) {
			throw new IllegalStateException(e);
		}
		server.createContext("/v1/chat/completions", this::chat);
		server.createContext("/v1/responses", this::responses);
		server.createContext("/internal/v1/task-matches/prepare", this::prepare);
		server.createContext("/internal/v1/task-matches", this::finish);
		server.createContext("/", exchange -> {
			unexpected.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
			reply(exchange, 404, JSON.createObjectNode());
		});
		server.start();
	}

	String gmsBaseUrl() {
		return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
	}

	String aiBaseUrl() {
		return "http://127.0.0.1:" + server.getAddress().getPort();
	}

	void reset() {
		for (var counter : List.of(extraction, classification, scoring, taskMatchGms, prepare, finish, finishFailures)) counter.set(0);
		unexpected.clear();
		judgments = Map.of();
		nonComparableTasks = Set.of();
		ratioNotEvaluable = Set.of();
		ratioRequests.clear();
		scoringRequests.clear();
		officialEvaluable = true;
	}

	@Override
	public void close() {
		server.stop(0);
	}

	// ---- GMS ----

	private void responses(HttpExchange exchange) throws IOException {
		JsonNode body = read(exchange);
		if (!authorized(exchange, API_KEY)) return;
		extraction.incrementAndGet();
		String text = body.path("input").path(0).path("content").path(0).path("text").asString();
		JsonNode data = JSON.readTree(text.substring(text.indexOf('\n') + 1));
		ObjectNode answer = extractionAnswer.get();
		answer.put("requestId", data.path("requestId").asString());
		answer.put("documentManifestHash", data.path("documentManifestHash").asString());
		ObjectNode root = JSON.createObjectNode();
		root.put("id", "resp-" + UUID.randomUUID());
		root.put("object", "response");
		root.put("status", "completed");
		root.put("model", MODEL);
		ObjectNode message = root.putArray("output").addObject();
		message.put("type", "message");
		message.put("role", "assistant");
		ObjectNode part = message.putArray("content").addObject();
		part.put("type", "output_text");
		part.put("text", JSON.writeValueAsString(answer));
		reply(exchange, 200, root);
	}

	private void chat(HttpExchange exchange) throws IOException {
		JsonNode body = read(exchange);
		if (!authorized(exchange, API_KEY)) return;
		String system = body.path("messages").path(0).path("content").asString();
		String content;
		if (TASK_MATCH_SYSTEM.equals(system)) {
			taskMatchGms.incrementAndGet();
			content = "{\"matches\":\"synthetic model output; the AI postprocess decides\"}";
		} else {
			String user = body.path("messages").path(1).path("content").asString();
			JsonNode data = JSON.readTree(user.substring(user.indexOf('\n') + 1));
			if (data.has("classificationRequestId")) {
				classification.incrementAndGet();
				content = JSON.writeValueAsString(classificationAnswer(data));
			} else if (RATIO_REQUEST_SCHEMA.equals(data.path("schemaVersion").asString())) {
				// 정성 비율 채점(scoring-qualitative-ratio-v1, 11-12): DATA의 schemaVersion으로 구별한다
				scoring.incrementAndGet();
				ratioRequests.add(data);
				content = JSON.writeValueAsString(ratioAnswer(data));
			} else if (data.has("scoringRequestId")) {
				scoring.incrementAndGet();
				scoringRequests.add(data);
				content = JSON.writeValueAsString(scoringAnswer(data));
			} else {
				unexpected.add("chat without a known DATA shape");
				reply(exchange, 400, JSON.createObjectNode());
				return;
			}
		}
		ObjectNode root = JSON.createObjectNode();
		root.put("id", "chatcmpl-" + UUID.randomUUID());
		root.put("object", "chat.completion");
		root.put("model", MODEL);
		ObjectNode choice = root.putArray("choices").addObject();
		choice.put("index", 0);
		choice.put("finish_reason", "stop");
		ObjectNode message = choice.putObject("message");
		message.put("role", "assistant");
		message.put("content", content);
		ObjectNode usage = root.putObject("usage");
		usage.put("prompt_tokens", 100);
		usage.put("completion_tokens", 50);
		reply(exchange, 200, root);
	}

	/** 서버 판정을 그대로 따른 분류 응답. 충족·미충족 판정은 회사 근거 하나를 인용한다. */
	private ObjectNode classificationAnswer(JsonNode data) {
		List<JsonNode> company = new ArrayList<>();
		for (JsonNode e : data.path("allowedEvidence")) if ("COMPANY".equals(e.path("ref").path("domain").asString())) company.add(e.path("ref"));
		ObjectNode answer = JSON.createObjectNode();
		for (String field : List.of("classificationRequestId", "inputHash", "classificationPolicyVersion", "promptVersion")) {
			answer.put(field, data.path(field).asString());
		}
		ArrayNode gates = answer.putArray("gateCandidates");
		for (JsonNode rule : data.path("eligibilityRules")) {
			UUID id = UUID.fromString(rule.path("ruleId").asString());
			if (!judgments.containsKey(id)) unexpected.add("classification rule without a server judgment: " + id);
			JudgmentStatus status = judgments.get(id);
			ObjectNode gate = gates.addObject();
			gate.put("ruleId", id.toString());
			if (status == null) gate.putNull("candidate");
			else gate.put("candidate", status.name());
			gate.put("notApplicable", status == null);
			gate.put("reason", "종단 시험 합성 판단");
			ArrayNode evidence = gate.putArray("evidence");
			if (status != null && !company.isEmpty()) evidence.add(company.getFirst().deepCopy());
		}
		ArrayNode officials = answer.putArray("officialMappings");
		for (JsonNode criterion : data.path("officialCriteria")) {
			String id = criterion.path("criterionId").asString();
			boolean evaluable = officialEvaluable && !company.isEmpty();
			ObjectNode mapping = officials.addObject();
			mapping.put("criterionId", id);
			mapping.putArray("criteriaCodes");
			mapping.put("evaluable", evaluable);
			mapping.put("reason", evaluable ? "종단 시험 합성 대응" : "회사 근거 없음");
			ArrayNode evidence = mapping.putArray("companyEvidence");
			if (evaluable && !company.isEmpty()) evidence.add(company.getFirst().deepCopy());
		}
		answer.putArray("bonusCandidates");
		answer.putArray("overlapMap");
		answer.putArray("unresolved");
		return answer;
	}

	/**
	 * 비율 응답(scoring-qualitative-ratio-response-v1): 항목마다 첫 허용 회사 근거로 {@link #RATIO}%를 준다. {@link #ratioNotEvaluable}에 있거나
	 * 허용 근거가 없는 항목은 평가 불가(근거 부족, 비율 null). 점수 칸은 없다(BE3가 계산).
	 */
	private ObjectNode ratioAnswer(JsonNode data) {
		ObjectNode answer = JSON.createObjectNode();
		answer.put("schemaVersion", "scoring-qualitative-ratio-response-v1");
		answer.put("promptVersion", data.path("promptVersion").asString());
		answer.put("rubricVersion", data.path("rubricVersion").asString());
		answer.put("scoringRequestId", data.path("scoringRequestId").asString());
		answer.put("planHash", data.path("planHash").asString());
		ArrayNode official = answer.putArray("officialScores");
		for (JsonNode item : data.path("officialItems")) {
			ObjectNode score = official.addObject();
			score.put("itemRef", item.path("itemRef").asString());
			JsonNode first = item.path("allowedEvidence").path(0);
			boolean evaluated = !first.isMissingNode() && !ratioNotEvaluable.contains(UUID.fromString(item.path("itemRef").asString()));
			score.put("status", evaluated ? "EVALUATED" : "NOT_EVALUABLE");
			if (evaluated) score.put("ratioPercent", RATIO);
			else score.putNull("ratioPercent");
			score.put("reasonCode", evaluated ? "RUBRIC_MATCH" : "COMPANY_EVIDENCE_INSUFFICIENT");
			score.put("reason", evaluated ? "종단 시험 합성 비율" : "종단 시험 합성 평가 불가");
			ArrayNode refs = score.putArray("evidence");
			if (evaluated) refs.add(first.path("ref").deepCopy());
		}
		answer.putArray("bonusScores");
		answer.putArray("inputLimitations").add("종단 시험 합성 응답");
		answer.putNull("recommendationSummary");
		return answer;
	}

	/** 계획의 모든 항목에 첫 허용 근거로 점수를 준다(상한과 3.5 중 작은 값). */
	private ObjectNode scoringAnswer(JsonNode plan) {
		ObjectNode answer = JSON.createObjectNode();
		answer.put("scoringRequestId", plan.path("scoringRequestId").asString());
		answer.put("planHash", plan.path("planHash").asString());
		ArrayNode official = answer.putArray("officialScores");
		for (JsonNode item : plan.path("officialItems")) official.add(score(item, item.path("maxScore").decimalValue()));
		ArrayNode bonus = answer.putArray("bonusScores");
		for (JsonNode item : plan.path("bonusItems")) bonus.add(score(item, item.path("cap").decimalValue()));
		answer.putArray("inputLimitations").add("종단 시험 합성 응답");
		return answer;
	}

	private static ObjectNode score(JsonNode item, java.math.BigDecimal upper) {
		ObjectNode score = JSON.createObjectNode();
		score.put("itemRef", item.path("itemRef").asString());
		JsonNode first = item.path("allowedEvidence").path(0).path("ref");
		score.put("status", "EVALUATED");
		// scoring-v6 정성 추정 항목(estimateBand)은 범위 최저점(배점의 65%)을 준다. 근거 없는 최저점도 허용된다
		JsonNode band = item.path("estimateBand");
		if (!band.isMissingNode()) score.put("score", band.path("minimum").decimalValue());
		else score.put("score", first.isMissingNode() ? java.math.BigDecimal.ZERO : upper.min(new java.math.BigDecimal("3.5")));
		score.put("reason", "종단 시험 합성 채점");
		ArrayNode refs = score.putArray("evidence");
		if (!first.isMissingNode()) refs.add(first.deepCopy());
		return score;
	}

	// ---- AI 9.6 ----

	private void prepare(HttpExchange exchange) throws IOException {
		JsonNode body = read(exchange);
		if (!authorized(exchange, INTERNAL_TOKEN)) return;
		prepare.incrementAndGet();
		ObjectNode modelRequest = modelRequest(body);
		String wireSha = RequestHasher.sha256(TaskMatchWireBytes.of(modelRequest));
		ObjectNode root = JSON.createObjectNode();
		root.put("schemaVersion", "task-match-1.2");
		root.put("promptVersion", "task-match-prompt-e2e");
		root.put("requestId", body.path("requestId").asString());
		root.put("transmissionPolicyVersion", "transmission-ko-1.0");
		root.put("wireRequestSha256", wireSha);
		root.set("modelRequest", modelRequest);
		root.put("modelRequestSha256", wireSha);
		root.put("callPolicy", "BE_LEDGER_ONLY_NO_AI_SEND_OR_RETRY");
		root.put("modelCalls", 0);
		reply(exchange, 200, root);
	}

	private void finish(HttpExchange exchange) throws IOException {
		JsonNode body = read(exchange);
		if (!authorized(exchange, INTERNAL_TOKEN)) return;
		finish.incrementAndGet();
		if (finishFailures.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
			ObjectNode error = JSON.createObjectNode();
			error.put("success", false);
			error.putObject("error").put("code", "UPSTREAM_UNAVAILABLE").put("retryable", true);
			reply(exchange, 503, error);
			return;
		}
		JsonNode fixed = body.path("fixedInput");
		List<String> projects = new ArrayList<>(), evidence = new ArrayList<>();
		for (JsonNode project : fixed.path("projects")) {
			projects.add(project.path("id").asString());
			project.path("companyEvidenceIds").forEach(id -> evidence.add(id.asString()));
		}
		String wireSha = RequestHasher.sha256(TaskMatchWireBytes.of(modelRequest(body)));
		ObjectNode root = JSON.createObjectNode();
		root.put("schemaVersion", "task-match-1.2");
		root.put("requestId", body.path("requestId").asString());
		ArrayNode matches = root.putArray("matches");
		for (JsonNode task : fixed.path("tasks")) {
			UUID id = UUID.fromString(task.path("id").asString());
			ObjectNode match = matches.addObject();
			match.put("taskId", id.toString());
			ArrayNode notice = match.putArray("noticeEvidenceIds");
			ArrayNode company = match.putArray("companyEvidenceIds");
			ArrayNode projectIds = match.putArray("projectIds");
			if (nonComparableTasks.contains(id) || projects.isEmpty()) {
				match.put("comparable", false);
				match.putNull("relevance");
				match.put("nonComparableReason", "NOTICE_TEXT_AMBIGUOUS");
			} else {
				match.put("comparable", true);
				match.put("relevance", "DIRECT");
				match.putNull("nonComparableReason");
				notice.add(task.path("noticeEvidenceIds").path(0).asString());
				company.add(evidence.getFirst());
				projectIds.add(projects.getFirst());
			}
			match.put("reason", "종단 시험 합성 비교");
		}
		root.put("modelVersion", MODEL);
		root.put("promptVersion", "task-match-prompt-e2e");
		root.put("reasonVisibility", "INTERNAL_ONLY");
		root.put("humanReview", "PENDING");
		root.put("modelCalls", 0);
		root.put("aggregateOwner", "BE3");
		root.put("weightsUsed", false);
		root.put("resultId", "task-" + UUID.randomUUID());
		root.put("transmissionPolicyVersion", "transmission-ko-1.0");
		root.putNull("providerUsage");
		root.put("wireRequestSha256", wireSha);
		root.put("resultContentSha256", "c".repeat(64));
		reply(exchange, 200, root);
	}

	/** 준비·후처리가 같은 고정 입력에서 같은 GMS 본문을 만든다(같은 송신 지문). */
	private static ObjectNode modelRequest(JsonNode body) {
		ObjectNode request = JSON.createObjectNode();
		request.put("model", body.path("model").asString());
		ArrayNode messages = request.putArray("messages");
		messages.addObject().put("role", "system").put("content", TASK_MATCH_SYSTEM);
		messages.addObject().put("role", "user").put("content", JSON.writeValueAsString(body.path("fixedInput")));
		request.putObject("response_format").put("type", "json_object");
		request.put("max_completion_tokens", 8000);
		request.put("stream", false);
		request.put("store", false);
		return request;
	}

	// ---- HTTP ----

	private JsonNode read(HttpExchange exchange) throws IOException {
		try (InputStream in = exchange.getRequestBody()) {
			return JSON.readTree(in.readAllBytes());
		}
	}

	private boolean authorized(HttpExchange exchange, String token) throws IOException {
		if (("Bearer " + token).equals(exchange.getRequestHeaders().getFirst("Authorization"))) return true;
		unexpected.add("unauthorized " + exchange.getRequestURI());
		reply(exchange, 401, JSON.createObjectNode());
		return false;
	}

	private static void reply(HttpExchange exchange, int status, JsonNode body) throws IOException {
		byte[] bytes = JSON.writeValueAsBytes(body);
		exchange.getResponseHeaders().add("Content-Type", "application/json");
		exchange.sendResponseHeaders(status, bytes.length);
		try (OutputStream out = exchange.getResponseBody()) {
			out.write(bytes);
		}
	}

	static Map<String, Integer> counts(FakeExternalServers s) {
		Map<String, Integer> counts = new LinkedHashMap<>();
		counts.put("extraction", s.extraction.get());
		counts.put("classification", s.classification.get());
		counts.put("scoring", s.scoring.get());
		counts.put("taskMatchGms", s.taskMatchGms.get());
		counts.put("prepare", s.prepare.get());
		counts.put("finish", s.finish.get());
		return counts;
	}
}

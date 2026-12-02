package a509.sai42.notice.structuring;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

import a509.sai42.integration.ai.parse.JsonCanonicalization;
import a509.sai42.notice.structuring.PostprocessRequest.RequestedInput;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 구조화 실행기 ② 응답 검증(AI 11-10 v2 계약 {@code postprocess/v2}, 11-09 v1 계약, 매핑표 9.2·9.4). DB를 읽거나 쓰지 않는 순수 검증이다 — resultId 잠금·
 * 유일성(같은 ID·같은 지문 무시 / 다른 지문 충돌)은 ③ 저장에서 {@link #compareExisting}로 판단한다.
 *
 * <p>소비 순서(계약): 스키마 버전·단계 → FINAL이면 resultId → 내용 지문·resultId 재계산 → 공고·시도·요청 대조 → RI 원본 대조.</p>
 * <ul>
 *   <li><b>PREPARING</b>: 다음 단계 호출이 필요한 준비 응답. 저장 대상이 아니다({@link Phase#PREPARING}, nextModelRequest 반환).</li>
 *   <li><b>FINAL</b>: 성공·부분·실패·예산 차단·취소 모두 포함 — 통과해도 봉인 허가가 아니다(입력 완료·영역·검수는 ③).
 *       resultId가 없으면 시도 실패({@code RESULT_ID_MISSING}).</li>
 *   <li><b>지문</b>: {@code resultContentSha256} = requestId·timing·resultContentSha256를 뺀 본문(resultId 포함)의 JCS SHA-256.
 *       resultId = UUIDv5(고정 namespace, requestId·timing·resultId·resultContentSha256를 뺀 본문의 JCS SHA-256 소문자 hex).</li>
 *   <li><b>RI</b>: 요청 RI마다 1개. 모르는·중복 키는 거부. 빠진 키는 {@code NOT_PROCESSED}·미완료로 채우되 AI 원래 응답·지문은 다시 쓰지 않고
 *       {@link Outcome#filledByConsumer()}로 진단을 남긴다. processedScope의 문서·버전·P·지문·필수 영역은 요청과 같아야 한다(필수 영역 축소 금지).</li>
 * </ul>
 */
@Component
public class PostprocessResponseValidator {

	/** 11-10 v2 계약(요청 major 2)의 응답 버전. */
	public static final String SCHEMA_VERSION = "postprocess/v2";
	/** 11-12 v3 계약(요청 major 3, profile v5)의 응답 버전. v2 검사를 모두 적용하고 공동실적 조건 검사를 더한다. */
	public static final String SCHEMA_VERSION_V3 = "postprocess/v3";
	/** 11-09 v1 계약(요청 major 1)의 응답 버전. 새 AI는 major 1 생성을 막고, 보관 응답 재생·기존 시험에만 남는다. */
	public static final String SCHEMA_VERSION_V1 = "postprocess/v1";
	/** v2 다음 모델 요청 단계 이름. */
	static final Set<String> MODEL_STAGES = Set.of("stage1", "stage2");
	/**
	 * v2가 지원하는 응답 정책 버전(AI 11-10 계약·공백 보완 329). 응답 {@code versions}의 칸 → 허용값.
	 * 빠지거나 다른 값이면 결과 지문이 맞아도 거절한다(BE3 리뷰 P2: 지원하지 않는 정책으로 만든 결과를 저장하지 않음).
	 * 정책을 올리면 여기에 값을 더한다. v1 재생에는 적용하지 않는다.
	 */
	static final Map<String, Set<String>> V2_POLICY_VERSIONS = Map.of(
		"transmissionPolicyVersion", Set.of("transmission-ko-1.0"),
		"evidenceEligibilityVersion", Set.of("be2-009-btrim-1"));

	private static void checkPolicyVersions(JsonNode response) {
		JsonNode versions = response.path("versions");
		for (var policy : V2_POLICY_VERSIONS.entrySet()) {
			String value = text(versions, policy.getKey());
			if (value == null || !policy.getValue().contains(value)) {
				throw new Rejected("POLICY_VERSION_UNSUPPORTED", Map.of(policy.getKey(), value == null ? "MISSING" : value));
			}
		}
	}
	/** 계약 resultId UUIDv5 namespace. */
	static final UUID RESULT_ID_NAMESPACE = UUID.fromString("07ca556b-f9da-53d3-b481-02456159be91");
	private static final Pattern SHA256 = Pattern.compile("^[0-9a-f]{64}$");
	static final String PROCESSED = "PROCESSED";
	/** 계약 outcomeStatus 허용값. */
	static final Set<String> OUTCOME_STATUSES = Set.of(PROCESSED, "PARTIAL", "NOT_PROCESSED");
	private static final TypeReference<LinkedHashMap<String, Object>> MAP = new TypeReference<>() {
	};

	public enum Phase {
		PREPARING, FINAL
	}

	/**
	 * @param filledByConsumer AI 응답에 이 RI가 없어 BE가 NOT_PROCESSED·false로 채움(소비 진단)
	 */
	public record Outcome(String inputKey, String outcomeStatus, boolean outcomeComplete, JsonNode processedScope,
						  boolean filledByConsumer) {
	}

	/**
	 * 검증 통과 결과. FINAL이어도 봉인 허가가 아니다.
	 *
	 * @param areaReadiness 영역(AI 이름: OVERVIEW·ELIGIBILITY·TASK·EVALUATION·SUBMISSION·DELIVERABLE 등) → inputReadiness.status
	 *                      (참고값, S2 증명을 대신하지 않음)
	 */
	public record Validated(Phase phase, UUID resultId, String resultContentSha256, List<Outcome> outcomes,
							Map<String, String> areaReadiness, JsonNode nextModelRequest, JsonNode response) {
	}

	/** 같은 resultId가 이미 R에 있을 때의 판단. */
	public enum Existing {
		NEW, SAME_IGNORE, CONFLICT
	}

	private final JsonMapper jsonMapper;

	public PostprocessResponseValidator(JsonMapper jsonMapper) {
		this.jsonMapper = jsonMapper;
	}

	/**
	 * @param request  보낸 요청(공고·시도·요청 ID·RI 원본)
	 * @param response AI 응답 본문
	 * @throws Rejected 계약 위반(코드)
	 */
	public Validated validate(PostprocessRequest request, JsonNode response) {
		Objects.requireNonNull(request, "request");
		if (response == null || !response.isObject()) {
			throw new Rejected("RESPONSE_NOT_OBJECT");
		}
		// 응답 버전은 보낸 요청의 major를 따른다(major 2 → postprocess/v2). 옛 결과를 새 버전으로 다시 붙이지 않는다(AI 11-10)
		String expectedVersion = expectedSchemaVersion(request);
		if (!expectedVersion.equals(text(response, "postprocessSchemaVersion"))) {
			throw new Rejected("SCHEMA_VERSION_MISMATCH");
		}
		requireEcho(response, "requestId", request.requestId());
		requireEcho(response, "noticeVersionId", request.noticeVersionId());
		requireEcho(response, "structuringAttemptId", request.structuringAttemptId());
		// v2 이상(v2·v3)에 같은 검사를 적용한다. v1 재생에만 빼고 둔다
		boolean v2 = !SCHEMA_VERSION_V1.equals(expectedVersion);
		if (v2) {
			checkPolicyVersions(response);
		}
		String phaseText = text(response, "responsePhase");
		if ("PREPARING".equals(phaseText)) {
			JsonNode next = response.get("nextModelRequest");
			if (v2) {
				checkNextModelRequest(next);
			}
			return new Validated(Phase.PREPARING, null, null, List.of(), Map.of(), next, response);
		}
		if (!"FINAL".equals(phaseText)) {
			throw new Rejected("RESPONSE_PHASE_INVALID");
		}
		// v2: FINAL이면 더 부를 모델이 없다(stage2 생략 포함). 다음 요청이 같이 오면 단계가 어긋난 응답이다
		if (v2 && response.hasNonNull("nextModelRequest")) {
			throw new Rejected("FINAL_HAS_NEXT_MODEL_REQUEST");
		}
		String resultIdText = text(response, "resultId");
		if (resultIdText == null) {
			throw new Rejected("RESULT_ID_MISSING");
		}
		UUID resultId;
		try {
			resultId = UUID.fromString(resultIdText);
		} catch (IllegalArgumentException e) {
			throw new Rejected("RESULT_ID_INVALID");
		}
		String contentSha = text(response, "resultContentSha256");
		if (contentSha == null || !SHA256.matcher(contentSha).matches()) {
			throw new Rejected("CONTENT_SHA_INVALID");
		}
		Map<String, Object> body = jsonMapper.convertValue(response, MAP);
		if (!contentSha.equals(contentSha256(body))) {
			throw new Rejected("CONTENT_SHA_MISMATCH");
		}
		if (!resultId.equals(resultId(body))) {
			throw new Rejected("RESULT_ID_MISMATCH");
		}
		checkEvaluationStages(response);
		if (SCHEMA_VERSION_V3.equals(expectedVersion)) {
			checkJointPerformanceConditions(response);
		}
		List<Outcome> outcomes = outcomes(request, response);
		return new Validated(Phase.FINAL, resultId, contentSha, outcomes, areaReadiness(response), null, response);
	}

	static String expectedSchemaVersion(PostprocessRequest request) {
		return switch (request.postprocessSchemaMajor()) {
			case 3 -> SCHEMA_VERSION_V3;
			case 2 -> SCHEMA_VERSION;
			case 1 -> SCHEMA_VERSION_V1;
			default -> throw new Rejected("REQUEST_SCHEMA_MAJOR_UNSUPPORTED");
		};
	}

	/**
	 * v2 준비 응답의 다음 모델 요청(AI 11-10): 단계(stage1·stage2), 보낼 본문({@code request} 객체), AI 요청 SHA와 wire SHA(64자 소문자 hex).
	 * 실제로 보낼 바이트와 wire SHA 대조는 송신 직전 {@link StructuringModelRequest#prepare}가 한다.
	 */
	private static void checkNextModelRequest(JsonNode next) {
		// Set.of(...).contains(null)은 예외를 던지므로 stage가 없거나 문자열이 아니면 먼저 거절한다(AI 리뷰 P2)
		String stage = next == null || !next.isObject() ? null : text(next, "stage");
		if (stage == null || !MODEL_STAGES.contains(stage)
			|| !next.path("request").isObject() || !isSha(text(next, "requestSha256"))
			|| !isSha(text(next, "wireRequestSha256"))) {
			throw new Rejected("NEXT_MODEL_REQUEST_INVALID");
		}
	}

	/**
	 * v3 공동실적 조건(AI·BE3 11-12 최종 기준): 비교 조건의 {@code jointPerformance}가 CONDITIONAL이면
	 * {@code jointPerformanceCondition={text, evidenceKeys}}가 있어야 하고, text는 비어 있지 않으며 evidenceKeys는 비어 있지 않은
	 * 문자열 목록이자 그 노드 {@code evidenceKeys}의 부분집합이어야 한다. CONDITIONAL이 아니면 null이어야 한다.
	 * AI는 조건 문장·근거 검사에 실패하면 OTHER로 바꿔 보내므로(영역 차단 없음), 여기 걸리는 것은 변환되지 않은 잘못된 조건이다 —
	 * 잘못된 조건 문장·근거를 유효한 값으로 저장하지 않게 응답을 거절한다.
	 */
	static void checkJointPerformanceConditions(JsonNode response) {
		for (JsonNode node : response.path("eligibilityTree").path("tree").path("nodes")) {
			JsonNode comparison = node.path("comparison");
			if (!comparison.isObject()) {
				continue;
			}
			JsonNode condition = comparison.path("jointPerformanceCondition");
			boolean conditional = "CONDITIONAL".equals(text(comparison, "jointPerformance"));
			if (!conditional) {
				if (!condition.isMissingNode() && !condition.isNull()) {
					throw new Rejected("JOINT_PERFORMANCE_CONDITION_UNEXPECTED", Map.of("nodeId", nodeId(node)));
				}
				continue;
			}
			Set<String> nodeKeys = new java.util.HashSet<>();
			node.path("evidenceKeys").forEach(k -> {
				if (k.isString()) {
					nodeKeys.add(k.asString());
				}
			});
			JsonNode keys = condition.path("evidenceKeys");
			String conditionText = text(condition, "text");
			boolean valid = condition.isObject() && conditionText != null && !conditionText.isBlank() && keys.isArray() && !keys.isEmpty();
			if (valid) {
				for (JsonNode k : keys) {
					valid &= k.isString() && nodeKeys.contains(k.asString());
				}
			}
			if (!valid) {
				throw new Rejected("JOINT_PERFORMANCE_CONDITION_INVALID", Map.of("nodeId", nodeId(node)));
			}
		}
	}

	private static String nodeId(JsonNode node) {
		String id = text(node, "id");
		return id == null ? text(node, "nodeId") == null ? "UNKNOWN" : text(node, "nodeId") : id;
	}

	private static boolean isSha(String value) {
		return value != null && SHA256.matcher(value).matches();
	}

	/**
	 * 012 평가 단계(AI 11-09): {@code evaluationPoints[].candidates[].evaluationStage}는 TECHNICAL·PRICE·null.
	 * 그 밖의 값은 거절. 칸이 없으면 null로 본다(추정하지 않음).
	 */
	private static void checkEvaluationStages(JsonNode response) {
		for (JsonNode point : response.path("evaluationPoints")) {
			for (JsonNode c : point.path("candidates")) {
				JsonNode stage = c.path("evaluationStage");
				if (stage.isMissingNode() || stage.isNull()) {
					continue;
				}
				if (!stage.isString() || !PostprocessResultMapper.EVALUATION_STAGES.contains(stage.asString())) {
					throw new Rejected("EVALUATION_STAGE_INVALID");
				}
			}
		}
	}

	/** ③ 저장에서: 같은 resultId의 기존 R 지문과 비교. */
	public static Existing compareExisting(String existingContentSha256, String newContentSha256) {
		if (existingContentSha256 == null) {
			return Existing.NEW;
		}
		return existingContentSha256.equals(newContentSha256) ? Existing.SAME_IGNORE : Existing.CONFLICT;
	}

	/** requestId·timing·resultContentSha256를 뺀 본문(resultId 포함)의 JCS SHA-256. */
	static String contentSha256(Map<String, Object> body) {
		Map<String, Object> copy = new LinkedHashMap<>(body);
		copy.remove("requestId");
		copy.remove("timing");
		copy.remove("resultContentSha256");
		return JsonCanonicalization.sha256Hex(copy);
	}

	/** UUIDv5(namespace, requestId·timing·resultId·resultContentSha256를 뺀 본문의 JCS SHA-256 소문자 hex). */
	static UUID resultId(Map<String, Object> body) {
		Map<String, Object> copy = new LinkedHashMap<>(body);
		copy.remove("requestId");
		copy.remove("timing");
		copy.remove("resultId");
		copy.remove("resultContentSha256");
		return uuid5(RESULT_ID_NAMESPACE, JsonCanonicalization.sha256Hex(copy));
	}

	static UUID uuid5(UUID namespace, String name) {
		try {
			MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
			sha1.update(ByteBuffer.allocate(16).putLong(namespace.getMostSignificantBits())
				.putLong(namespace.getLeastSignificantBits()).array());
			byte[] hash = sha1.digest(name.getBytes(StandardCharsets.UTF_8));
			hash[6] = (byte) ((hash[6] & 0x0f) | 0x50);
			hash[8] = (byte) ((hash[8] & 0x3f) | 0x80);
			ByteBuffer b = ByteBuffer.wrap(hash, 0, 16);
			return new UUID(b.getLong(), b.getLong());
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	private List<Outcome> outcomes(PostprocessRequest request, JsonNode response) {
		JsonNode raw = response.path("inputOutcomes");
		if (!raw.isArray()) {
			throw new Rejected("INPUT_OUTCOMES_MISSING");
		}
		Map<String, RequestedInput> requested = new LinkedHashMap<>();
		request.requestedInputs().forEach(i -> requested.put(i.inputKey(), i));
		Map<String, JsonNode> byKey = new LinkedHashMap<>();
		for (JsonNode o : raw) {
			String key = text(o, "inputKey");
			if (key == null || !requested.containsKey(key)) {
				throw new Rejected("INPUT_OUTCOME_UNREQUESTED");
			}
			if (byKey.put(key, o) != null) {
				throw new Rejected("INPUT_OUTCOME_DUPLICATE");
			}
		}
		List<Outcome> result = new ArrayList<>();
		for (RequestedInput input : requested.values()) {
			JsonNode o = byKey.get(input.inputKey());
			if (o == null) {
				result.add(new Outcome(input.inputKey(), "NOT_PROCESSED", false, null, true));
				continue;
			}
			JsonNode scope = o.path("processedScope");
			if (!scope.isObject()) {
				throw new Rejected("PROCESSED_SCOPE_MISSING");
			}
			requireSame(scope, "scopeVersion", input.scopeVersion());
			requireSame(scope, "documentId", input.documentId());
			requireSame(scope, "parseResultId", input.parseResultId());
			requireSame(scope, "contentFingerprint", input.contentFingerprint());
			JsonNode version = scope.path("contentVersion");
			Long v = version.isIntegralNumber() ? version.asLong() : null;
			if (!Objects.equals(v, input.contentVersion())) {
				throw new Rejected("PROCESSED_SCOPE_MISMATCH");
			}
			Set<String> areas = new HashSet<>();
			scope.path("requiredAreas").forEach(a -> areas.add(a.asString()));
			if (!areas.equals(new HashSet<>(input.requiredAreas()))) {
				throw new Rejected("REQUIRED_AREAS_CHANGED");
			}
			String status = text(o, "outcomeStatus");
			JsonNode complete = o.path("outcomeComplete");
			if (status == null || !OUTCOME_STATUSES.contains(status) || !complete.isBoolean()) {
				throw new Rejected("INPUT_OUTCOME_INVALID");
			}
			// 계약 응답 스키마: PROCESSED ⇔ outcomeComplete = true(PARTIAL·NOT_PROCESSED는 false). AI 리뷰 P2
			if (PROCESSED.equals(status) != complete.asBoolean()) {
				throw new Rejected("INPUT_OUTCOME_COMPLETE_MISMATCH");
			}
			result.add(new Outcome(input.inputKey(), status, complete.asBoolean(), scope, false));
		}
		return result;
	}

	private static Map<String, String> areaReadiness(JsonNode response) {
		Map<String, String> result = new LinkedHashMap<>();
		JsonNode areas = response.path("areas");
		if (areas.isObject()) {
			for (String name : areas.propertyNames()) {
				JsonNode readiness = areas.get(name).path("inputReadiness").path("status");
				if (readiness.isString()) {
					result.put(name, readiness.asString());
				}
			}
		}
		return result;
	}

	private static void requireEcho(JsonNode response, String field, String expected) {
		if (!Objects.equals(text(response, field), expected)) {
			throw new Rejected(field.toUpperCase() + "_MISMATCH");
		}
	}

	private static void requireSame(JsonNode scope, String field, String expected) {
		if (!Objects.equals(text(scope, field), expected)) {
			throw new Rejected("PROCESSED_SCOPE_MISMATCH");
		}
	}

	private static String text(JsonNode node, String field) {
		JsonNode value = node.path(field);
		return value.isString() ? value.asString() : null;
	}

	/** 계약 위반. {@code code}는 처리 시도 실패 사유로 남긴다. */
	public static class Rejected extends IllegalStateException {

		private final String code;
		private final java.util.Map<String, String> detail;

		public Rejected(String code) {
			this(code, java.util.Map.of());
		}

		/** @param detail 거절 대상별 사유(예: 근거 미해결 항목 → 사유 코드). 같은 입력이면 같은 값 */
		public Rejected(String code, java.util.Map<String, String> detail) {
			super(detail.isEmpty() ? code : code + " " + new java.util.TreeMap<>(detail));
			this.code = code;
			this.detail = java.util.Map.copyOf(detail);
		}

		public String code() {
			return code;
		}

		public java.util.Map<String, String> detail() {
			return detail;
		}
	}
}

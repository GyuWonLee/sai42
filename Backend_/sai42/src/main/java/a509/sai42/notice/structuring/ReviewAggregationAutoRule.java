package a509.sai42.notice.structuring;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.notice.structuring.NoticeAdoptionService.InputAdoption;
import a509.sai42.notice.structuring.NoticeAdoptionService.Proof;
import tools.jackson.databind.JsonNode;

/**
 * 검토 스냅숏(S2) 자동 집계 — 검수 담당·화면이 생기기 전까지 쓰는 규칙(BE3·AI 11-11 합의).
 *
 * <ul>
 *   <li><b>전체 조건</b>(하나라도 어기면 S2를 만들지 않고 보류): R이 봉인됐고, R을 만든 시도가 이 버전의 구조화 시도이며 그 시도의
 *       입력 manifest가 S1과 같다(같은 시도). R의 입력이 S1 항목과 키·지문까지 같다. 문서 입력의 P가 지금도 그 문서의 현재 파싱이다.
 *       S1의 필수(REQUIRED) 입력이 모두 PROCESSED·complete로 처리됐고, 처리 범위(파싱 결과 키·지문·필수 영역)가 S1과 같다.</li>
 *   <li><b>영역 채택</b>: R 영역 상태가 {@link #ADOPTABLE_AREA_STATUSES}이고 차단 사유가 없는 영역만 채택한다. PARTIAL·FAILED·
 *       NOT_EXECUTED·NOT_REQUESTED는 채택하지 않는다. 채택한 영역은 S1 입력 전부에 같은 R로 붙인다(입력 하나 = R 하나).</li>
 *   <li><b>정상 0건(2026-11-11 결정, AI 안 수용, {@value #POLICY_VERSION})</b>: <b>명시적 정상 0건 신호</b>가 있을 때만 채택한다 —
 *       R 영역 상태 {@code NOT_FOUND_IN_PROCESSED_INPUT}이고 항목 수가 정확히 0이며 차단 사유가 없을 때(고정 입력에서 EMPTY_CONFIRMED,
 *       proofRef = S2). 그 밖({@code SUCCEEDED}인데 0개·항목 수 미상, NOT_FOUND인데 항목 수가 0이 아님)은 채택하지 않는다(NOT_READY).</li>
 *   <li><b>차단 사유</b>: FINAL 응답의 영역별 검증 신호({@link #areaBlocks})를 호출자가 넘긴다. R에는 영역 상태·항목 수만 있으므로
 *       판단에 쓴 사유를 S2 증명에 그대로 남긴다.</li>
 *   <li>채택한 영역이 하나도 없으면 보류({@value #NO_AREA_ADOPTED}).</li>
 *   <li><b>배점 미확인 평가 채택</b>(스위치 {@code sai42.notice.structuring.evaluation-points-unconfirmed.enabled}, 기본 꺼짐, 11-16):
 *       평가 영역이 SUCCEEDED이고 항목이 1개 이상인데 차단 사유가 {@value #EVALUATION_POINTS_UNPARSED}뿐이면(항목은 뽑혔고 배점만 못 읽음)
 *       평가 영역을 채택한다. 증명에 {@code evaluationPointsUnconfirmed=true}와 원래 차단 사유(areaBlocks)를 남기고, 고정 입력은 이
 *       평가를 항목 0건 EMPTY_CONFIRMED(proofRef = S2)로 넘긴다(BE3는 배점 합이 100이 아니면 분석 전체를 보류하므로, BE3 11-16 안 가:
 *       "평가 항목 없음" 경로로 점수 없이 게시). 다른 차단 사유가 함께 있으면 그대로 막는다.</li>
 * </ul>
 */
@Service
public class ReviewAggregationAutoRule {

	/** v2(2026-11-11): 명시적 정상 0건 영역 채택. v1은 정상 0건을 모두 보류했다. */
	public static final String POLICY_VERSION = "review-auto/v2";

	/** 정상 0건 영역 채택 여부(11-11 결정: 명시적 신호일 때만 채택). */
	static final boolean ADOPT_NOT_FOUND = true;
	static final String NOT_FOUND = "NOT_FOUND_IN_PROCESSED_INPUT";
	static final Set<String> ADOPTABLE_AREA_STATUSES = ADOPT_NOT_FOUND ? Set.of("SUCCEEDED", NOT_FOUND) : Set.of("SUCCEEDED");
	/** NOT_FOUND인데 항목 수가 0이 아님(NULL 또는 1 이상) — 명시적 정상 0건 신호로 보지 않는다. */
	public static final String NOT_FOUND_COUNT_INVALID = "NOT_FOUND_COUNT_INVALID";

	public static final String RESULT_SET_NOT_SEALED = "RESULT_SET_NOT_SEALED";
	public static final String ATTEMPT_MISMATCH = "ATTEMPT_MISMATCH";
	public static final String INPUTS_MISMATCH = "INPUTS_MISMATCH";
	public static final String PARSE_NOT_CURRENT = "PARSE_NOT_CURRENT";
	public static final String REQUIRED_INPUT_NOT_PROCESSED = "REQUIRED_INPUT_NOT_PROCESSED";
	public static final String REQUIRED_INPUT_SCOPE_MISMATCH = "REQUIRED_INPUT_SCOPE_MISMATCH";
	public static final String NO_AREA_ADOPTED = "NO_AREA_ADOPTED";
	/** 영역 상태는 SUCCEEDED지만 항목이 0개이거나 수를 모름(정상 0건과 같이 보류). */
	public static final String EMPTY_RESULT = "EMPTY_RESULT";

	static final String ELIGIBILITY = "ELIGIBILITY";
	static final String EVALUATION = "EVALUATION";
	/** 평가 배점을 못 읽음({@link #derivedBlocks}). 스위치가 켜지면 이 사유만으로는 평가 영역을 막지 않는다. */
	public static final String EVALUATION_POINTS_UNPARSED = "EVALUATION_POINTS_UNPARSED";

	public enum Status {
		/** S2를 만들었다(또는 같은 내용이 있어 재사용) */
		ADOPTED,
		/** 보류: S2를 만들지 않았다 */
		HELD
	}

	/**
	 * @param holdReason       HELD일 때 사유
	 * @param reviewSnapshotId ADOPTED일 때만 S2 id
	 * @param adoptedAreas     채택한 영역(이름 순)
	 * @param notAdopted       채택하지 않은 영역 → 사유(영역 상태 또는 차단 사유)
	 */
	public record Result(Status status, String holdReason, UUID reviewSnapshotId, List<String> adoptedAreas,
						 Map<String, String> notAdopted) {

		public boolean adopted() {
			return status == Status.ADOPTED;
		}

		static Result held(String reason) {
			return new Result(Status.HELD, reason, null, List.of(), Map.of());
		}
	}

	private record SelectionItem(String inputKey, String fingerprint, String requiredness, String areasJson) {
	}

	private record ResultInput(String inputKey, String fingerprint, UUID documentId, UUID parseResultId, String outcomeStatus,
							   Boolean outcomeComplete, String processedScopeJson) {
	}

	private final NamedParameterJdbcTemplate jdbc;
	private final NoticeAdoptionService adoption;
	private final tools.jackson.databind.json.JsonMapper json;
	private final boolean adoptUnconfirmedPoints;

	public ReviewAggregationAutoRule(NamedParameterJdbcTemplate jdbc, NoticeAdoptionService adoption,
		tools.jackson.databind.json.JsonMapper json,
		@Value("${sai42.notice.structuring.evaluation-points-unconfirmed.enabled:false}") boolean adoptUnconfirmedPoints) {
		this.jdbc = jdbc;
		this.adoption = adoption;
		this.json = json;
		this.adoptUnconfirmedPoints = adoptUnconfirmedPoints;
	}

	/**
	 * @param revisionId       공고 확정 버전(003)
	 * @param inputSelectionId 이 시도가 쓴 S1
	 * @param resultSetId      이 시도의 봉인된 R
	 * @param areaBlocks       FINAL 응답에서 뽑은 영역별 차단 사유({@link #areaBlocks}). 없으면 빈 맵
	 */
	@Transactional
	public Result aggregate(UUID revisionId, UUID inputSelectionId, UUID resultSetId, Map<String, List<String>> areaBlocks) {
		Objects.requireNonNull(areaBlocks, "areaBlocks");
		Map<String, Object> set = jdbc.queryForList("""
			SELECT s.set_status, s.processing_run_id, r.input_refs_json::text AS refs
			FROM notice_result_set s
			LEFT JOIN processing_run r ON r.id = s.processing_run_id AND r.opportunity_revision_id = s.opportunity_revision_id
			     AND r.event_type = 'PROCESSING' AND r.run_type = 'NOTICE_STRUCTURING' AND r.document_id IS NULL
			WHERE s.id = :set AND s.opportunity_revision_id = :rev
			""", new MapSqlParameterSource("set", resultSetId).addValue("rev", revisionId)).stream().findFirst().orElse(null);
		if (set == null || set.get("processing_run_id") == null || set.get("refs") == null) {
			return Result.held(ATTEMPT_MISMATCH);
		}
		if (!"SEALED".equals(set.get("set_status"))) {
			return Result.held(RESULT_SET_NOT_SEALED);
		}
		List<SelectionItem> selection = jdbc.query("""
			SELECT i.input_key, i.content_fingerprint, i.requiredness, i.expected_areas_json::text AS areas
			FROM notice_input_selection_item i JOIN notice_input_selection s ON s.id = i.input_selection_id
			WHERE s.id = :sel AND s.opportunity_revision_id = :rev ORDER BY i.input_key
			""", new MapSqlParameterSource("sel", inputSelectionId).addValue("rev", revisionId),
			(rs, n) -> new SelectionItem(rs.getString("input_key"), rs.getString("content_fingerprint"),
				rs.getString("requiredness"), rs.getString("areas")));
		Map<String, String> expected = new TreeMap<>();
		selection.forEach(i -> expected.put(i.inputKey(), i.fingerprint()));
		if (selection.isEmpty() || !expected.equals(manifest((String) set.get("refs")))) {
			return Result.held(ATTEMPT_MISMATCH);
		}
		List<ResultInput> inputs = jdbc.query("""
			SELECT input_key, content_fingerprint, document_id, parse_result_id, outcome_status, outcome_complete,
			       processed_scope_json::text AS scope
			FROM notice_result_set_input WHERE result_set_id = :set ORDER BY input_key
			""", new MapSqlParameterSource("set", resultSetId), (rs, n) -> new ResultInput(rs.getString("input_key"),
			rs.getString("content_fingerprint"), rs.getObject("document_id", UUID.class),
			rs.getObject("parse_result_id", UUID.class), rs.getString("outcome_status"),
			(Boolean) rs.getObject("outcome_complete"), rs.getString("scope")));
		Map<String, String> actual = new TreeMap<>();
		inputs.forEach(i -> actual.put(i.inputKey(), i.fingerprint()));
		if (!expected.equals(actual)) {
			return Result.held(INPUTS_MISMATCH);
		}
		for (ResultInput input : inputs) {
			if (input.parseResultId() != null && !currentParse(input.documentId(), input.parseResultId())) {
				return Result.held(PARSE_NOT_CURRENT);
			}
		}
		Map<String, ResultInput> byKey = new LinkedHashMap<>();
		inputs.forEach(i -> byKey.put(i.inputKey(), i));
		for (SelectionItem item : selection) {
			ResultInput input = byKey.get(item.inputKey());
			if ("REQUIRED".equals(item.requiredness())
				&& !(PostprocessResponseValidator.PROCESSED.equals(input.outcomeStatus())
				&& Boolean.TRUE.equals(input.outcomeComplete()))) {
				return Result.held(REQUIRED_INPUT_NOT_PROCESSED);
			}
			if ("REQUIRED".equals(item.requiredness()) && !scopeMatches(item, input)) {
				return Result.held(REQUIRED_INPUT_SCOPE_MISMATCH);
			}
		}

		Map<String, String> areaStatus = new TreeMap<>();
		Map<String, Integer> itemCount = new TreeMap<>();
		jdbc.query("SELECT area, area_status, item_count FROM notice_result_set_area WHERE result_set_id = :set",
			new MapSqlParameterSource("set", resultSetId), rs -> {
				areaStatus.put(rs.getString("area"), rs.getString("area_status"));
				itemCount.put(rs.getString("area"), (Integer) rs.getObject("item_count"));
			});
		List<String> adopted = new ArrayList<>();
		Map<String, String> notAdopted = new TreeMap<>();
		boolean[] pointsUnconfirmed = {false};
		areaStatus.forEach((area, status) -> {
			List<String> blocks = areaBlocks.getOrDefault(area, List.of());
			Integer items = itemCount.get(area);
			if (adoptUnconfirmedPoints && EVALUATION.equals(area) && "SUCCEEDED".equals(status) && items != null && items > 0
				&& !blocks.isEmpty() && blocks.stream().allMatch(EVALUATION_POINTS_UNPARSED::equals)) {
				// 항목은 뽑혔고 배점만 못 읽음: 배점 미확인으로 채택(스위치, 11-16). 원래 사유는 증명 areaBlocks에 남는다
				blocks = List.of();
				pointsUnconfirmed[0] = true;
			}
			if (!ADOPTABLE_AREA_STATUSES.contains(status)) {
				// NOT_REQUESTED·모르는 상태 포함, 허용값 밖은 채택하지 않는다
				notAdopted.put(area, status);
			} else if (NOT_FOUND.equals(status) && (items == null || items != 0)) {
				// 명시적 정상 0건은 NOT_FOUND + 항목 수 정확히 0일 때만
				notAdopted.put(area, NOT_FOUND_COUNT_INVALID);
			} else if (!NOT_FOUND.equals(status) && (items == null || items == 0)) {
				// SUCCEEDED인데 항목이 없거나 수를 모르면 명시적 정상 0건 신호가 아니다(AI 11-11) → 채택하지 않음
				notAdopted.put(area, EMPTY_RESULT);
			} else if (!blocks.isEmpty()) {
				notAdopted.put(area, String.join(",", blocks));
			} else {
				adopted.add(area);
			}
		});
		if (adopted.isEmpty()) {
			return new Result(Status.HELD, NO_AREA_ADOPTED, null, List.of(), notAdopted);
		}

		List<InputAdoption> adoptions = selection.stream()
			.map(i -> new InputAdoption(i.inputKey(), resultSetId, adopted)).toList();
		boolean eligibilityComplete = adopted.contains(ELIGIBILITY);
		Integer mandatoryRoots = eligibilityComplete ? jdbc.queryForObject("""
			SELECT count(*) FROM eligibility_rule
			WHERE result_set_id = :set AND parent_rule_id IS NULL AND is_mandatory
			""", new MapSqlParameterSource("set", resultSetId), Integer.class) : null;
		Map<String, Object> proof = new LinkedHashMap<>();
		proof.put("rule", POLICY_VERSION);
		proof.put("resultSetId", resultSetId.toString());
		proof.put("processingRunId", set.get("processing_run_id").toString());
		proof.put("requiredInputKeys", selection.stream().filter(i -> "REQUIRED".equals(i.requiredness()))
			.map(SelectionItem::inputKey).toList());
		proof.put("adoptNotFound", ADOPT_NOT_FOUND);
		proof.put("adoptedAreas", adopted);
		proof.put("notAdopted", notAdopted);
		proof.put("areaBlocks", new TreeMap<>(areaBlocks));
		if (pointsUnconfirmed[0] && adopted.contains(EVALUATION)) {
			proof.put("evaluationPointsUnconfirmed", true);
		}
		UUID review = adoption.reviewSnapshot(revisionId, inputSelectionId, POLICY_VERSION, eligibilityComplete,
			mandatoryRoots, adoptions, List.of(new Proof("REQUIRED_INPUTS_COMPLETE", "PASSED", proof)),
			new LinkedHashMap<>(notAdopted));
		return new Result(Status.ADOPTED, null, review, adopted, notAdopted);
	}

	/** 영역 → 그 영역 채택에 필요한 파생 결과(derivedStatuses 키). */
	static final Map<String, String> DERIVED_BY_AREA = Map.of("ELIGIBILITY", "ELIGIBILITY_TREE",
		"EVALUATION", "EVALUATION_POINTS", "OVERVIEW", "SUMMARY");
	/** 파생 결과가 이 상태면 그 영역을 막는다(INVALID 차단, FAILED·NOT_EXECUTED 보류, 배점 PARTIAL 보류). */
	static final Set<String> DERIVED_BLOCKING = Set.of("INVALID", "FAILED", "NOT_EXECUTED", "PARTIAL");
	/**
	 * 파생 결과별 status 허용값(AI 11-11 AI 353 {@code structuring-s2-contract.md}). 이 밖의 값은 옛 AI·변형 응답으로 보고
	 * {@code DERIVED_STATUS_UNSUPPORTED}로 막는다(AI validity 검사에만 기대지 않는다).
	 */
	/** 파생 결과가 없다는 뜻의 상태. 이때는 딸린 목록 칸(validationErrors·unparsedRanges)이 오지 않아도 된다. */
	static final Set<String> DERIVED_NO_RESULT = Set.of("NOT_FOUND_IN_DOCUMENT", "NOT_REQUESTED");
	static final Map<String, Set<String>> DERIVED_ALLOWED = Map.of(
		"ELIGIBILITY_TREE", Set.of("REVIEW_REQUIRED", "INVALID", "NOT_REQUESTED", "NOT_FOUND_IN_DOCUMENT", "NOT_EXECUTED", "FAILED"),
		"SUMMARY", Set.of("AI_DRAFT", "INVALID", "NOT_GENERATED", "NOT_EXECUTED", "FAILED"),
		"EVALUATION_POINTS", Set.of("PARSED", "POINTS_NOT_PARSED", "NOT_REQUESTED", "NOT_FOUND_IN_DOCUMENT", "NOT_EXECUTED",
			"PARTIAL", "FAILED"));

	/**
	 * FINAL 응답의 영역별 차단 사유(AI 11-11 확정). 사유가 없는 영역은 결과에 넣지 않는다. 필드가 없거나 형식이 다르면 정상으로
	 * 보지 않고 {@code FIELD_INVALID:<필드>}로 막는다.
	 * <ul>
	 *   <li>영역마다: {@code inputReadiness.status} ≠ READY → INPUT_NOT_READY, {@code possibleOmissions} 비어 있지 않음 →
	 *       POSSIBLE_OMISSIONS, {@code completeness.localSectionCheck}·{@code omissionHintCheck} ≠ EXECUTED → CHECK_NOT_EXECUTED.</li>
	 *   <li>응답 전체(모든 영역): {@code validity.status} = HAS_INVALID_PARTS → STRUCTURE_INVALID(NO_INVALID_PARTS만 정상),
	 *       {@code unassignedValidationErrors} 비어 있지 않음 → UNASSIGNED_VALIDATION_ERRORS(영향 영역을 특정하기 전까지 전부 보류).</li>
	 *   <li>파생 결과({@link #DERIVED_BY_AREA}): 허용값({@link #DERIVED_ALLOWED}) 밖 → DERIVED_STATUS_UNSUPPORTED,
	 *       INVALID·FAILED·NOT_EXECUTED·PARTIAL → DERIVED_&lt;상태&gt;, 자격 트리 validationErrors
	 *       있음 → DERIVED_VALIDATION_ERRORS, 배점이 POINTS_NOT_PARSED이거나 unparsedRanges가 남음 → EVALUATION_POINTS_UNPARSED.</li>
	 * </ul>
	 * 쓰지 않는 신호: {@code reviewRequired}, {@code eligibilityTree.status}=REVIEW_REQUIRED, {@code localCorrections},
	 * {@code noOmissionConfirmed}·{@code noIssueConfirmed}=false — 정상 응답에도 붙는 검수 대기·보정 신호다. 자동 집계는
	 * {@code humanReview}=PENDING·{@code automaticEligibilityDecisionAllowed}=false를 바꾸지 않는다(사람 검수 완료로 올리지 않음).
	 */
	public static Map<String, List<String>> areaBlocks(JsonNode finalResponse) {
		Map<String, List<String>> result = new TreeMap<>();
		List<String> global = new ArrayList<>();
		JsonNode validity = finalResponse.path("validity").path("status");
		if (!validity.isString()) {
			global.add("FIELD_INVALID:validity.status");
		} else if (!"NO_INVALID_PARTS".equals(validity.asString())) {
			global.add("STRUCTURE_INVALID");
		}
		JsonNode unassigned = finalResponse.path("unassignedValidationErrors");
		if (!unassigned.isArray()) {
			global.add("FIELD_INVALID:unassignedValidationErrors");
		} else if (!unassigned.isEmpty()) {
			global.add("UNASSIGNED_VALIDATION_ERRORS");
		}
		JsonNode derived = finalResponse.path("derivedStatuses");
		JsonNode areas = finalResponse.path("areas");
		for (String name : areas.propertyNames()) {
			JsonNode area = areas.get(name);
			List<String> reasons = new ArrayList<>(global);
			if (!"READY".equals(area.path("inputReadiness").path("status").asString(""))) {
				reasons.add("INPUT_NOT_READY");
			}
			JsonNode omissions = area.path("possibleOmissions");
			if (!omissions.isArray()) {
				reasons.add("FIELD_INVALID:possibleOmissions");
			} else if (!omissions.isEmpty()) {
				reasons.add("POSSIBLE_OMISSIONS");
			}
			JsonNode completeness = area.path("completeness");
			if (!"EXECUTED".equals(completeness.path("localSectionCheck").asString(""))
				|| !"EXECUTED".equals(completeness.path("omissionHintCheck").asString(""))) {
				reasons.add("CHECK_NOT_EXECUTED");
			}
			String derivedKey = DERIVED_BY_AREA.get(name);
			if (derivedKey != null) {
				reasons.addAll(derivedBlocks(derivedKey, derived.path(derivedKey)));
			}
			if (!reasons.isEmpty()) {
				result.put(name, reasons);
			}
		}
		return result;
	}

	private static List<String> derivedBlocks(String key, JsonNode node) {
		List<String> reasons = new ArrayList<>();
		if (!node.path("status").isString()) {
			reasons.add("FIELD_INVALID:derivedStatuses." + key);
			return reasons;
		}
		String status = node.path("status").asString();
		if (!DERIVED_ALLOWED.getOrDefault(key, Set.of()).contains(status)) {
			reasons.add("DERIVED_STATUS_UNSUPPORTED");
		} else if (DERIVED_BLOCKING.contains(status)) {
			reasons.add("DERIVED_" + status);
		}
		// 파생 결과 자체가 없는 상태(문서에 없음·요청 안 함)는 딸린 목록 칸이 아예 오지 않는다(AI 353 표본 zero.json·partial_rows.json).
		// 그때는 칸이 없어도 형식 오류가 아니다 — 칸이 왔으면 배열이어야 하고 내용이 있으면 그대로 막는다.
		boolean noResult = DERIVED_NO_RESULT.contains(status);
		if ("ELIGIBILITY_TREE".equals(key)) {
			JsonNode errors = node.path("validationErrors");
			if (errors.isMissingNode() && noResult) {
				// 트리가 없으니 검증 오류 목록도 없다
			} else if (!errors.isArray()) {
				reasons.add("FIELD_INVALID:derivedStatuses.ELIGIBILITY_TREE.validationErrors");
			} else if (!errors.isEmpty()) {
				reasons.add("DERIVED_VALIDATION_ERRORS");
			}
		}
		if ("EVALUATION_POINTS".equals(key)) {
			JsonNode unparsed = node.path("unparsedRanges");
			if ("POINTS_NOT_PARSED".equals(status)) {
				reasons.add(EVALUATION_POINTS_UNPARSED);
			} else if (unparsed.isMissingNode() && noResult) {
				// 배점표가 없으니 미파싱 범위도 없다
			} else if (!unparsed.isArray()) {
				reasons.add("FIELD_INVALID:derivedStatuses.EVALUATION_POINTS.unparsedRanges");
			} else if (!unparsed.isEmpty()) {
				reasons.add(EVALUATION_POINTS_UNPARSED);
			}
		}
		return reasons;
	}

	/**
	 * 필수 입력의 처리 범위가 S1 기준과 같은지(AI 11-11: AI READY를 그대로 증명으로 쓰지 않는다). R에 남은 AI processedScope의
	 * 파싱 결과 키·지문이 S1 입력과 같고, requiredAreas가 S1 기대 영역 코드를 모두 덮어야 한다. 필드가 없거나 형식이 다르면 불일치.
	 */
	private boolean scopeMatches(SelectionItem item, ResultInput input) {
		if (input.processedScopeJson() == null) {
			return false;
		}
		JsonNode scope = json.readTree(input.processedScopeJson());
		if (!item.fingerprint().equals(scope.path("contentFingerprint").asString(null))) {
			return false;
		}
		if (item.inputKey().startsWith(PostprocessRequestBuilder.PARSE_KEY_PREFIX)
			&& !item.inputKey().substring(PostprocessRequestBuilder.PARSE_KEY_PREFIX.length())
			.equals(scope.path("parseResultId").asString(null))) {
			return false;
		}
		List<String> expectedCodes = PostprocessRequestBuilder.codesOf(List.of(json.readValue(item.areasJson(), String[].class)));
		JsonNode required = scope.path("requiredAreas");
		if (expectedCodes == null || !required.isArray()) {
			return false;
		}
		List<String> covered = new ArrayList<>();
		required.forEach(c -> covered.add(c.asString("")));
		return covered.containsAll(expectedCodes);
	}

	/** 시도 manifest(입력 키 → 지문). 같은 키가 두 번 있으면 빈 맵(S1과 같을 수 없음). */
	private Map<String, String> manifest(String refsJson) {
		Map<String, String> result = new TreeMap<>();
		boolean[] duplicate = {false};
		jdbc.query("""
			SELECT e->>'input_key' AS k, e->>'content_fingerprint' AS fp
			FROM jsonb_array_elements(CAST(:refs AS jsonb)) e WHERE e->>'type' = 'NOTICE_INPUT'
			""", new MapSqlParameterSource("refs", refsJson), rs -> {
				duplicate[0] |= result.put(rs.getString("k"), rs.getString("fp")) != null;
			});
		return duplicate[0] ? Map.of() : result;
	}

	private boolean currentParse(UUID documentId, UUID parseResultId) {
		Integer n = jdbc.queryForObject("""
			SELECT count(*) FROM notice_document_current_parse WHERE document_id = :doc AND parse_result_id = :parse
			""", new MapSqlParameterSource("doc", documentId).addValue("parse", parseResultId), Integer.class);
		return n != null && n == 1;
	}
}

package a509.sai42.notice.structuring;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import a509.sai42.integration.ai.parse.JsonCanonicalization;
import a509.sai42.notice.structuring.NoticeResultSetStore.Area;
import a509.sai42.notice.structuring.NoticeResultSetStore.Requirement;
import a509.sai42.notice.structuring.NoticeResultSetStore.SetSpec;

/**
 * R 봉인 해시(매핑표 4장·10장, 형식 {@value #SCHEMA}): {@code SHA-256(UTF-8(JCS(sealEnvelope)))} 소문자 hex. DB id·생성 시각은 넣지 않는다.
 *
 * <ul>
 *   <li>envelope = {schema, set, inputs, areas, requirements, eligibilityRules, evaluationCriteria, submissionRequirements, evidenceLinks}</li>
 *   <li>배열은 고유 키(inputKey·area·itemId·item_id) 오름차순, 원래 순서는 order 칸이 담는다. 값이 없으면 null(키는 빼지 않음).
 *       010·012·106은 표별 고정 칸 목록({@link #ELIGIBILITY_RULE_FIELDS} 등)으로 키 집합을 고정한다.</li>
 *   <li>행의 부모 UUID는 부모 item_id({@code parent_item_id}/{@code parentItemId})로 바꿔 넣는다(UUID는 실행마다 달라 내용 지문에 쓰지 않음).</li>
 *   <li>011에는 v1 초안 뒤 운영 반영된 requiredness·requiredCondition도 넣는다(BE2 11-09).</li>
 *   <li>evidenceLinks(013): {entityType, itemId, linkRole, spanKey}를 (entityType, itemId, linkRole, spanKey) 순 정렬. 009 UUID 대신
 *       고정 키 span_key(prs-…:blockId)를 넣는다. 013은 봉인 전에 쓰므로 봉인이 연결까지 고정한다(AI 11-09).</li>
 *   <li>summary(v3, 162): {status, text, sourceUnitKeys, humanReview}. 요약이 없는 R은 null. 공개 상세에 나가는 문장도 봉인이
 *       고정한다(BE3 11-11: 봉인 밖에 있으면 R 무결성 검사에서 요약을 확인할 수 없음).</li>
 * </ul>
 */
public final class ResultSetSealHash {

	/**
	 * 봉인 형식. v2 = 010·012·106 표별 고정 칸(빈 값 null) + 013 evidenceLinks(11-09). v1(초안)과 해시가 달라 R에 형식을 남긴다
	 * ({@code notice_result_set.seal_schema_version}, BE3 11-09 리뷰). 형식 칸이 NULL인 기존 봉인본은 그 해시를 그대로 쓴다.
	 */
	public static final String SCHEMA = "notice-result-set-seal/v3";
	/** 요약(162) 도입 전 형식. 그 R은 요약 없음으로 보고 그대로 채택·재사용한다. */
	public static final String SCHEMA_V2 = "notice-result-set-seal/v2";

	/** S2가 채택하고 같은 resultId 재수신에 재사용하는 AI 구조화 R의 봉인 형식(DB 채택 검사와 같음). */
	public static boolean adoptable(Object sealSchemaVersion) {
		return SCHEMA.equals(sealSchemaVersion) || SCHEMA_V2.equals(sealSchemaVersion);
	}

	private ResultSetSealHash() {
	}

	/** RI 한 줄(봉인 시점 값). */
	public record InputLine(String inputKey, String inputKind, String contentFingerprint, String outcomeStatus,
							Boolean outcomeComplete, Map<String, Object> processedScope) {
	}

	public static String compute(SetSpec spec, List<InputLine> inputs, List<Area> areas, List<Requirement> requirements,
		List<Map<String, Object>> eligibilityRules, List<Map<String, Object>> evaluationCriteria,
		List<Map<String, Object>> submissionRequirements, List<PostprocessEvidenceLinker.Link> evidenceLinks) {
		return compute(spec, inputs, areas, requirements, eligibilityRules, evaluationCriteria, submissionRequirements,
			evidenceLinks, null);
	}

	/** @param summary 공고 한 줄 요약(162). 없으면 null */
	public static String compute(SetSpec spec, List<InputLine> inputs, List<Area> areas, List<Requirement> requirements,
		List<Map<String, Object>> eligibilityRules, List<Map<String, Object>> evaluationCriteria,
		List<Map<String, Object>> submissionRequirements, List<PostprocessEvidenceLinker.Link> evidenceLinks,
		ResultSummary summary) {
		Map<String, Object> envelope = new LinkedHashMap<>();
		envelope.put("schema", SCHEMA);
		Map<String, Object> set = new LinkedHashMap<>();
		set.put("processorKind", spec.processorKind());
		set.put("processorVersion", spec.processorVersion());
		set.put("resultSchemaVersion", spec.resultSchemaVersion());
		set.put("aiResultId", spec.aiResultId());
		set.put("resultContentSha256", spec.resultContentSha256());
		envelope.put("set", set);
		envelope.put("inputs", inputs.stream().sorted(Comparator.comparing(InputLine::inputKey)).map(i -> {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("inputKey", i.inputKey());
			m.put("inputKind", i.inputKind());
			m.put("contentFingerprint", i.contentFingerprint());
			m.put("outcomeStatus", i.outcomeStatus());
			m.put("outcomeComplete", i.outcomeComplete());
			m.put("processedScope", i.processedScope());
			return m;
		}).toList());
		envelope.put("areas", areas.stream().sorted(Comparator.comparing(Area::area)).map(a -> {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("area", a.area());
			m.put("status", a.status());
			m.put("itemCount", a.itemCount());
			return m;
		}).toList());
		Map<UUID, String> requirementKeys = new HashMap<>();
		requirements.forEach(r -> requirementKeys.put(r.id(), r.itemId()));
		envelope.put("requirements", requirements.stream().sorted(Comparator.comparing(Requirement::itemId)).map(r -> {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("itemId", r.itemId());
			m.put("parentItemId", r.parentId() == null ? null : requirementKeys.get(r.parentId()));
			m.put("type", r.type());
			m.put("order", r.order());
			m.put("title", r.title());
			m.put("description", r.description());
			m.put("mandatory", r.mandatory());
			m.put("canonicalPath", r.canonicalPath());
			m.put("requiredness", r.requiredness());
			m.put("requiredCondition", r.requiredCondition());
			return m;
		}).toList());
		envelope.put("eligibilityRules", rows(eligibilityRules, "parent_rule_id", ELIGIBILITY_RULE_FIELDS));
		envelope.put("evaluationCriteria", rows(evaluationCriteria, "parent_criterion_id", EVALUATION_CRITERION_FIELDS));
		envelope.put("submissionRequirements", rows(submissionRequirements, null, SUBMISSION_REQUIREMENT_FIELDS));
		envelope.put("evidenceLinks", evidenceLinks.stream().map(l -> {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("entityType", l.entityType());
			m.put("itemId", l.itemId());
			m.put("linkRole", l.linkRole());
			m.put("spanKey", l.spanKey());
			return m;
		}).sorted(Comparator.comparing((Map<String, Object> m) -> (String) m.get("entityType"))
			.thenComparing(m -> (String) m.get("itemId")).thenComparing(m -> (String) m.get("linkRole"))
			.thenComparing(m -> (String) m.get("spanKey"))).toList());
		envelope.put("summary", summary == null ? null : summary.sealValue());
		return JsonCanonicalization.sha256Hex(envelope);
	}

	/**
	 * 표별 봉인 칸(고정). 저장 행의 내용 칸 전부이며 매퍼가 채우지 않는 칸은 null로 넣는다(키 집합 고정, AI 11-09 R1).
	 * 넣지 않는 칸: id·created_at·opportunity_revision_id·result_set_id(실행·소속 식별). 부모 UUID 칸은 parent_item_id로 바뀐다.
	 */
	static final List<String> ELIGIBILITY_RULE_FIELDS = List.of("item_id", "parent_item_id", "rule_kind",
		"logical_operator", "rule_order", "title", "description", "predicate_json", "required_value_json",
		"application_scope", "is_mandatory", "review_required", "canonical_path", "subject_role", "basis_date");
	static final List<String> EVALUATION_CRITERION_FIELDS = List.of("item_id", "parent_item_id", "criterion_order",
		"title", "description", "official_points", "scoring_method_text", "canonical_path", "evaluation_stage",
		"is_disqualifying", "official_threshold_json");
	static final List<String> SUBMISSION_REQUIREMENT_FIELDS = List.of("item_id", "title", "description", "is_required",
		"requiredness", "required_condition", "submission_phase", "due_at", "accepted_formats_json", "canonical_path");

	/** 행에서 id를 빼고 부모 UUID를 부모 item_id로 바꾼 뒤 고정 칸만(없으면 null) 담아 item_id로 정렬. 모르는 칸은 거절. */
	private static List<Map<String, Object>> rows(List<Map<String, Object>> rows, String parentColumn,
		List<String> fields) {
		Map<Object, Object> keys = new HashMap<>();
		rows.forEach(r -> keys.put(r.get("id"), r.get("item_id")));
		List<Map<String, Object>> result = new ArrayList<>();
		for (Map<String, Object> row : rows) {
			Map<String, Object> source = new LinkedHashMap<>(row);
			source.remove("id");
			if (parentColumn != null) {
				Object parent = source.remove(parentColumn);
				source.put("parent_item_id", parent == null ? null : keys.get(parent));
			}
			for (String column : source.keySet()) {
				if (!fields.contains(column)) {
					throw new IllegalArgumentException("봉인 칸 목록에 없는 칸입니다: " + column);
				}
			}
			Map<String, Object> m = new LinkedHashMap<>();
			fields.forEach(f -> m.put(f, source.get(f)));
			result.add(m);
		}
		result.sort(Comparator.comparing(m -> String.valueOf(m.get("item_id"))));
		return result;
	}
}

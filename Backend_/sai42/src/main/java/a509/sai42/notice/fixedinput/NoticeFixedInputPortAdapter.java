package a509.sai42.notice.fixedinput;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.analysis.input.NoticeFixedInputSource;

/**
 * BE3 포트 {@link NoticeFixedInputSource}의 BE2 구현(DB-10 2단계 → BE3 소비 형식, BE3 11-07 칸 대응 확정).
 *
 * <ul>
 *   <li>채택 전이면 {@link Optional#empty()}(FixedInput은 bundleId 필수 — BE3는 INPUT_NOT_READY 보류).</li>
 *   <li>영역 상태: BE2 3값 그대로. EMPTY_CONFIRMED의 proofRef = 채택 묶음의 검토 스냅숏(S2) id.
 *       READY_DATA인데 목록이 비면 NOT_READY로 낮춘다(포트 불변식).</li>
 *   <li>과업 영역 사유(BE3 11-07 확정): 원천 정상 0건 NONE_FOUND, 검수에서 핵심 과업 0개 확정 NO_CORE_TASKS_CONFIRMED
 *       (EMPTY_CONFIRMED, proofRef = S2, taskSelectionId = S3), 핵심 과업 미선정 CORE_TASKS_NOT_SELECTED(NOT_READY).</li>
 *   <li>평가 묶음 종류(StageKind): 004 evaluation_stage 원값에 TECH·기술 → TECHNICAL, PRICE·가격 → PRICE, 그 외·NULL → OTHER.
 *       원값은 evaluationStage에 그대로(NULL이면 "UNSPECIFIED").</li>
 * <li>과업: 핵심 과업 키마다 대표 011 id 하나(합쳐진 항목은 대표에 포함, BE3 합의). purpose = 011 title,
 *       scope = 011 description, technology·deliverables = null(011에 칸 없음). 가중치도 대표 id 기준,
 *       가중치 묶음이 없으면 비움(BE3가 WEIGHTS_NOT_READY 보류).</li>
 *   <li>과업 근거(9.6, BE3 11-10): 과업마다 {@link CoreTaskEvidenceSpans}의 009 목록을 evidenceSpanIds에 싣는다. 핵심 과업
 *       전부에 근거가 있으면 ADOPTED_013, TASK로 채택한 R에 과업 013이 아예 없으면 ADOPTION_HAS_NO_013으로 그대로 주고, 그 밖(R에 013이
 *       있는데 핵심 과업 근거가 빔)은 TASK_EVIDENCE_EMPTY(NOT_READY)로 보류한다(BE3 11-10 과업 근거 상태 합의).</li>
 *   <li>004 unit은 칸이 없어 null.</li>
 *   <li>묶음을 지정한 조회(8.2 표시용, BE3 11-10)는 포인터 이력에 그 조합이 있으면 현재 묶음이 아니어도 같은 칸 대응으로 준다.</li>
 *   <li>010 비교 칸(BE3 11-11): {@code comparison} = {@code predicate_json.comparison} 원문(객체가 아니면 null),
 *       {@code requiredValue} = {@code required_value_json} 원문, {@code resultSchemaVersion}·{@code processorVersion} = 그 010 행을
 *       만든 R의 값. 없는 칸은 null(NOT_SPECIFIED로 채우지 않음).</li>
 *   <li>010 조건 유형(BE3 11-15): {@code ruleType} = {@code predicate_json.ruleType} 원문 문자열(모르는 값도 그대로). 없거나 문자열이
 *       아니면 null. BE3가 공동수급 조건(CONSORTIUM_CONDITION) 판정에 쓴다.</li>
 *   <li>공고 날짜 4칸(BE3 11-11): {@link NoticeBidDeadlines}(신청 단위는 부모). 최초 게시일이 이 차수 게시일보다 늦은 어긋난 원천은
 *       최초 게시일을 null(판정 불가)로 넘긴다 — 포트 불변식 위반으로 고정 입력 전체가 실패하지 않게.</li>
 * </ul>
 */
@Component
public class NoticeFixedInputPortAdapter implements NoticeFixedInputSource {

	static final String UNSPECIFIED_STAGE = "UNSPECIFIED";

	private final NoticeFixedInputService service;
	private final NamedParameterJdbcTemplate jdbc;
	private final CoreTaskEvidenceSpans taskEvidence;
	private final NoticeBidDeadlines deadlines;
	private final tools.jackson.databind.json.JsonMapper json;

	/** 날짜 칸 없이 쓰는 생성자(기존 시험·BE3 시험 호환). 날짜는 모두 null, JSON은 기본 매퍼. */
	public NoticeFixedInputPortAdapter(NoticeFixedInputService service, NamedParameterJdbcTemplate jdbc,
									   CoreTaskEvidenceSpans taskEvidence) {
		this(service, jdbc, taskEvidence, null, tools.jackson.databind.json.JsonMapper.builder().build());
	}

	@org.springframework.beans.factory.annotation.Autowired
	public NoticeFixedInputPortAdapter(NoticeFixedInputService service, NamedParameterJdbcTemplate jdbc,
									   CoreTaskEvidenceSpans taskEvidence, NoticeBidDeadlines deadlines,
									   tools.jackson.databind.json.JsonMapper json) {
		this.service = service;
		this.jdbc = jdbc;
		this.taskEvidence = taskEvidence;
		this.deadlines = deadlines;
		this.json = json;
	}

	@Override
	@Transactional(readOnly = true)
	public Optional<FixedInput> fixedInput(UUID noticeVersionId) {
		NoticeFixedInput in = service.fixedInput(noticeVersionId);
		if (in.adoption() == null) {
			return Optional.empty();
		}
		return Optional.of(port(noticeVersionId, in));
	}

	/**
	 * 분석이 고정한 묶음의 내용(BE3 8.2 표시용, 11-10 합의). 포인터 이력에 (버전, pointerSeq, bundleId) 조합이 있으면 지금의
	 * 현재 묶음이 아니어도 준다. 칸 대응·영역 판정은 {@link #fixedInput(UUID)}와 같다. 버전이 없거나 이력에 없는 조합이면 empty.
	 */
	@Override
	@Transactional(readOnly = true)
	public Optional<FixedInput> fixedInput(UUID noticeVersionId, UUID bundleId, long pointerSeq) {
		java.util.Objects.requireNonNull(noticeVersionId, "noticeVersionId");
		java.util.Objects.requireNonNull(bundleId, "bundleId");
		return service.fixedInput(noticeVersionId, bundleId, pointerSeq).map(in -> port(noticeVersionId, in));
	}

	private FixedInput port(UUID noticeVersionId, NoticeFixedInput in) {
		Map<String, Object> bundle = jdbc.queryForMap("""
			SELECT b.review_snapshot_id, w.weight_policy_version, s1.selection_policy_version,
			       s2.aggregation_policy_version, s3.task_selection_policy_version
			FROM notice_adoption_bundle b
			JOIN notice_review_snapshot s2 ON s2.id = b.review_snapshot_id
			JOIN notice_input_selection s1 ON s1.id = s2.input_selection_id
			LEFT JOIN notice_core_task_selection s3 ON s3.id = b.task_selection_id
			LEFT JOIN notice_weight_package w ON w.id = b.weight_package_id
			WHERE b.id = :bundle
			""", new MapSqlParameterSource("bundle", in.adoption().bundleId()));
		UUID proof = (UUID) bundle.get("review_snapshot_id");
		String weightVersion = (String) bundle.get("weight_policy_version");

		Map<UUID, Map<String, Object>> ruleSets = ruleResultSets(in.eligibilityRules());
		// 규칙 근거(BE3): 노드 자신의 013 DIRECT·EQUIVALENT → 009. 자식 근거는 합치지 않는다
		Map<UUID, List<UUID>> ruleEvidence = in.eligibilityRules().isEmpty() ? Map.of()
			: taskEvidence.ruleEvidenceSpanIds(in.eligibilityRules().stream().map(NoticeFixedInput.Rule::ruleId).toList());
		List<EligibilityRule> rules = in.eligibilityRules().stream().map(r -> {
			Map<String, Object> set = ruleSets.getOrDefault(r.ruleId(), Map.of());
			return new EligibilityRule(r.ruleId(), r.parentRuleId(), r.kind(), r.logicalOperator(), r.mandatory(),
				r.description() == null ? r.title() : r.title() + " — " + r.description(), r.applicationScope(),
				comparison(r.predicateJson()), rawJson(r.requiredValueJson()),
				(String) set.get("result_schema_version"), (String) set.get("processor_version"),
				ruleEvidence.getOrDefault(r.ruleId(), List.of()), ruleType(r.predicateJson()));
		}).toList();
		List<EvaluationCriterion> criteria = in.evaluationCriteria().stream().map(c -> new EvaluationCriterion(
			c.criterionId(), c.parentCriterionId(), stage(c.evaluationStage()), c.title(), c.description(),
			c.officialPoints(), null, c.scoringMethodText(), c.leaf(), c.order())).toList();
		List<StageSummary> stages = in.evaluationGroups().stream().map(g -> new StageSummary(stage(g.stage()),
			kind(g.stage()), g.leafPointsSum(), g.topLevelPointsSum(), g.unscoredLeafCount())).toList();

		// 핵심 과업 키 → 대표 011(목록 순서상 첫 항목)
		Map<String, NoticeFixedInput.CoreTask> representatives = new LinkedHashMap<>();
		for (NoticeFixedInput.CoreTask t : in.coreTasks()) {
			if (t.coreTaskKey() != null) {
				representatives.putIfAbsent(t.coreTaskKey(), t);
			}
		}
		List<NoticeFixedInput.CoreTask> tasks = new ArrayList<>(representatives.values());
		List<TaskWeight> weights = new ArrayList<>();
		for (NoticeFixedInput.Weight w : in.weights()) {
			NoticeFixedInput.CoreTask rep = representatives.get(w.coreTaskKey());
			if (rep != null) {
				weights.add(new TaskWeight(rep.requirementId(), w.weight(), weightVersion, in.adoption().weightMode()));
			}
		}
		// 9.6 과업 근거(BE3 11-10): 대표 011 + MERGED 구성원 011의 013 DIRECT·EQUIVALENT → 009 합집합. 없으면 빈 목록
		Map<UUID, List<UUID>> evidence = tasks.isEmpty() ? Map.of() : taskEvidence.evidenceSpanIds(in);
		List<NoticeFixedInputSource.CoreTask> portTasks = tasks.stream().map(t -> new NoticeFixedInputSource.CoreTask(
			t.requirementId(), t.title(), null, null, t.description(),
			evidence.getOrDefault(t.requirementId(), List.of()))).toList();

		Area eligibilityArea = area(in.eligibility(), proof, rules.isEmpty());
		Area criteriaArea = area(in.evaluation(), proof, criteria.isEmpty());
		Area tasksArea = taskArea(in.tasks(), proof, portTasks.isEmpty(), in.adoption().taskSelectionId());
		// 근거 가드(BE3 11-10 과업 근거 상태 합의): 핵심 과업 전부에 근거가 있으면 ADOPTED_013, TASK로 채택한 R에 과업 013이 아예 없으면
		// (013 도입 전 봉인된 R) ADOPTION_HAS_NO_013으로 그대로 준다. 그 밖(R에 013이 있는데 핵심 과업 일부·전부가 0건)은 보류한다.
		// 판정값은 BE3 포트 Area.taskEvidenceState로 넘긴다(과업 영역 READY_DATA일 때만, BE3).
		if (tasksArea.status() == AreaStatus.READY_DATA) {
			TaskEvidence evidenceState = taskEvidence(portTasks, taskEvidence.adoptionHasRequirementEvidence(in));
			tasksArea = evidenceState == TaskEvidence.HELD
				? new Area(AreaStatus.NOT_READY, null, TaskAreaReason.TASK_EVIDENCE_EMPTY, null)
				: new Area(tasksArea.status(), tasksArea.proofRef(), tasksArea.reason(), tasksArea.taskSelectionId(),
					evidenceState.portState());
		}
		boolean criteriaReady = criteriaArea.status() == AreaStatus.READY_DATA;
		boolean tasksReady = tasksArea.status() == AreaStatus.READY_DATA;
		return new FixedInput(noticeVersionId, in.noticeVersionNo(), in.adoption().bundleId(),
			in.adoption().pointerSeq(), in.adoption().contentHash(),
			eligibilityArea, eligibilityArea.status() == AreaStatus.READY_DATA ? rules : List.of(),
			criteriaArea, criteriaReady ? criteria : List.of(), criteriaReady ? stages : List.of(),
			tasksArea, tasksReady ? portTasks : List.of(), tasksReady ? weights : List.of(), ruleVersions(bundle),
			dates(noticeVersionId));
	}

	/** 010 행마다 그 행을 만든 R의 버전. */
	private Map<UUID, Map<String, Object>> ruleResultSets(List<NoticeFixedInput.Rule> rules) {
		Map<UUID, Map<String, Object>> result = new java.util.HashMap<>();
		if (rules.isEmpty()) {
			return result;
		}
		jdbc.query("""
			SELECT e.id, s.result_schema_version, s.processor_version
			FROM eligibility_rule e JOIN notice_result_set s ON s.id = e.result_set_id
			WHERE e.id IN (:ids)
			""", new MapSqlParameterSource("ids", rules.stream().map(NoticeFixedInput.Rule::ruleId).toList()), rs -> {
			Map<String, Object> row = new java.util.HashMap<>();
			row.put("result_schema_version", rs.getString("result_schema_version"));
			row.put("processor_version", rs.getString("processor_version"));
			result.put(rs.getObject("id", UUID.class), row);
		});
		return result;
	}

	/** {@code predicate_json.comparison} 원문. 없거나 객체가 아니면 null(포트는 객체만 받는다). */
	tools.jackson.databind.JsonNode comparison(String predicateJson) {
		tools.jackson.databind.JsonNode predicate = rawJson(predicateJson);
		tools.jackson.databind.JsonNode comparison = predicate == null ? null : predicate.get("comparison");
		return comparison != null && comparison.isObject() ? comparison : null;
	}

	/** {@code predicate_json.ruleType} 원문 문자열. 없거나 문자열이 아니면 null. 모르는 값도 바꾸지 않는다. */
	String ruleType(String predicateJson) {
		tools.jackson.databind.JsonNode predicate = rawJson(predicateJson);
		tools.jackson.databind.JsonNode ruleType = predicate == null ? null : predicate.get("ruleType");
		return ruleType != null && ruleType.isString() ? ruleType.asString() : null;
	}

	private tools.jackson.databind.JsonNode rawJson(String text) {
		if (text == null || text.isBlank()) {
			return null;
		}
		tools.jackson.databind.JsonNode node = json.readTree(text);
		return node == null || node.isNull() ? null : node;
	}

	/** 공고 날짜 4칸(신청 단위는 부모). 최초 게시일이 이 차수 게시일보다 늦으면(어긋난 원천) 최초 게시일을 null로. */
	NoticeDates dates(UUID noticeVersionId) {
		if (deadlines == null) {
			return NoticeDates.UNKNOWN;
		}
		return deadlines.read(noticeVersionId).map(d -> {
			java.time.Instant original = d.originalPublished();
			if (original != null && d.published() != null && original.isAfter(d.published())) {
				original = null;
			}
			return new NoticeDates(d.published(), original, d.registration(), d.bidClose());
		}).orElse(NoticeDates.UNKNOWN);
	}

	private static final java.util.regex.Pattern RULE_VERSION = java.util.regex.Pattern.compile(
		"[A-Za-z0-9][A-Za-z0-9._/:-]{0,63}");

	/**
	 * 채택을 만든 규칙 버전(BE3 11-11): 묶음의 S1·S2·S3·S4 행에 남은 정책 버전 그대로. 단계가 없거나(S3·S4 없는 묶음)
	 * 포트 형식에 맞지 않는 값(옛 수동 값 등)은 그 칸만 null, 전부 없으면 null(이전 형식). 고정 입력 조회가 형식 때문에 실패하지 않게 한다.
	 */
	static RuleVersions ruleVersions(Map<String, Object> bundle) {
		String s1 = valid((String) bundle.get("selection_policy_version"));
		String s2 = valid((String) bundle.get("aggregation_policy_version"));
		String s3 = valid((String) bundle.get("task_selection_policy_version"));
		String s4 = valid((String) bundle.get("weight_policy_version"));
		return s1 == null && s2 == null && s3 == null && s4 == null ? null : new RuleVersions(s1, s2, s3, s4);
	}

	private static String valid(String version) {
		return version != null && RULE_VERSION.matcher(version).matches() ? version : null;
	}

	/** BE2 영역 상태 → 포트 Area. READY_DATA인데 행이 없으면 NOT_READY로 낮춘다. */
	static Area area(NoticeFixedInput.Area area, UUID proof, boolean emptyRows) {
		return switch (area.status()) {
			case NoticeFixedInput.READY_DATA -> emptyRows ? new Area(AreaStatus.NOT_READY, null)
				: new Area(AreaStatus.READY_DATA, null);
			case NoticeFixedInput.EMPTY_CONFIRMED -> proof == null ? new Area(AreaStatus.NOT_READY, null)
				: new Area(AreaStatus.EMPTY_CONFIRMED, proof);
			default -> new Area(AreaStatus.NOT_READY, null);
		};
	}

	/**
	 * 과업 영역 → 포트 Area + 사유(BE3 11-07 확정). proofRef는 다른 영역처럼 S2, 검수 확정 0건일 때만 S3를 함께 준다.
	 * 원천 정상 0건은 NONE_FOUND, 핵심 과업 미선정(또는 READY_DATA인데 대표 과업이 비는 경우)은 CORE_TASKS_NOT_SELECTED.
	 * 채택 전·영역 미채택·미처리 등 다른 NOT_READY는 사유 없이 준다.
	 */
	static Area taskArea(NoticeFixedInput.Area area, UUID proof, boolean emptyRows, UUID taskSelectionId) {
		Area base = area(area, proof, emptyRows);
		if (base.status() == AreaStatus.EMPTY_CONFIRMED) {
			if (!NoticeFixedInputService.REASON_NO_CORE_TASKS_CONFIRMED.equals(area.reason())) {
				return new Area(AreaStatus.EMPTY_CONFIRMED, proof, TaskAreaReason.NONE_FOUND, null);
			}
			// 검수 확정 0건인데 S3가 없으면 원천 0건으로 바꾸지 않고 보류한다(BE3 리뷰)
			return taskSelectionId != null
				? new Area(AreaStatus.EMPTY_CONFIRMED, proof, TaskAreaReason.NO_CORE_TASKS_CONFIRMED, taskSelectionId)
				: new Area(AreaStatus.NOT_READY, null, TaskAreaReason.CORE_TASKS_NOT_SELECTED, null);
		}
		if (base.status() == AreaStatus.NOT_READY && (NoticeFixedInputService.REASON_CORE_TASKS_NOT_SELECTED.equals(area.reason())
			|| NoticeFixedInput.READY_DATA.equals(area.status()))) {
			return new Area(AreaStatus.NOT_READY, null, TaskAreaReason.CORE_TASKS_NOT_SELECTED, null);
		}
		return base;
	}

	static String stage(String raw) {
		return raw == null || raw.isBlank() ? UNSPECIFIED_STAGE : raw;
	}

	static StageKind kind(String raw) {
		if (raw == null) {
			return StageKind.OTHER;
		}
		String v = raw.toUpperCase(Locale.ROOT);
		if (v.contains("TECH") || raw.contains("기술")) {
			return StageKind.TECHNICAL;
		}
		if (v.contains("PRICE") || raw.contains("가격")) {
			return StageKind.PRICE;
		}
		return StageKind.OTHER;
	}

	/**
	 * 과업 근거 상태(BE3 11-10 합의). BE3 포트의 {@code TaskEvidenceState}와 같은 뜻이고, 보류할 경우를 {@link #HELD}로 더 둔다.
	 */
	enum TaskEvidence {
		/** 핵심 과업마다 013 근거가 있다. */
		ADOPTED_013,
		/** TASK로 채택한 R에 과업 013이 한 건도 없다(013 도입 전 봉인된 R). 핵심 과업 근거는 모두 비어 있다. */
		ADOPTION_HAS_NO_013,
		/** R에 013이 있는데 핵심 과업 일부·전부의 근거가 비었다 → NOT_READY(TASK_EVIDENCE_EMPTY). */
		HELD;

		/** BE3 포트 값. {@link #HELD}는 포트로 나가지 않는다(영역이 NOT_READY). */
		NoticeFixedInputSource.TaskEvidenceState portState() {
			return switch (this) {
				case ADOPTED_013 -> NoticeFixedInputSource.TaskEvidenceState.ADOPTED_013;
				case ADOPTION_HAS_NO_013 -> NoticeFixedInputSource.TaskEvidenceState.ADOPTION_HAS_NO_013;
				case HELD -> throw new IllegalStateException("HELD has no port state");
			};
		}
	}

	/**
	 * @param tasks             포트 핵심 과업(근거 포함)
	 * @param adoptionHas013    TASK로 채택한 R에 과업 013이 한 건이라도 있는지({@link CoreTaskEvidenceSpans#adoptionHasRequirementEvidence})
	 */
	static TaskEvidence taskEvidence(List<NoticeFixedInputSource.CoreTask> tasks, boolean adoptionHas013) {
		if (tasks.stream().allMatch(t -> !t.evidenceSpanIds().isEmpty())) {
			return TaskEvidence.ADOPTED_013;
		}
		if (!adoptionHas013 && tasks.stream().allMatch(t -> t.evidenceSpanIds().isEmpty())) {
			return TaskEvidence.ADOPTION_HAS_NO_013;
		}
		return TaskEvidence.HELD;
	}
}

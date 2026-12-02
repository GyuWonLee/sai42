package a509.sai42.analysis.result;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import a509.sai42.analysis.eligibility.EligibilityComposer;
import a509.sai42.analysis.eligibility.JudgmentStatus;
import a509.sai42.analysis.taskfit.TaskFitAssessmentStage;
import a509.sai42.analysis.worker.LlmAnalysisExecutionPipeline.EligibilityOnly;

/**
 * 운영 {@code Bindings.persistEligibilityOnly}·{@code persistTaskFit}의 구현 부품(§2·§11, 11-10). 결과 저장 TX 안에서 부른다.
 * 빈으로 등록하지 않는다: 운영 {@code Bindings}가 조립한다.
 * <ul>
 *   <li>규칙 트리는 호출자가 아니라 이 분석이 고정한 대상(101 {@code target_item_ids_json})의 010에서 읽는다.</li>
 *   <li>잎 조건은 계획의 판정이 반드시 있어야 한다. 논리 묶음은 판정이 오면 재조합값과 같아야 하고, 없으면 재조합값을 쓴다
 *       (적용되는 하위 조건이 하나도 없으면 해당 없음).</li>
 *   <li>충족인 잎 조건의 근거는 자격 전용 결과가 실어 온 분류 근거(056 ID)다. 없는 조건만 {@link EvidenceSource}에서 찾는다
 *       (계획 재사용 실행은 분류 응답이 없다). 그래도 없으면 게시하지 않고 보류한다.</li>
 *   <li>근거는 이 분석이 고정한 프로필 버전의 056이어야 한다.</li>
 *   <li>충족인 논리 묶음의 근거는 충족한 하위 조건의 근거를 모은 것이다.</li>
 * </ul>
 */
public final class AnalysisResultPersistence {

	/** 충족(SATISFIED) 판정을 뒷받침한 기업 근거(056) ID. 같은 분석이 고정한 프로필 리비전의 근거여야 한다. */
	@FunctionalInterface
	public interface EvidenceSource {
		Map<UUID, ? extends Collection<UUID>> supportingEvidence(UUID analysisId, Set<UUID> satisfiedRuleIds);
	}

	private record Rule(UUID id, UUID parent, boolean logical, String operator, boolean mandatory, String scope) {}

	/** 110 사유 코드(11-17): 회사 근거가 있는 제출 전 추정 점수. */
	public static final String SCORED_ESTIMATE = "SCORED_ESTIMATE";
	/** 110 사유 코드(11-17): 회사 근거 없이 받은 제출 전 추정 점수(정성 최저점·원문 구간 양수 점수). */
	public static final String SCORED_ESTIMATE_WITHOUT_COMPANY_EVIDENCE = "SCORED_ESTIMATE_WITHOUT_COMPANY_EVIDENCE";
	/** 추정 점수 사유 코드인지. */
	public static boolean estimateReason(String reason) {
		return SCORED_ESTIMATE.equals(reason) || SCORED_ESTIMATE_WITHOUT_COMPANY_EVIDENCE.equals(reason);
	}

	private final AnalysisResultRepository results;
	private final NamedParameterJdbcTemplate jdbc;
	private final EvidenceSource evidence;

	/** @param evidence 분류 근거가 없는 충족 조건의 근거를 찾을 곳. 없으면 null(그런 조건이 있으면 보류) */
	public AnalysisResultPersistence(AnalysisResultRepository results, NamedParameterJdbcTemplate jdbc, EvidenceSource evidence) {
		this.results = Objects.requireNonNull(results);
		this.jdbc = Objects.requireNonNull(jdbc);
		this.evidence = evidence;
	}

	public AnalysisResultPersistence(AnalysisResultRepository results, NamedParameterJdbcTemplate jdbc) {
		this(results, jdbc, null);
	}

	/** 조건별 판정(102)·근거 연결, 평가 항목 미평가(110), 자격 전용 {@code model_output_json}. 과업 결과는 {@link #persistTaskFit}이 잇는다. */
	public void persistEligibilityOnly(EligibilityOnly only) {
		persistEligibility(only.analysisId(), only.judgments(), only.supportingEvidence());
		var criteria = fixedCriteria(only.analysisId());
		results.saveEvaluationsNotEvaluated(only.analysisId(), criteria, only.scopedSourceReview()
            ? AnalysisResultRepository.SOURCE_REVIEW_REQUIRED : AnalysisResultRepository.ELIGIBILITY_NOT_SATISFIED);
		// 증명된 기준 0건·원문 확인 경로는 점수 없는 결과로 저장한다. 채점 CALL 부재는 원장 소유자 함수가 검증한다.
		String output = only.scopedSourceReview() || criteria.isEmpty() && only.summary() == JudgmentStatus.SOURCE_REVIEW_REQUIRED
			? results.scoringOutput(only.analysisId(), only.planId(), only.planHash(), true)
			: results.eligibilityOnlyOutput(only.analysisId(), only.planId(), only.planHash());
		results.saveModelOutput(only.analysisId(), output);
	}

	/**
	 * 공식 채점을 한 분석의 평가 항목 결과(110)·근거 연결(105)과 101 {@code model_output_json}(FE 11-10 요청 3번).
	 * <ul>
	 *   <li>평가됨 + 기업 근거 있음 → {@code READY}. 채점이 인용한 기업 근거(056 ID)를 연결한다.</li>
	 *   <li>평가됨인데 기업 근거 없음(0점), 평가 불가 → {@code PREPARATION_REQUIRED}(제안서에서 준비).</li>
	 *   <li>계획이 보류한 항목(가격 등) → {@code NOT_EVALUATED}, 보류 사유 그대로.</li>
	 *   <li>채점 대상이 아닌 고정 항목(상위 묶음 등) → {@code NOT_EVALUATED}.</li>
	 * </ul>
	 * 조건별 판정(102)은 {@link #persistEligibility}가 같은 TX에서 저장한다.
	 */
	public void persistScoring(a509.sai42.analysis.llm.application.AssessmentResultMapper.Candidate candidate) {
		UUID analysis = candidate.analysisId();
		Map<String, String> deferred = new LinkedHashMap<>();
		candidate.deferred().stream().filter(d -> d.kind() == a509.sai42.analysis.llm.api.ScoringPlan.DeferredKind.OFFICIAL)
			.forEach(d -> deferred.put(d.itemRef(), d.reason()));
		List<UUID> criteria = fixedCriteria(analysis);
		Set<String> fixed = new LinkedHashSet<>();
		criteria.forEach(id -> fixed.add(id.toString()));
		if (!fixed.containsAll(candidate.official().keySet())) throw mismatch("Scored item outside the fixed evaluation criteria");
		List<AnalysisResultRepository.EvaluationRow> rows = new ArrayList<>();
		Set<UUID> evidenceIds = new LinkedHashSet<>();
		for (UUID criterion : criteria) {
			var score = candidate.official().get(criterion.toString());
			if (score != null) {
				Set<UUID> company = new LinkedHashSet<>();
				for (var ref : score.evidence()) if (ref.domain() == a509.sai42.analysis.llm.api.EvidenceDomain.COMPANY) company.add(ref.evidenceId());
				boolean evaluated = score.status() == a509.sai42.analysis.llm.api.ScoringResponse.EvaluationStatus.EVALUATED;
				// 11-17: 제출 전 추정 점수(정성 추정 범위·원문 구간 양수 점수)는 사유 코드로 구분해 8.2가 추정으로 표시한다
				boolean estimated = candidate.estimated().contains(criterion.toString());
				if (evaluated && !company.isEmpty()) {
					rows.add(new AnalysisResultRepository.EvaluationRow(criterion, "READY", estimated ? SCORED_ESTIMATE : "SCORED", null, company));
					evidenceIds.addAll(company);
				} else {
					rows.add(new AnalysisResultRepository.EvaluationRow(criterion, "PREPARATION_REQUIRED",
						evaluated ? (estimated ? SCORED_ESTIMATE_WITHOUT_COMPANY_EVIDENCE : "SCORED_WITHOUT_COMPANY_EVIDENCE") : "NOT_EVALUABLE",
						null, Set.of()));
				}
			} else if (deferred.containsKey(criterion.toString())) {
				rows.add(new AnalysisResultRepository.EvaluationRow(criterion, "NOT_EVALUATED", "DEFERRED", deferred.get(criterion.toString()), Set.of()));
			} else {
				rows.add(new AnalysisResultRepository.EvaluationRow(criterion, "NOT_EVALUATED", "NOT_SCORED_ITEM", "NOT_SCORED_ITEM", Set.of()));
			}
		}
		requireOwnedEvidence(analysis, evidenceIds);
		results.saveEvaluations(analysis, rows);
		results.saveModelOutput(analysis, results.scoringOutput(analysis, candidate.planId(), candidate.planHash(), notScored(candidate)));
	}

	/**
	 * 미평가 결과를 허용할지: 평가된 공식 항목·가산 항목이 하나도 없을 때. 실제로 미평가로 닫히는 것은
	 * SCORING 호출이 하나도 없을 때뿐이다(원장 함수가 확인, 실패·결과 모름 호출이 있으면 거절). 점수를 만들어 우회하지 않는다.
	 */
	static boolean notScored(a509.sai42.analysis.llm.application.AssessmentResultMapper.Candidate candidate) {
		boolean anyEvaluated = candidate.official().values().stream()
			.anyMatch(s -> s.status() == a509.sai42.analysis.llm.api.ScoringResponse.EvaluationStatus.EVALUATED);
		return !anyEvaluated && candidate.bonus().isEmpty();
	}

	/**
	 * 조건별 판정(102)과 충족 판정의 기업 근거 연결(105).
	 * @param carried 규칙 → 판정 근거(056 ID). 2단계 분류가 인용한 기업 근거에서 온다
	 */
	/**
	 * 고정한 010 트리와 계획의 판정으로 자격 요약을 재조합한다(11-11, 9.6 입력의 자격 판정). 저장({@link #persistEligibility})과 같은 규칙이며
	 * 저장하지 않는다. 고정 트리 밖 판정·판정 없는 잎은 거절한다.
	 */
	public EligibilityComposer.Outcome compose(UUID analysis, Map<UUID, JudgmentStatus> judgments) {
		Objects.requireNonNull(judgments);
		List<Rule> rules = fixedRules(analysis);
		Map<UUID, List<Rule>> children = tree(rules, judgments);
		return new EligibilityComposer().compose(children.getOrDefault(null, List.of()).stream()
			.map(rule -> node(rule, children, judgments)).toList());
	}

	private List<Rule> fixedRules(UUID analysis) {
		return jdbc.query("""
			SELECT r.id, r.parent_rule_id, r.rule_kind, r.logical_operator, r.is_mandatory, r.application_scope
			FROM company_opportunity_analyses a
			CROSS JOIN LATERAL jsonb_array_elements_text(a.target_item_ids_json) t(id)
			JOIN v_be3_eligibility_rule r ON r.id = t.id::uuid
			WHERE a.id = :analysis AND a.analysis_status = 'RUNNING'
			ORDER BY r.rule_order, r.id
			""", new MapSqlParameterSource("analysis", analysis), (rs, n) -> new Rule(rs.getObject("id", UUID.class),
			rs.getObject("parent_rule_id", UUID.class), "LOGICAL".equals(rs.getString("rule_kind")), rs.getString("logical_operator"),
			rs.getBoolean("is_mandatory"), rs.getString("application_scope")));
	}

	private Map<UUID, List<Rule>> tree(List<Rule> rules, Map<UUID, JudgmentStatus> judgments) {
		Set<UUID> ids = new LinkedHashSet<>();
		Map<UUID, List<Rule>> children = new LinkedHashMap<>();
		for (Rule rule : rules) ids.add(rule.id());
		for (Rule rule : rules) {
			if (rule.parent() != null && !ids.contains(rule.parent())) throw mismatch("Rule parent is outside the fixed targets: " + rule.id());
			children.computeIfAbsent(rule.parent(), k -> new ArrayList<>()).add(rule);
		}
		if (!ids.containsAll(judgments.keySet())) throw mismatch("Judgment for a rule outside the fixed targets");
		for (Rule rule : rules) {
			if (!rule.logical() && !judgments.containsKey(rule.id())) throw mismatch("Fixed rule has no judgment: " + rule.id());
		}
		return children;
	}

	public void persistEligibility(UUID analysis, Map<UUID, JudgmentStatus> judgments, Map<UUID, Set<UUID>> carried) {
		Objects.requireNonNull(judgments);
		Map<UUID, Set<UUID>> carriedEvidence = carried == null ? Map.of() : carried;
		List<Rule> rules = jdbc.query("""
			SELECT r.id, r.parent_rule_id, r.rule_kind, r.logical_operator, r.is_mandatory, r.application_scope
			FROM company_opportunity_analyses a
			CROSS JOIN LATERAL jsonb_array_elements_text(a.target_item_ids_json) t(id)
			JOIN v_be3_eligibility_rule r ON r.id = t.id::uuid
			WHERE a.id = :analysis AND a.analysis_status = 'RUNNING'
			ORDER BY r.rule_order, r.id
			""", new MapSqlParameterSource("analysis", analysis), (rs, n) -> new Rule(rs.getObject("id", UUID.class),
			rs.getObject("parent_rule_id", UUID.class), "LOGICAL".equals(rs.getString("rule_kind")), rs.getString("logical_operator"),
			rs.getBoolean("is_mandatory"), rs.getString("application_scope")));
		Set<UUID> ids = new LinkedHashSet<>();
		Map<UUID, List<Rule>> children = new LinkedHashMap<>();
		for (Rule rule : rules) ids.add(rule.id());
		for (Rule rule : rules) {
			if (rule.parent() != null && !ids.contains(rule.parent())) throw mismatch("Rule parent is outside the fixed targets: " + rule.id());
			children.computeIfAbsent(rule.parent(), k -> new ArrayList<>()).add(rule);
		}
		if (!ids.containsAll(judgments.keySet())) throw mismatch("Judgment for a rule outside the fixed targets");
		for (Rule rule : rules) {
			if (!rule.logical() && !judgments.containsKey(rule.id())) throw mismatch("Fixed rule has no judgment: " + rule.id());
		}
		var outcome = new EligibilityComposer().compose(children.getOrDefault(null, List.of()).stream()
			.map(rule -> node(rule, children, judgments)).toList());
		for (Rule rule : rules) {
			if (rule.logical() && judgments.containsKey(rule.id())
				&& judgments.get(rule.id()) != outcome.judgments().get(rule.id())) {
				throw mismatch("Group judgment differs from recomposition: " + rule.id());
			}
		}
		Set<UUID> satisfiedLeaves = new LinkedHashSet<>();
		for (Rule rule : rules) {
			if (!rule.logical() && outcome.judgments().get(rule.id()) == JudgmentStatus.SATISFIED) satisfiedLeaves.add(rule.id());
		}
		Map<UUID, Collection<UUID>> leafEvidence = new LinkedHashMap<>();
		Set<UUID> missing = new LinkedHashSet<>();
		for (UUID leaf : satisfiedLeaves) {
			Set<UUID> leafCarried = carriedEvidence.get(leaf);
			if (leafCarried == null || leafCarried.isEmpty()) missing.add(leaf); else leafEvidence.put(leaf, leafCarried);
		}
		if (!missing.isEmpty() && evidence != null) {
			evidence.supportingEvidence(analysis, missing).forEach((rule, found) -> {
				if (missing.contains(rule) && found != null && !found.isEmpty()) leafEvidence.put(rule, List.copyOf(found));
			});
		}
		if (!leafEvidence.keySet().containsAll(satisfiedLeaves)) {
			// 근거 없이 충족을 게시하지 않는다. 최종화도 거절하므로 저장 전에 보류로 돌린다.
			throw new a509.sai42.analysis.llm.api.AssessmentFailure(a509.sai42.analysis.llm.api.AssessmentFailure.Stage.PLAN,
				a509.sai42.analysis.llm.api.AssessmentFailure.Kind.PLAN_NOT_READY,
				"ELIGIBILITY_EVIDENCE_MISSING: a satisfied eligibility judgment has no company evidence");
		}
		Set<UUID> evidenceIds = new LinkedHashSet<>();
		leafEvidence.values().forEach(evidenceIds::addAll);
		requireOwnedEvidence(analysis, evidenceIds);
		Map<UUID, Set<UUID>> supporting = new LinkedHashMap<>();
		for (Rule rule : children.getOrDefault(null, List.of())) collect(rule, children, outcome.judgments(), leafEvidence, supporting);
		Map<UUID, String> scopes = new LinkedHashMap<>();
		for (Rule rule : rules) scopes.put(rule.id(), rule.scope());

		results.saveEligibility(analysis, outcome.judgments(), scopes, supporting);
	}

	/** 이 분석이 고정한 평가 항목(012). */
	private List<UUID> fixedCriteria(UUID analysis) {
		return jdbc.queryForList("""
			SELECT c.id FROM company_opportunity_analyses a
			CROSS JOIN LATERAL jsonb_array_elements_text(a.target_item_ids_json) t(id)
			JOIN v_be3_evaluation_criterion c ON c.id = t.id::uuid
			WHERE a.id = :analysis
			ORDER BY c.id
			""", new MapSqlParameterSource("analysis", analysis), UUID.class);
	}

	/** 근거는 이 분석이 고정한 프로필 버전의 056이어야 한다. */
	private void requireOwnedEvidence(UUID analysis, Set<UUID> evidenceIds) {
		if (evidenceIds.isEmpty()) return;
		Integer owned = jdbc.queryForObject("""
			SELECT count(*) FROM company_profile_revision_evidence e
			JOIN company_opportunity_analyses a ON a.company_profile_revision_id = e.company_profile_revision_id
			WHERE a.id = :analysis AND e.id IN (:ids)
			""", new MapSqlParameterSource("analysis", analysis).addValue("ids", evidenceIds), Integer.class);
		if (owned == null || owned != evidenceIds.size()) throw mismatch("Evidence is outside the fixed company profile revision");
	}

	/** 과업 결과(103)와 101 요약. */
	public void persistTaskFit(UUID analysisId, TaskFitAssessmentStage.Assessment assessment) {
		results.saveTaskFit(analysisId, assessment);
	}

	private static EligibilityComposer.Node node(Rule rule, Map<UUID, List<Rule>> children, Map<UUID, JudgmentStatus> judgments) {
		List<EligibilityComposer.Node> kids = children.getOrDefault(rule.id(), List.of()).stream().map(r -> node(r, children, judgments)).toList();
		if (!rule.logical()) {
			JudgmentStatus status = judgments.get(rule.id());
			return new EligibilityComposer.Node(rule.id(), rule.mandatory(), status == null, null, status, kids);
		}
		boolean notApplicable = judgments.containsKey(rule.id()) ? judgments.get(rule.id()) == null
			: EligibilityComposer.Node.noApplicableChild(kids);
		return new EligibilityComposer.Node(rule.id(), rule.mandatory(), notApplicable, operator(rule.operator()), null, kids);
	}

	private static EligibilityComposer.Operator operator(String value) {
		return switch (value == null ? "" : value) {
			case "AND" -> EligibilityComposer.Operator.AND;
			case "OR" -> EligibilityComposer.Operator.OR;
			case "NOT" -> EligibilityComposer.Operator.NOT;
			default -> EligibilityComposer.Operator.UNKNOWN;
		};
	}

	/** 충족 판정의 근거: 잎은 근거 출처에서, 논리 묶음은 충족한 하위 조건의 근거를 모은다. */
	private static Set<UUID> collect(Rule rule, Map<UUID, List<Rule>> children, Map<UUID, JudgmentStatus> judgments,
		Map<UUID, ? extends Collection<UUID>> leafEvidence, Map<UUID, Set<UUID>> out) {
		Set<UUID> own = new LinkedHashSet<>();
		for (Rule child : children.getOrDefault(rule.id(), List.of())) own.addAll(collect(child, children, judgments, leafEvidence, out));
		if (judgments.get(rule.id()) != JudgmentStatus.SATISFIED) return Set.of();
		if (!rule.logical()) {
			Collection<UUID> found = leafEvidence.get(rule.id());
			own = found == null ? new LinkedHashSet<>() : new LinkedHashSet<>(found);
		}
		out.put(rule.id(), own);
		return own;
	}

	private static IllegalStateException mismatch(String message) {
		return new IllegalStateException("Eligibility result does not match the fixed rules: " + message);
	}
}

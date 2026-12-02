package a509.sai42.analysis.result;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.analysis.eligibility.JudgmentStatus;
import a509.sai42.analysis.taskfit.TaskFitAssessmentStage;
import a509.sai42.analysis.taskfit.TaskFitCalculator;
import a509.sai42.analysis.taskfit.TaskRelevance;
import a509.sai42.common.entity.IdGenerator;
import tools.jackson.databind.json.JsonMapper;

/**
 * 결과 저장 TX(운영 {@code Bindings.persist*})의 DB 부분(§2·§11, 11-10). RUNNING 101에 조건별 판정(102)·과업 결과(103)·
 * 평가 준비 결과(110)와 101 요약 칸을 남긴다. 게시는 하지 않는다(별도 TX의 {@code sp_finalize_analysis}).
 * <ul>
 *   <li>102: 계획의 규칙별 판정을 그대로 저장한다. 논리 묶음도 조합된 값으로 저장한다(최종화가 다시 조합해 대조).</li>
 *   <li>110: 공식 채점을 하지 않은 분석은 평가 항목마다 {@code NOT_EVALUATED}를 남긴다.</li>
 *   <li>103: 비교 가능한 과업만 저장한다. 긍정 관련도는 기업 근거(056) 연결을 함께 남긴다. 정상 비교 불가 과업의 103 표현은
 *       AI와 합의 전이라(협의 2번) 유료 결과를 버리지 않도록 보류한다.</li>
 *   <li>101: 자격·적합도·그룹·집계·요약과 현재 품질 전이를 남긴다. 품질 결정의 시작 값이 없으면 현재 값을 쓴다.</li>
 * </ul>
 */
@Repository
public class AnalysisResultRepository {

	public static final String POLICY_VERSION = "be3-result/v1";
	public static final String ELIGIBILITY_NOT_SATISFIED = "ELIGIBILITY_NOT_SATISFIED";
	public static final String SOURCE_REVIEW_REQUIRED = "SOURCE_REVIEW_REQUIRED";

	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper json = new JsonMapper();
	private final ResultSummaryJsonFactory summaries = new ResultSummaryJsonFactory();

	public AnalysisResultRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * @param judgments 규칙 ID → 판정(해당 없음은 null). 선언된 자격 규칙 전부여야 한다
	 * @param scopes    규칙 ID → 010 적용 범위({@code application_scope})
	 * @param supporting 규칙 ID → 그 판정을 뒷받침한 기업 근거(056) ID. 충족(SATISFIED) 판정은 하나 이상 있어야 한다(최종화 조건).
	 *                  논리 묶음이 충족이면 충족한 하위 조건의 근거를 모아 넘긴다
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public void saveEligibility(UUID analysisId, Map<UUID, JudgmentStatus> judgments, Map<UUID, String> scopes,
		Map<UUID, ? extends Collection<UUID>> supporting) {
		for (var entry : judgments.entrySet()) {
			String scope = scopes.get(entry.getKey());
			if (scope == null) throw new IllegalStateException("Eligibility rule has no fixed application scope: " + entry.getKey());
			JudgmentStatus status = entry.getValue();
			Collection<UUID> evidence = supporting.get(entry.getKey());
			if (status == JudgmentStatus.SATISFIED && (evidence == null || evidence.isEmpty())) {
				throw new IllegalStateException("Satisfied eligibility judgment has no supporting company evidence: " + entry.getKey());
			}
			UUID result = IdGenerator.newId();
			jdbc.update("""
				INSERT INTO eligibility_results(id, analysis_id, eligibility_rule_id, is_not_applicable, judgment_status, reason_text,
				    application_scope, policy_version)
				VALUES(:id, :analysis, :rule, :na, :status, :reason, :scope, :policy)
				""", new MapSqlParameterSource("id", result).addValue("analysis", analysisId).addValue("rule", entry.getKey())
				.addValue("na", status == null).addValue("status", status == null ? null : status.name())
				.addValue("reason", status == null ? "NOT_APPLICABLE" : status.name()).addValue("scope", scope).addValue("policy", POLICY_VERSION));
			if (status != JudgmentStatus.SATISFIED) continue;
			for (UUID id : new java.util.LinkedHashSet<>(evidence)) {
				jdbc.update("""
					INSERT INTO analysis_evidence_links(id, analysis_id, company_profile_revision_evidence_id, eligibility_result_id,
					    evidence_role, reason_text)
					VALUES(:id, :analysis, :evidence, :result, 'SUPPORTING', 'ELIGIBILITY_EVIDENCE')
					""", new MapSqlParameterSource("id", IdGenerator.newId()).addValue("analysis", analysisId).addValue("evidence", id)
					.addValue("result", result));
			}
		}
	}

	/**
	 * 평가 항목 결과 한 행(110).
	 * @param notEvaluatedReason {@code NOT_EVALUATED}일 때만 값이 있다
	 * @param supporting         {@code READY}일 때 연결할 기업 근거(056 ID). 비어 있으면 안 된다
	 */
	public record EvaluationRow(UUID criterionId, String status, String reason, String notEvaluatedReason, Set<UUID> supporting) {
		public EvaluationRow {
			Objects.requireNonNull(criterionId); Objects.requireNonNull(status); Objects.requireNonNull(reason);
			supporting = supporting == null ? Set.of() : Set.copyOf(supporting);
			if (("NOT_EVALUATED".equals(status)) != (notEvaluatedReason != null)) throw new IllegalArgumentException("notEvaluatedReason");
			if ("READY".equals(status) == supporting.isEmpty()) throw new IllegalArgumentException("READY needs company evidence and only READY links it");
		}
	}

	/** 평가 항목 결과(110)와 READY 항목의 기업 근거 연결(105). */
	@Transactional(propagation = Propagation.MANDATORY)
	public void saveEvaluations(UUID analysisId, Collection<EvaluationRow> rows) {
		for (EvaluationRow row : rows) {
			UUID result = IdGenerator.newId();
			jdbc.update("""
				INSERT INTO evaluation_preparation_results(id, analysis_id, evaluation_criterion_id, preparation_status, reason_text,
				    missing_information_json, not_evaluated_reason, policy_version)
				VALUES(:id, :analysis, :criterion, :status, :reason, '[]', :notEvaluated, :policy)
				""", new MapSqlParameterSource("id", result).addValue("analysis", analysisId).addValue("criterion", row.criterionId())
				.addValue("status", row.status()).addValue("reason", row.reason()).addValue("notEvaluated", row.notEvaluatedReason())
				.addValue("policy", POLICY_VERSION));
			for (UUID evidence : new java.util.TreeSet<>(row.supporting())) {
				jdbc.update("""
					INSERT INTO analysis_evidence_links(id, analysis_id, company_profile_revision_evidence_id, evaluation_preparation_result_id,
					    evidence_role, reason_text)
					VALUES(:id, :analysis, :evidence, :result, 'SUPPORTING', 'SCORING_EVIDENCE')
					""", new MapSqlParameterSource("id", IdGenerator.newId()).addValue("analysis", analysisId).addValue("evidence", evidence)
					.addValue("result", result));
			}
		}
	}

	/**
	 * 채점 결과의 101 {@code model_output_json}. 원장에 검증된 채점 호출(SCORING CALL)의 결과를 그대로 옮긴다
	 * (101 가드가 같은 값인지 대조한다). 검증된 채점 호출이 없으면 예외.
	 */
	public String scoredOutput(UUID analysisId, UUID planId, String planHash) {
		return scoringOutput(analysisId, planId, planHash, false);
	}

	/**
	 * 채점 단계의 101 {@code model_output_json}. 검증된 채점 호출이 정확히 하나면 그 결과(LLM_ASSESSMENT)이고,
	 * {@code allowNotScored}이면서 SCORING 호출이 하나도 없으면 미평가 결과(NOT_SCORED, V202611122100_03).
	 * 그 밖(검증 안 된 호출만 있음 등)은 예외. 앱 런타임 역할은 원장 표를 읽을 수 없으므로 소유자 함수 {@code fn_be3_adopted_output}이 조립한다.
	 */
	public String scoringOutput(UUID analysisId, UUID planId, String planHash, boolean allowNotScored) {
		return adoptedOutput(analysisId, planId, planHash, "SCORING", allowNotScored);
	}

	private String adoptedOutput(UUID analysisId, UUID planId, String planHash, String kind, boolean allowNotScored) {
		try {
			return jdbc.queryForObject("SELECT fn_be3_adopted_output(:analysis, :plan, :hash, :kind, :allow)",
				new MapSqlParameterSource("analysis", analysisId).addValue("plan", planId).addValue("hash", planHash)
					.addValue("kind", kind).addValue("allow", allowNotScored), String.class);
		} catch (org.springframework.dao.DataAccessException ex) {
			Throwable root = ex.getMostSpecificCause();
			throw new IllegalStateException(root == null ? ex.getMessage() : root.getMessage(), ex);
		}
	}

	/** 공식 채점을 하지 않은 분석의 평가 항목 결과. */
	@Transactional(propagation = Propagation.MANDATORY)
	public void saveEvaluationsNotEvaluated(UUID analysisId, Collection<UUID> criterionIds, String notEvaluatedReason) {
		Objects.requireNonNull(notEvaluatedReason);
		for (UUID criterion : criterionIds) {
			jdbc.update("""
				INSERT INTO evaluation_preparation_results(id, analysis_id, evaluation_criterion_id, preparation_status, reason_text,
				    missing_information_json, not_evaluated_reason, policy_version)
				VALUES(:id, :analysis, :criterion, 'NOT_EVALUATED', :reason, '[]', :reason, :policy)
				""", new MapSqlParameterSource("id", IdGenerator.newId()).addValue("analysis", analysisId).addValue("criterion", criterion)
				.addValue("reason", notEvaluatedReason).addValue("policy", POLICY_VERSION));
		}
	}

	/**
	 * 과업 결과(103)와 101 요약 칸. 101 {@code model_output_json}은 {@link #saveModelOutput}이 따로 남긴다.
	 *
	 * 정상 비교 불가 과업(11-11 AI 수용안·BE3 확정, {@code V202611121600_03})은 {@code comparable=false}·관련도 없음·사유로 남기고 0점으로 저장하지 않는다.
	 * 참가 제한(과업 적합도 의도적 미실행)과 증명된 빈 과업은 과업 결과가 없어 103 행을 만들지 않는다.
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public void saveTaskFit(UUID analysisId, TaskFitAssessmentStage.Assessment fit) {
		Objects.requireNonNull(fit);
		for (TaskRelevance relevance : fit.relevances()) {
			UUID result = IdGenerator.newId();
			boolean comparable = relevance.comparable();
			jdbc.update("""
				INSERT INTO requirement_results(id, analysis_id, requirement_id, relevance_status, comparable, non_comparable_reason, reason_text,
				    missing_information_json, input_refs_json, policy_version)
				VALUES(:id, :analysis, :task, :status, :comparable, :nonComparable, :reason, '[]', CAST(:refs AS jsonb), :policy)
				""", new MapSqlParameterSource("id", result).addValue("analysis", analysisId).addValue("task", relevance.taskId())
				.addValue("status", comparable ? relevance.relevance().name() : null).addValue("comparable", comparable)
				.addValue("nonComparable", comparable ? null : relevance.nonComparableReason())
				.addValue("reason", comparable ? "TASK_MATCH_" + relevance.relevance().name() : "TASK_MATCH_NOT_COMPARABLE_" + relevance.nonComparableReason())
				.addValue("refs", projectRefs(relevance)).addValue("policy", fit.rulesVersion()));
			for (UUID evidence : relevance.companyEvidenceIds()) {
				jdbc.update("""
					INSERT INTO analysis_evidence_links(id, analysis_id, company_profile_revision_evidence_id, requirement_result_id,
					    evidence_role, reason_text)
					VALUES(:id, :analysis, :evidence, :result, 'SUPPORTING', 'TASK_MATCH_EVIDENCE')
					""", new MapSqlParameterSource("id", IdGenerator.newId()).addValue("analysis", analysisId).addValue("evidence", evidence)
					.addValue("result", result));
			}
		}
		var decision = fit.decision();
		Map<String, Object> sorting = new LinkedHashMap<>(fit.sortingBasis());
		String summary = summaries.create(List.of(), List.of(), List.of(), sorting, decision.needsCompanyInput(), decision.needsSourceReview(), Map.of(),
			fit.inputLimit());
		int updated = jdbc.update("""
			UPDATE company_opportunity_analyses a SET
			    final_quality_transition_id = t.id,
			    quality_decision_json = jsonb_build_object('schema_version', 1,
			        'start', COALESCE(a.quality_decision_json -> 'start', q.decision), 'final', q.decision),
			    eligibility_summary = :eligibility, task_fit_summary = :fit, recommendation_group = :group,
			    task_fit_total_count = :total, task_fit_comparable_count = :comparable, primary_reason = :reason,
			    result_summary_json = CAST(:summary AS jsonb), decision_basis_at = CURRENT_TIMESTAMP
			FROM opportunity_revision r
			JOIN processing_run t ON t.opportunity_revision_id = r.id AND t.event_type = 'QUALITY_TRANSITION'
			    AND t.transition_seq = r.current_transition_seq
			CROSS JOIN LATERAL (
			    SELECT jsonb_build_object('policy_version', p.policy_version, 'allowed_for_analysis', p.allowed_for_analysis,
			        'allowed_for_publication', p.allowed_for_publication, 'reason_code', p.reason_code) AS decision
			    FROM fn_quality_policy(r.overall_status::text, r.quality_state_json) p) q
			WHERE a.id = :analysis AND a.analysis_status = 'RUNNING' AND r.id = a.opportunity_revision_id
			""", new MapSqlParameterSource("analysis", analysisId)
			.addValue("eligibility", decision.eligibility().name()).addValue("fit", decision.taskFit().grade().name())
			.addValue("group", decision.group().name()).addValue("total", decision.taskFit().totalTaskCount())
			.addValue("comparable", decision.taskFit().comparableTaskCount()).addValue("reason", primaryReason(fit))
			.addValue("summary", summary));
		if (updated != 1) throw new IllegalStateException("Analysis is not RUNNING or has no current quality transition");
	}

	/** 101 {@code model_output_json}: 공식 채점 결과 또는 {@link #eligibilityOnlyOutput}. 최종화는 이 값이 있어야 성공 처리한다. */
	@Transactional(propagation = Propagation.MANDATORY)
	public void saveModelOutput(UUID analysisId, String modelOutputJson) {
		Objects.requireNonNull(modelOutputJson);
		int updated = jdbc.update("""
			UPDATE company_opportunity_analyses SET model_output_json = CAST(:output AS jsonb)
			WHERE id = :analysis AND analysis_status = 'RUNNING'
			""", new MapSqlParameterSource("analysis", analysisId).addValue("output", modelOutputJson));
		if (updated != 1) throw new IllegalStateException("Analysis is not RUNNING");
	}

	/**
	 * 자격 전용 결과의 101 {@code model_output_json}(V202611101430_03). 계획이 원장에 등록돼 있으면 그 행을 가리키고,
	 * 원장 등록 전 분석(실행 체크섬 없음)이면 종류만 남긴다. 조립은 {@code fn_be3_adopted_output}(앱 역할은 원장을 읽지 못함).
	 */
	public String eligibilityOnlyOutput(UUID analysisId, UUID planId, String planHash) {
		return adoptedOutput(analysisId, planId, planHash, "ELIGIBILITY_ONLY", false);
	}

	/** 과업 결과의 입력 참조: 9.6이 이 과업과 연결한 회사 실적 {@code [{"type":"COMPANY_PROJECT","id":...}]}(ID 순, 8.1 유사 실적 건수). */
	String projectRefs(TaskRelevance relevance) {
		List<Map<String, Object>> refs = new ArrayList<>();
		relevance.projectIds().stream().map(UUID::toString).sorted()
			.forEach(id -> refs.add(Map.of("type", PROJECT_REF_TYPE, "id", id)));
		return json.writeValueAsString(refs);
	}

	/** 과업 결과 {@code input_refs_json}의 회사 실적 참조 종류. */
	public static final String PROJECT_REF_TYPE = "COMPANY_PROJECT";

	static String primaryReason(TaskFitAssessmentStage.Assessment fit) {
		var state = fit.decision().taskFit().state();
		if (state == TaskFitCalculator.State.PROVEN_NO_CORE_TASKS) return TaskFitCalculator.NO_CORE_TASKS;
		if (fit.decision().eligibility() != JudgmentStatus.SATISFIED) return ELIGIBILITY_NOT_SATISFIED;
		if (state != TaskFitCalculator.State.CALCULATED) return state.name();
		return "TASK_FIT_" + fit.decision().taskFit().grade().name();
	}
}

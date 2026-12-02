package a509.sai42.analysis.repository;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.*;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.analysis.model.AnalysisReadModel;

@Repository
public class AnalysisQueryRepository {
    private final NamedParameterJdbcTemplate jdbc;
    public AnalysisQueryRepository(NamedParameterJdbcTemplate jdbc) { this.jdbc=jdbc; }
    public Map<UUID,AnalysisReadModel> find(UUID company, DataBasis basis, Collection<UUID> notices) {
        if(notices.isEmpty()) return Map.of();
        var result=jdbc.query("""
            SELECT wanted.id notice_id, a.id analysis_id, a.opportunity_revision_id, a.company_profile_revision_id,
                CASE WHEN a.id IS NOT NULL THEN 'SUCCEEDED' ELSE COALESCE(latest.item_status,'NOT_REQUESTED') END job_status,
                COALESCE(a.current_validity,'NO_RESULT') validity, a.recommendation_group,
                a.eligibility_summary,a.task_fit_summary,a.result_summary_json::text,
                fixed.target_profile_version,a.analysis_version,a.completed_at,a.invalidation_reason,a.invalidated_at,
                a.task_fit_comparable_count,a.task_fit_total_count,cr.publication_status,
                score.official_score,score.bonus_score,a.recommendation_reason,a.prompt_version
            FROM unnest(ARRAY[:notices]::uuid[]) wanted(id)
            LEFT JOIN current_recommendations cr ON cr.company_id=:company AND cr.opportunity_id=wanted.id AND cr.data_basis=:basis
            LEFT JOIN company_opportunity_analyses a ON a.id=cr.analysis_id AND a.data_basis=cr.data_basis
                AND a.analysis_status='SUCCEEDED' AND a.publication_outcome='PUBLISHED'
            LEFT JOIN analysis_job_items fixed ON fixed.id=a.analysis_job_item_id
            -- 8.1 추천 목록과 같은 기준: 채택된 채점 결과이고 평가된 공식 항목이 하나 이상일 때만 점수가 있다
            LEFT JOIN LATERAL (
                SELECT CASE WHEN o.complete THEN o.total END official_score, CASE WHEN o.complete AND o.total IS NOT NULL THEN b.total END bonus_score
                FROM (SELECT SUM(CASE WHEN value->>'status'='EVALUATED' AND jsonb_typeof(value->'score')='number'
                                      THEN (value->>'score')::numeric END) total,
                             -- 모양이 온전하면(평가됨+숫자 점수, 또는 평가 불가) 평가된 항목 합을 점수로 준다. 평가 불가 항목은 빼고 수·배점을 따로 준다(FE 11-12)
                             COUNT(*) FILTER (WHERE (value->>'status'='EVALUATED' AND jsonb_typeof(value->'score')='number')
                                 OR value->>'status'='NOT_EVALUABLE') = COUNT(*) complete
                      FROM jsonb_array_elements(CASE WHEN jsonb_typeof(a.model_output_json->'officialScores')='array'
                          THEN a.model_output_json->'officialScores' ELSE '[]'::jsonb END)) o,
                     (SELECT COALESCE(SUM(CASE WHEN value->>'status'='EVALUATED' AND jsonb_typeof(value->'score')='number'
                                               THEN (value->>'score')::numeric END), 0) total
                      FROM jsonb_array_elements(CASE WHEN jsonb_typeof(a.model_output_json->'bonusScores')='array'
                          THEN a.model_output_json->'bonusScores' ELSE '[]'::jsonb END)) b
                WHERE a.adopted_plan_id IS NOT NULL AND a.model_output_json->>'result_kind'='LLM_ASSESSMENT'
            ) score ON true
            LEFT JOIN LATERAL (
                SELECT i.item_status FROM analysis_job_items i
                WHERE i.company_id=:company AND i.opportunity_id=wanted.id AND i.data_basis=:basis
                ORDER BY i.request_sequence DESC LIMIT 1
            ) latest ON true
            """, Map.of("notices",notices,"company",company,"basis",basis.name()), (r,row)->{
                // API-TBD-026: no approved blocked-result response exists yet. Do not expose it
                // as a usable CURRENT result or mislabel it INVALIDATED/NO_RESULT.
                if("BLOCKED".equals(r.getString("publication_status")) && !"INVALIDATED".equals(r.getString("validity")))
                    throw new a509.sai42.common.exception.BusinessException(
                        a509.sai42.common.exception.CommonErrorCode.INTERNAL_SERVER_ERROR);
                return new AnalysisReadModel(
                r.getObject("notice_id",UUID.class),r.getObject("analysis_id",UUID.class),r.getObject("opportunity_revision_id",UUID.class),
                r.getObject("company_profile_revision_id",UUID.class),r.getString("job_status"),r.getString("validity"),
                r.getString("recommendation_group"),r.getString("eligibility_summary"),r.getString("task_fit_summary"),r.getString("result_summary_json"),
                r.getObject("target_profile_version",Long.class),r.getObject("analysis_version",Long.class),
                instant(r.getTimestamp("completed_at")),r.getString("invalidation_reason"),instant(r.getTimestamp("invalidated_at")),
                r.getObject("task_fit_comparable_count",Integer.class),r.getObject("task_fit_total_count",Integer.class),
                r.getBigDecimal("official_score"),r.getBigDecimal("bonus_score"),r.getString("recommendation_reason"),
                r.getString("prompt_version"));
            });
        Map<UUID,AnalysisReadModel> map=new LinkedHashMap<>(); result.forEach(r->map.put(r.noticeId(),r)); return map;
    }
    /**
     * 회사 단위 필요 정보(§14) 원천 행. 현재 게시(VISIBLE·CURRENT)된 COMPANY_SHARED 분석 중 참가 제한이 아닌 분석에서 두 가지를 모은다.
     * <ul>
     *   <li>110 적용 대상 조건 가운데 COMPANY_INFO_REQUIRED({@code ruleId} 있음, {@code filterCode}·{@code filterReason} null)</li>
     *   <li>112 정형 제한 필터(업종·지역) 가운데 UNDETERMINED({@code filterCode}·{@code filterReason} 있음, {@code ruleId} null).
     *       어떤 사유가 회사 정보 부족인지는 서비스가 정한다(112는 판정 상태를 UNDETERMINED 하나로 줄여 저장한다)</li>
     * </ul>
     * {@code eligibilitySummary}는 분석의 자격 요약, {@code reanalysis}는 그 공고의 최신 작업이 대기·진행 중일 때만 값이 있다.
     */
    public record RequiredCondition(UUID noticeId, UUID noticeVersionId, UUID analysisId, UUID ruleId, String filterCode,
        String filterReason, String eligibilitySummary, String reanalysis) {
        public RequiredCondition {
            if((ruleId==null)==(filterCode==null)) throw new IllegalArgumentException("Exactly one of ruleId and filterCode required");
        }
    }
    public static final int REQUIRED_CONDITION_LIMIT = 2000;
    /**
     * 11-15: 102 조건 줄 {@code er}의 조상 묶음 중 하나라도 충족이거나 해당 없음인지(같은 분석의 102 판정). 그런 줄은 값을 채워도
     * 자격 요약이 바뀌지 않는다(예: 충족인 "중소기업자 또는 소상공인" OR 묶음 아래 소상공인 줄). 필요 정보와 8.2 입력 안내에서 뺀다.
     */
    static final String ANCESTOR_SETTLED_SQL = """
        EXISTS (WITH RECURSIVE anc(id) AS (
                    SELECT pr.parent_rule_id FROM v_be3_eligibility_rule pr WHERE pr.id=er.eligibility_rule_id AND pr.parent_rule_id IS NOT NULL
                    UNION SELECT ar.parent_rule_id FROM v_be3_eligibility_rule ar JOIN anc ON ar.id=anc.id WHERE ar.parent_rule_id IS NOT NULL)
                SELECT 1 FROM anc JOIN eligibility_results g ON g.analysis_id=er.analysis_id AND g.eligibility_rule_id=anc.id
                WHERE g.is_not_applicable OR g.judgment_status='SATISFIED')""";
    public List<RequiredCondition> requiredConditions(UUID company, Collection<String> filterCodes) {
        return jdbc.query("""
            WITH published AS (
                SELECT cr.opportunity_id,a.opportunity_revision_id,a.id analysis_id,a.eligibility_summary,
                    CASE WHEN latest.item_status IN ('QUEUED','PROCESSING') THEN latest.item_status END reanalysis
                FROM current_recommendations cr
                JOIN company_opportunity_analyses a ON a.id=cr.analysis_id AND a.data_basis=cr.data_basis
                    AND a.analysis_status='SUCCEEDED' AND a.publication_outcome='PUBLISHED' AND a.current_validity='CURRENT'
                    AND a.eligibility_summary IS DISTINCT FROM 'PARTICIPATION_RESTRICTED'
                LEFT JOIN LATERAL (
                    SELECT i.item_status FROM analysis_job_items i
                    WHERE i.company_id=cr.company_id AND i.opportunity_id=cr.opportunity_id AND i.data_basis=cr.data_basis
                    ORDER BY i.request_sequence DESC LIMIT 1
                ) latest ON true
                WHERE cr.company_id=:company AND cr.data_basis='COMPANY_SHARED' AND cr.publication_status='VISIBLE'
            )
            SELECT * FROM (
                SELECT p.*,er.eligibility_rule_id rule_id,NULL::text filter_code,NULL::text filter_reason
                FROM published p JOIN eligibility_results er ON er.analysis_id=p.analysis_id AND NOT er.is_not_applicable
                    AND er.judgment_status='COMPANY_INFO_REQUIRED' AND NOT"""+" "+ANCESTOR_SETTLED_SQL+"""

                UNION ALL
                SELECT p.*,NULL::uuid,f.rule_code,f.reason_text
                FROM published p JOIN analysis_filter_results f ON f.analysis_id=p.analysis_id
                    AND f.application_status='UNDETERMINED' AND f.rule_code IN (:codes)
            ) rows
            ORDER BY opportunity_id,filter_code NULLS FIRST,rule_id
            LIMIT :limit
            """,Map.of("company",company,"codes",filterCodes.isEmpty()?List.of(""):filterCodes,"limit",REQUIRED_CONDITION_LIMIT),
            (r,row)->new RequiredCondition(r.getObject("opportunity_id",UUID.class),r.getObject("opportunity_revision_id",UUID.class),
                r.getObject("analysis_id",UUID.class),r.getObject("rule_id",UUID.class),r.getString("filter_code"),
                r.getString("filter_reason"),r.getString("eligibility_summary"),r.getString("reanalysis")));
    }
    /**
     * 102 조건별 판정 한 줄. 11-14: 010 트리 정보(종류·부모·묶음 연산자)를 함께 읽는다. 묶음(LOGICAL) 판정도 102에 한 줄로 남으므로
     * 8.2·8.1은 이 값으로 잎 조건과 묶음을 나눈다. {@code ruleKind}가 null(규칙 행 없음)이면 잎 조건으로 본다.
     * @param logicalOperator 010 d_logical_operator(AND·OR·NOT·UNKNOWN). 잎 조건이면 null
     * @param exclusionReason 11-15: 자격 합성에서 뺄 수 있는 잎의 사유. 010 비교 칸이 없으면 {@code COMPARISON_MISSING},
     *                        필수가 아니면 {@code NOT_MANDATORY}, 그 밖에는 null. 공동수급 구성 조건(010 {@code ruleType}이 문자열
     *                        {@code CONSORTIUM_CONDITION}이고 비교 칸이 없거나 주제가 {@code OTHER}, BE2 포트·판정기와 같은 기준)이면
     *                        {@code CONSORTIUM_ONLY}가 먼저다
     * @param ancestorSettled 11-15: 조상 묶음 중 하나가 충족이거나 해당 없음이라 이 줄을 채워도 자격 요약이 바뀌지 않음({@link #ANCESTOR_SETTLED_SQL})
     */
    public record Condition(UUID resultId, UUID ruleId, boolean notApplicable, String status, String reason,
        String requiredJson, String companyJson, LocalDate referenceDate, String ruleKind, UUID parentRuleId, String logicalOperator,
        String exclusionReason, boolean ancestorSettled) {
        public Condition(UUID resultId, UUID ruleId, boolean notApplicable, String status, String reason,
            String requiredJson, String companyJson, LocalDate referenceDate, String ruleKind, UUID parentRuleId, String logicalOperator,
            String exclusionReason) {
            this(resultId,ruleId,notApplicable,status,reason,requiredJson,companyJson,referenceDate,ruleKind,parentRuleId,logicalOperator,
                exclusionReason,false);
        }
        public Condition(UUID resultId, UUID ruleId, boolean notApplicable, String status, String reason,
            String requiredJson, String companyJson, LocalDate referenceDate, String ruleKind, UUID parentRuleId, String logicalOperator) {
            this(resultId,ruleId,notApplicable,status,reason,requiredJson,companyJson,referenceDate,ruleKind,parentRuleId,logicalOperator,null);
        }
        public Condition(UUID resultId, UUID ruleId, boolean notApplicable, String status, String reason,
            String requiredJson, String companyJson, LocalDate referenceDate) {
            this(resultId,ruleId,notApplicable,status,reason,requiredJson,companyJson,referenceDate,"CONDITION",null,null);
        }
        public boolean group() { return "LOGICAL".equals(ruleKind); }
        /** 11-15: 비교 칸이 없거나 필수가 아니거나 공동수급 구성 조건이어서 자격 합성에서 뺀(해당 없음으로 저장한) 잎. 상세에는 원문 참고 조건으로 보인다. */
        public boolean referenceOnly() { return notApplicable && exclusionReason != null; }
    }
    public List<Condition> conditions(UUID analysis) {
        return jdbc.query("""
            SELECT er.id,er.eligibility_rule_id,er.is_not_applicable,er.judgment_status,er.reason_text,
                er.required_value_json::text,er.company_value_json::text,er.basis_date,
                r.rule_kind::text rule_kind,r.parent_rule_id,r.logical_operator::text logical_operator,
                CASE WHEN r.rule_kind<>'CONDITION' THEN NULL
                     WHEN jsonb_typeof(r.predicate_json->'ruleType')='string' AND r.predicate_json->>'ruleType'='CONSORTIUM_CONDITION'
                          AND (jsonb_typeof(r.predicate_json->'comparison') IS DISTINCT FROM 'object'
                               OR (jsonb_typeof(r.predicate_json->'comparison'->'subject')='string'
                                   AND r.predicate_json->'comparison'->>'subject'='OTHER')) THEN 'CONSORTIUM_ONLY'
                     WHEN jsonb_typeof(r.predicate_json->'comparison') IS DISTINCT FROM 'object' THEN 'COMPARISON_MISSING'
                     WHEN NOT r.is_mandatory THEN 'NOT_MANDATORY' END exclusion_reason,
                """+ANCESTOR_SETTLED_SQL+" ancestor_settled"+"""

            FROM eligibility_results er LEFT JOIN v_be3_eligibility_rule r ON r.id=er.eligibility_rule_id
            WHERE er.analysis_id=:analysis ORDER BY er.id
            """,Map.of("analysis",analysis),(r,row)->new Condition(r.getObject("id",UUID.class),r.getObject("eligibility_rule_id",UUID.class),
                r.getBoolean("is_not_applicable"),r.getString("judgment_status"),r.getString("reason_text"),
                r.getString("required_value_json"),r.getString("company_value_json"),r.getObject("basis_date",LocalDate.class),
                r.getString("rule_kind"),r.getObject("parent_rule_id",UUID.class),r.getString("logical_operator"),
                r.getString("exclusion_reason"),r.getBoolean("ancestor_settled")));
    }
    public Map<UUID,Set<UUID>> evidence(UUID analysis) {
        return evidenceFor(List.of(analysis)).getOrDefault(analysis,Map.of());
    }
    public Map<UUID,Map<UUID,Set<UUID>>> evidenceFor(Collection<UUID> analyses) {
        Map<UUID,Map<UUID,Set<UUID>>> result=new HashMap<>();
        if (analyses.isEmpty()) return result;
        jdbc.query("""
            SELECT analysis_id,COALESCE(eligibility_result_id,requirement_result_id,evaluation_preparation_result_id) result_id,
                company_profile_revision_evidence_id FROM analysis_evidence_links WHERE analysis_id IN (:analyses)
            """,Map.of("analyses",analyses),(org.springframework.jdbc.core.RowCallbackHandler) r->
                result.computeIfAbsent(r.getObject("analysis_id",UUID.class),key->new HashMap<>())
                    .computeIfAbsent(r.getObject("result_id",UUID.class),key->new HashSet<>())
                    .add(r.getObject("company_profile_revision_evidence_id",UUID.class)));
        return result;
    }
    /**
     * 분석이 고정한 채택 묶음(8.2에서 분석 당시의 항목 이름을 찾는 조회 키).
     * @param noticeVersionId 고정할 때 BE2가 준 공고 버전(신청 단위 분석이면 부모 버전일 수 있다)
     */
    public record FixedAdoption(UUID noticeVersionId, UUID bundleId, long pointerSeq, String contentHash) {}
    /** 채택 값을 남기지 않은 분석(입력 고정 이전 형식)이거나 값이 온전하지 않으면 empty. */
    public Optional<FixedAdoption> fixedAdoption(UUID analysis) {
        var rows=jdbc.query("""
            SELECT fixed_input_json->>'noticeVersionId' notice_version, fixed_input_json#>>'{adoption,bundleId}' bundle,
                fixed_input_json#>>'{adoption,pointerSeq}' pointer_seq, fixed_input_json#>>'{adoption,contentHash}' content_hash
            FROM company_opportunity_analyses WHERE id=:analysis
            """,Map.of("analysis",analysis),(r,row)->{
                try {
                    if(r.getString("notice_version")==null || r.getString("bundle")==null || r.getString("pointer_seq")==null
                        || r.getString("content_hash")==null) return null;
                    return new FixedAdoption(UUID.fromString(r.getString("notice_version")),UUID.fromString(r.getString("bundle")),
                        Long.parseLong(r.getString("pointer_seq")),r.getString("content_hash"));
                } catch(IllegalArgumentException ex) { return null; }
            });
        return rows.isEmpty()?Optional.empty():Optional.ofNullable(rows.getFirst());
    }
    /** @param comparable false면 정상 비교 불가(관련도 없음, {@code nonComparableReason}에 사유, V202611121600_03) */
    public record Task(UUID resultId, UUID requirementId, String relevance, String reason, boolean comparable, String nonComparableReason) {
        public Task(UUID resultId, UUID requirementId, String relevance, String reason) { this(resultId,requirementId,relevance,reason,true,null); }
    }
    public List<Task> tasks(UUID analysis) {
        return jdbc.query("SELECT id,requirement_id,relevance_status,reason_text,comparable,non_comparable_reason FROM requirement_results WHERE analysis_id=:analysis ORDER BY id",
            Map.of("analysis",analysis),(r,row)->new Task(r.getObject(1,UUID.class),r.getObject(2,UUID.class),r.getString(3),r.getString(4),
                r.getBoolean(5),r.getString(6)));
    }
    /** 분석별 평가 불가 항목(110 {@code reason_text = NOT_EVALUABLE}, FE 11-12 점수 옆 표시). */
    public Map<UUID,List<UUID>> notEvaluableCriteria(Collection<UUID> analyses) {
        Map<UUID,List<UUID>> result=new HashMap<>();
        if(analyses.isEmpty()) return result;
        jdbc.query("SELECT analysis_id,evaluation_criterion_id FROM evaluation_preparation_results WHERE analysis_id IN (:analyses) AND reason_text='NOT_EVALUABLE' ORDER BY analysis_id,evaluation_criterion_id",
            Map.of("analyses",analyses),(org.springframework.jdbc.core.RowCallbackHandler) r->
                result.computeIfAbsent(r.getObject(1,UUID.class),k->new ArrayList<>()).add(r.getObject(2,UUID.class)));
        return result;
    }
    public record Evaluation(UUID resultId, UUID criterionId, String status, String reason) {}
    public List<Evaluation> evaluations(UUID analysis) {
        return jdbc.query("SELECT id,evaluation_criterion_id,preparation_status,reason_text FROM evaluation_preparation_results WHERE analysis_id=:analysis ORDER BY id",
            Map.of("analysis",analysis),(r,row)->new Evaluation(r.getObject(1,UUID.class),r.getObject(2,UUID.class),r.getString(3),r.getString(4)));
    }
    private static java.time.Instant instant(Timestamp t) { return t==null?null:t.toInstant(); }
}

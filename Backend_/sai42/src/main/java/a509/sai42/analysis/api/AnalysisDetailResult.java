package a509.sai42.analysis.api;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import com.fasterxml.jackson.annotation.JsonInclude;
import a509.sai42.common.domain.DataBasis;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record AnalysisDetailResult(UUID noticeId, UUID analysisId, String jobStatus, String currentValidity,
    String reason, Boolean analysisRequestable, DataBasis dataBasis, Map<String,Object> recommendation,
    List<Map<String,Object>> reasons, List<EligibilityCondition> eligibilityConditions,
    List<Map<String,Object>> companyStrengths, List<Map<String,Object>> requiredActions,
    List<Map<String,Object>> taskMatches, List<Map<String,Object>> evaluationItems,
    List<Map<String,Object>> submissionItems, UUID noticeVersionId, Long companyProfileVersion,
    Long analysisVersion, Instant analyzedAt, Invalidation invalidation,
    /** 정정 공고 관측 신호(FE 11-08). 없으면 null로 내보낸다. */
    @JsonInclude(JsonInclude.Include.ALWAYS) PendingNoticeCorrection pendingNoticeCorrection,
    /** 11-14: 자격 조건 묶음(010 LOGICAL). 잎 조건은 {@link EligibilityCondition#parentRuleId()}로 여기에 붙는다. 결과가 없으면 null. */
    List<EligibilityGroup> eligibilityGroups) {
    public AnalysisDetailResult(UUID noticeId, UUID analysisId, String jobStatus, String currentValidity,
        String reason, Boolean analysisRequestable, DataBasis dataBasis, Map<String,Object> recommendation,
        List<Map<String,Object>> reasons, List<EligibilityCondition> eligibilityConditions,
        List<Map<String,Object>> companyStrengths, List<Map<String,Object>> requiredActions,
        List<Map<String,Object>> taskMatches, List<Map<String,Object>> evaluationItems,
        List<Map<String,Object>> submissionItems, UUID noticeVersionId, Long companyProfileVersion,
        Long analysisVersion, Instant analyzedAt, Invalidation invalidation, PendingNoticeCorrection pendingNoticeCorrection) {
        this(noticeId,analysisId,jobStatus,currentValidity,reason,analysisRequestable,dataBasis,recommendation,reasons,
            eligibilityConditions,companyStrengths,requiredActions,taskMatches,evaluationItems,submissionItems,noticeVersionId,
            companyProfileVersion,analysisVersion,analyzedAt,invalidation,pendingNoticeCorrection,null);
    }
    public AnalysisDetailResult(UUID noticeId, UUID analysisId, String jobStatus, String currentValidity,
        String reason, Boolean analysisRequestable, DataBasis dataBasis, Map<String,Object> recommendation,
        List<Map<String,Object>> reasons, List<EligibilityCondition> eligibilityConditions,
        List<Map<String,Object>> companyStrengths, List<Map<String,Object>> requiredActions,
        List<Map<String,Object>> taskMatches, List<Map<String,Object>> evaluationItems,
        List<Map<String,Object>> submissionItems, UUID noticeVersionId, Long companyProfileVersion,
        Long analysisVersion, Instant analyzedAt, Invalidation invalidation) {
        this(noticeId,analysisId,jobStatus,currentValidity,reason,analysisRequestable,dataBasis,recommendation,reasons,
            eligibilityConditions,companyStrengths,requiredActions,taskMatches,evaluationItems,submissionItems,noticeVersionId,
            companyProfileVersion,analysisVersion,analyzedAt,invalidation,null,null);
    }
    public AnalysisDetailResult withPendingNoticeCorrection(PendingNoticeCorrection signal) {
        return new AnalysisDetailResult(noticeId,analysisId,jobStatus,currentValidity,reason,analysisRequestable,dataBasis,recommendation,
            reasons,eligibilityConditions,companyStrengths,requiredActions,taskMatches,evaluationItems,submissionItems,noticeVersionId,
            companyProfileVersion,analysisVersion,analyzedAt,invalidation,signal,eligibilityGroups);
    }
    public AnalysisDetailResult withEligibilityGroups(List<EligibilityGroup> groups) {
        return new AnalysisDetailResult(noticeId,analysisId,jobStatus,currentValidity,reason,analysisRequestable,dataBasis,recommendation,
            reasons,eligibilityConditions,companyStrengths,requiredActions,taskMatches,evaluationItems,submissionItems,noticeVersionId,
            companyProfileVersion,analysisVersion,analyzedAt,invalidation,pendingNoticeCorrection,groups==null?null:List.copyOf(groups));
    }
    public record Invalidation(String reason, Instant invalidatedAt) {}
    /**
     * @param parentRuleId 11-14: 이 조건이 속한 묶음({@link EligibilityGroup#ruleId()}). 맨 위 조건이면 null
     * @param referenceOnly 11-15: 공고에 비교 정보가 없어 자격 판정에서 뺀 원문 참고 조건이면 true(상태는 SOURCE_REVIEW_REQUIRED로 보인다)
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record EligibilityCondition(UUID conditionId,String category,String requirement,Object requiredValue,
        Object companyValue,boolean notApplicable,String status,java.time.LocalDate referenceDate,
        String referenceDateType,String reason,Object noticeEvidence,List<Object> companyEvidence,Object suggestedAction,
        UUID parentRuleId,boolean referenceOnly) {
        public EligibilityCondition(UUID conditionId,String category,String requirement,Object requiredValue,
            Object companyValue,boolean notApplicable,String status,java.time.LocalDate referenceDate,
            String referenceDateType,String reason,Object noticeEvidence,List<Object> companyEvidence,Object suggestedAction) {
            this(conditionId,category,requirement,requiredValue,companyValue,notApplicable,status,referenceDate,referenceDateType,
                reason,noticeEvidence,companyEvidence,suggestedAction,null,false);
        }
    }
    /**
     * 11-14 자격 조건 묶음(010 LOGICAL 노드). 묶음 안에 묶음이 올 수 있고 맨 위 묶음은 {@code parentRuleId}가 null이다.
     * @param logicalOperator 010 d_logical_operator 그대로: AND(모두 충족)·OR(하나 이상)·NOT(제외 조건)·UNKNOWN(묶음 관계를 해석하지 못함).
     *                        UNKNOWN을 AND로 바꾸지 않는다(BE2 11-14)
     * @param status 묶음 판정(서버 재조합 결과). 해당 없음이면 null
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record EligibilityGroup(UUID ruleId, UUID parentRuleId, String logicalOperator, boolean notApplicable, String status) {}
}

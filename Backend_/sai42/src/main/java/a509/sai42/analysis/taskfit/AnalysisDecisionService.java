package a509.sai42.analysis.taskfit;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import a509.sai42.analysis.eligibility.EligibilityComposer;
import a509.sai42.analysis.eligibility.FilterResultJudge;
import a509.sai42.analysis.eligibility.JudgmentStatus;
import a509.sai42.analysis.rules.AnalysisRules;

/**
 * Pure composition boundary; a confirmed exclusion cannot be offset by a high task-fit score.
 * Flags follow sp_finalize_analysis: group-level flags are kept, and the representative SOURCE_REVIEW_REQUIRED flag
 * is evaluated after a 112 EXCLUDED override, so zero groups + EXCLUDED publishes needs_source_review=false.
 */
public final class AnalysisDecisionService {
    public record Decision(JudgmentStatus eligibility,TaskFitCalculator.Outcome taskFit,
                           RecommendationGroupResolver.Group group,boolean needsCompanyInput,boolean needsSourceReview,
                           BigDecimal confirmationRatio,String rulesVersion,String rulesChecksum) {}
    public Decision decide(EligibilityComposer.Outcome eligibility,List<FilterResultJudge.Status> filters,
                           List<TaskRelevance> tasks,AnalysisRules rules) {
        return decide(eligibility,filters,tasks,rules,false);
    }
    /**
     * 참가 제한 분석의 결정(11-11 확정): 과업 적합도를 실행하지 않는다. 자격·112 필터로 참가 제한이 확정된 경우에만 쓴다.
     * @throws IllegalStateException 참가 제한이 아닌데 부른 경우
     */
    public Decision decideWithoutTaskFit(EligibilityComposer.Outcome eligibility,List<FilterResultJudge.Status> filters,AnalysisRules rules) {
        Objects.requireNonNull(eligibility); filters=List.copyOf(filters); Objects.requireNonNull(rules);
        if(!participationRestricted(eligibility,filters)) throw new IllegalStateException("Task fit can be skipped only for a participation restriction");
        var fit=new TaskFitCalculator().notRunParticipationRestricted();
        var status=JudgmentStatus.PARTICIPATION_RESTRICTED;
        boolean sourceReview=eligibility.applicableGroupCount()==0?false:eligibility.needsSourceReview();
        return new Decision(status,fit,new RecommendationGroupResolver().resolve(status,fit.grade()),
            eligibility.needsCompanyInput(),sourceReview,eligibility.confirmationRatio(),rules.version(),rules.checksum());
    }
    /** 자격 요약이 참가 제한이거나 112 정형 제한에 EXCLUDED가 있으면 참가 제한이다({@link #decide}와 같은 덮어쓰기 규칙). */
    public static boolean participationRestricted(EligibilityComposer.Outcome eligibility,List<FilterResultJudge.Status> filters) {
        return filters.contains(FilterResultJudge.Status.EXCLUDED) || eligibility.summary()==JudgmentStatus.PARTICIPATION_RESTRICTED;
    }
    /** @param provenEmptyTasks BE2가 증명한 빈 과업이면 true. 과업 결과가 없어야 하고 적합도는 UNDETERMINED다. */
    public Decision decide(EligibilityComposer.Outcome eligibility,List<FilterResultJudge.Status> filters,
                           List<TaskRelevance> tasks,AnalysisRules rules,boolean provenEmptyTasks) {
        Objects.requireNonNull(eligibility); filters=List.copyOf(filters); Objects.requireNonNull(rules);
        if(provenEmptyTasks && !tasks.isEmpty()) throw new IllegalArgumentException("Proven empty task area cannot carry task results");
        var fit=provenEmptyTasks?new TaskFitCalculator().provenEmpty():new TaskFitCalculator().calculate(tasks,rules);
        if(fit.requiresPolicyDecision()) throw new IllegalStateException("Task selection/weight boundary needs an approved policy");
        var status=filters.contains(FilterResultJudge.Status.EXCLUDED)?JudgmentStatus.PARTICIPATION_RESTRICTED:eligibility.summary();
        boolean sourceReview=eligibility.applicableGroupCount()==0?status==JudgmentStatus.SOURCE_REVIEW_REQUIRED
            :eligibility.needsSourceReview();
        return new Decision(status,fit,new RecommendationGroupResolver().resolve(status,fit.grade()),
            eligibility.needsCompanyInput(),sourceReview,eligibility.confirmationRatio(),rules.version(),rules.checksum());
    }
}

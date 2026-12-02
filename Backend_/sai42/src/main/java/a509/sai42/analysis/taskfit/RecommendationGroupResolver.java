package a509.sai42.analysis.taskfit;
import java.util.Objects;
import a509.sai42.analysis.eligibility.JudgmentStatus;
import a509.sai42.analysis.taskfit.TaskFitCalculator.Grade;
public final class RecommendationGroupResolver {
    public enum Group { PRIORITY_REVIEW, FIT_REVIEW, CHECK_BEFORE_REVIEW, ENRICHMENT_REQUIRED,
                        EXCLUDED_ELIGIBILITY, EXCLUDED_TASK_FIT }
    public Group resolve(JudgmentStatus status,Grade grade) {
        Objects.requireNonNull(status); Objects.requireNonNull(grade);
        if(status==JudgmentStatus.PARTICIPATION_RESTRICTED) return Group.EXCLUDED_ELIGIBILITY;
        if(grade==Grade.LOW) return Group.EXCLUDED_TASK_FIT;
        if(grade==Grade.UNDETERMINED) return Group.ENRICHMENT_REQUIRED;
        if(status==JudgmentStatus.SATISFIED) return grade==Grade.HIGH?Group.PRIORITY_REVIEW:Group.FIT_REVIEW;
        return grade==Grade.HIGH?Group.CHECK_BEFORE_REVIEW:Group.ENRICHMENT_REQUIRED;
    }
}

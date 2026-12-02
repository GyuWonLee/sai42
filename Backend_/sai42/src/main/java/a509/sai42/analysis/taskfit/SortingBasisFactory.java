package a509.sai42.analysis.taskfit;
import java.math.*;
import java.time.Instant;
import java.util.*;
import a509.sai42.analysis.taskfit.RecommendationGroupResolver.Group;
public final class SortingBasisFactory {
    public Map<String,Object> create(Group group,TaskFitCalculator.Outcome fit,BigDecimal confirmationRatio,Instant deadline) {
        if(fit.requiresPolicyDecision()) throw new IllegalStateException("Unapproved input boundary cannot be published");
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("task_fit_score",fit.sortingScore());
        result.put("eligibility_confirmation_ratio",group==Group.PRIORITY_REVIEW || group==Group.FIT_REVIEW?null:rounded(confirmationRatio));
        result.put("effective_deadline_at",deadline==null?null:deadline.toString());
        return Collections.unmodifiableMap(result);
    }
    private BigDecimal rounded(BigDecimal value) {
        if(value==null) return null;
        if(value.signum()<0 || value.compareTo(BigDecimal.ONE)>0) throw new IllegalArgumentException();
        return value.setScale(4,RoundingMode.HALF_UP);
    }
}

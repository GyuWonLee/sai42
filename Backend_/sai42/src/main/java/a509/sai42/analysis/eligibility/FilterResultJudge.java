package a509.sai42.analysis.eligibility;
import java.util.*;
/** Facts must have been confirmed by the owning source; absence is not exclusion. */
public final class FilterResultJudge {
    public enum Status { PASSED, EXCLUDED, NOT_APPLICABLE, UNDETERMINED }
    public record Fact(String ruleCode, boolean applicable, Boolean restrictionConfirmed) {
        public Fact { if(ruleCode==null || !ruleCode.matches("[A-Z][A-Z0-9_]{1,63}")) throw new IllegalArgumentException(); }
    }
    public Status judge(Fact fact) {
        Objects.requireNonNull(fact);
        if(!fact.applicable()) return Status.NOT_APPLICABLE;
        if(fact.restrictionConfirmed()==null) return Status.UNDETERMINED;
        return fact.restrictionConfirmed()?Status.EXCLUDED:Status.PASSED;
    }
}

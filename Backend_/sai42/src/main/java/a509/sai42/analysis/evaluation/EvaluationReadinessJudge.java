package a509.sai42.analysis.evaluation;
import java.util.*;
/** Preparation only, not an estimated RFP evaluation score. */
public final class EvaluationReadinessJudge {
    public enum Status { READY, PREPARATION_REQUIRED, COMPANY_INFO_REQUIRED, SOURCE_REVIEW_REQUIRED, NOT_APPLICABLE, NOT_EVALUATED }
    public record Outcome(Status status,String reason,Set<UUID> supportingEvidenceIds,String notEvaluatedReason) {
        public Outcome {
            Objects.requireNonNull(status); supportingEvidenceIds=Set.copyOf(supportingEvidenceIds);
            if(reason==null || reason.isBlank() || (status==Status.NOT_EVALUATED)!=(notEvaluatedReason!=null)
                || notEvaluatedReason!=null && notEvaluatedReason.isBlank()) throw new IllegalArgumentException();
            if(status==Status.READY && supportingEvidenceIds.isEmpty()) throw new IllegalArgumentException("READY requires supporting evidence");
        }
    }
    public Outcome confirm(Outcome proposed,Set<UUID> usableEvidenceIds) {
        if(!usableEvidenceIds.containsAll(proposed.supportingEvidenceIds())) throw new IllegalArgumentException("Unavailable supporting evidence");
        return proposed;
    }
}

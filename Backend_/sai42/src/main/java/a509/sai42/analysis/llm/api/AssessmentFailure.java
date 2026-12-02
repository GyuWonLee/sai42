package a509.sai42.analysis.llm.api;
import java.util.Objects;
/**
 * Safe internal failure classification. Never carries provider error bodies, prompts, evidence text or model output;
 * those stay in the private artifact store. Truncation, refusal and malformed output are failures, never zero scores.
 */
public final class AssessmentFailure extends RuntimeException {
    public enum Kind { PROVIDER_UNAVAILABLE, TRANSPORT, TIMEOUT, RATE_LIMITED, PROVIDER_REJECTED, REFUSED, TRUNCATED, MALFORMED, VALIDATION, BUDGET, PLAN_NOT_READY }
    public enum Stage { EXTRACTION, EVIDENCE_SELECTION, CLASSIFICATION, PLAN, SCORING, TASK_MATCH }
    private final Kind kind; private final Stage stage;
    public AssessmentFailure(Stage stage,Kind kind,String safeMessage) { this(stage,kind,safeMessage,null); }
    public AssessmentFailure(Stage stage,Kind kind,String safeMessage,Throwable cause) {
        super(safeMessage,cause); this.kind=Objects.requireNonNull(kind); this.stage=Objects.requireNonNull(stage);
    }
    public Kind kind() { return kind; }
    public Stage stage() { return stage; }
}

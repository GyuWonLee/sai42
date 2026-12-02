package a509.sai42.analysis.llm.persistence;
import java.time.Instant;
import java.util.*;
import a509.sai42.analysis.llm.api.AssessmentFailure;
/**
 * Port for per-stage execution records (proposal; table number, DDL and retention are a separate design).
 * Records distinguish stage/attempt and the exact request hash so a retry can reuse a stored response safely.
 */
public interface AssessmentExecutionRepository {
    enum Status { STARTED, RECEIVED, VALIDATED, REVIEW_REQUIRED, REJECTED, FAILED, REUSED }
    record ExecutionRecord(UUID analysisId,AssessmentFailure.Stage stage,UUID requestId,String manifestChecksum,String requestSha256,
                           Status status,AssessmentFailure.Kind failureKind,String artifactRef,Instant recordedAt) {
        public ExecutionRecord { Objects.requireNonNull(analysisId); Objects.requireNonNull(stage); Objects.requireNonNull(requestId);
            Objects.requireNonNull(manifestChecksum); Objects.requireNonNull(status); Objects.requireNonNull(recordedAt); }
    }
    void record(ExecutionRecord record);
}

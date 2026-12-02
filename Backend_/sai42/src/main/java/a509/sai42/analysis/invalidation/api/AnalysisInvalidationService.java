package a509.sai42.analysis.invalidation.api;

public interface AnalysisInvalidationService {
    /** REQUIRED: call before locking/mutating the source; any failure rolls back the originating mutation. */
    AnalysisInvalidationResult invalidate(AnalysisInvalidationCommand command);
}

package a509.sai42.analysis.invalidation.api;
import java.util.UUID;
public record AnalysisInvalidationResult(UUID invalidationId, int invalidatedAnalysisCount) {}

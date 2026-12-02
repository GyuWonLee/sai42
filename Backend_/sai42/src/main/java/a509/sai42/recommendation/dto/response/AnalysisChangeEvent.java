package a509.sai42.recommendation.dto.response;

import java.time.Instant;
import java.util.UUID;
import com.fasterxml.jackson.annotation.JsonInclude;

/** Only the event-specific payload is omitted. Contractual nested nulls remain explicit. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AnalysisChangeEvent(String eventId, String eventType, Instant occurredAt,
    @JsonInclude(JsonInclude.Include.ALWAYS) String trigger, Versions versions,
    Publication publication, Invalidation invalidation, Failure failure) {
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Versions(UUID noticeVersionId, Long noticeVersionNo, Long companyProfileVersion) {}
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record PublishedAnalysis(UUID analysisId, Long analysisVersion, String recommendationGroup,
        String eligibilityStatus, String taskFit, Versions versions) {}
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Publication(String changeType, PublishedAnalysis before, PublishedAnalysis after) {}
    public record Invalidation(UUID analysisId, UUID invalidationId, String reason,
        Instant invalidatedAt, Instant sourceOccurredAt) {}
    public record Failure(UUID analysisJobId, UUID analysisJobItemId, FailureError error) {}
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record FailureError(String code, Boolean retryable) {}
}

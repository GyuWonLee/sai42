package a509.sai42.analysis.api;

import java.util.UUID;
import com.fasterxml.jackson.annotation.JsonInclude;

@JsonInclude(JsonInclude.Include.ALWAYS)
public record AnalysisSummaryResult(UUID noticeId, String jobStatus, String currentValidity,
    String recommendationGroup, String eligibilityStatus, String taskFit, String representativeReason) {}

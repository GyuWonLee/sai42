package a509.sai42.analysis.job.dto;

import java.util.UUID;
import a509.sai42.common.domain.DataBasis;

public record AnalysisJobStatusResponse(UUID analysisJobId, String jobStatus, String trigger,
    DataBasis dataBasis, int affectedNoticeCount, int completedNoticeCount, JobError error) {
    public record JobError(String code) {}
}

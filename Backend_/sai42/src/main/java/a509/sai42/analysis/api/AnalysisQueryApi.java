package a509.sai42.analysis.api;

import java.util.List;
import java.util.UUID;

/** Company/basis authorization is applied inside both methods. */
public interface AnalysisQueryApi {
    AnalysisDetailResult detail(UUID userId, UUID companyId, UUID noticeId);
    List<AnalysisSummaryResult> summaries(UUID userId, UUID companyId, List<UUID> noticeIds);
}

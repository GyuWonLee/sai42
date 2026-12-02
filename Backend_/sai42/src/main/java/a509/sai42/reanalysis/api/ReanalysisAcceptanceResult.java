package a509.sai42.reanalysis.api;

import java.util.UUID;
public record ReanalysisAcceptanceResult(UUID dispatchRequestId,UUID analysisJobId,String jobStatus,String disposition) {}

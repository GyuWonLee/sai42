package a509.sai42.reanalysis.model;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.reanalysis.api.ReanalysisRequestCommand.ChangedResource;
import a509.sai42.reanalysis.api.ReanalysisRequestCommand.SourceVersions;

/** Internal-only nullable dispatch/producer for ON_DEMAND_REQUESTED. No caller-supplied hash. */
public record ReanalysisAcceptanceInput(UUID dispatchRequestId,String producer,UUID companyId,DataBasis basis,
    String trigger,String changeType,ChangedResource changedResource,SourceVersions versions,
    Instant requestedAt,String requestPayloadJson,List<Target> targets) {
    public record Target(UUID itemId,UUID companyId,UUID opportunityId,Long targetNoticeVersionNo,Long targetProfileVersion) {}
}

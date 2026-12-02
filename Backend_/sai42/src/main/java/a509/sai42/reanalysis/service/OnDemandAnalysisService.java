package a509.sai42.reanalysis.service;

import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.reanalysis.api.ReanalysisRequestCommand.SourceVersions;
import a509.sai42.reanalysis.model.ReanalysisAcceptanceInput;

@Service
public class OnDemandAnalysisService {
    private final MembershipQueryService memberships; private final ReanalysisTargetResolver resolver;
    private final ReanalysisAcceptanceService acceptance; private final Clock clock;
    public OnDemandAnalysisService(MembershipQueryService memberships,ReanalysisTargetResolver resolver,
        ReanalysisAcceptanceService acceptance,Clock clock) {
        this.memberships=memberships;this.resolver=resolver;this.acceptance=acceptance;this.clock=clock;
    }
    public record Accepted(UUID analysisJobId,String jobStatus,DataBasis dataBasis) {}
    @Transactional
    public Accepted request(UUID user,UUID company,UUID notice) {
        memberships.requireConnectedMember(user,company);
        var target=resolver.onDemand(company,notice);
        var result=acceptance.accept(new ReanalysisAcceptanceInput(null,null,company,DataBasis.COMPANY_SHARED,
            "ON_DEMAND_REQUESTED",null,null,new SourceVersions(null,null,null),clock.instant(),null,List.of(target)));
        return new Accepted(result.analysisJobId(),result.jobStatus(),DataBasis.COMPANY_SHARED);
    }
}

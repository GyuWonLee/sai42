package a509.sai42.reanalysis;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.reanalysis.api.ReanalysisAcceptanceResult;
import a509.sai42.reanalysis.api.ReanalysisRequestCommand.SourceVersions;
import a509.sai42.reanalysis.model.ReanalysisAcceptanceInput;
import a509.sai42.reanalysis.repository.ReanalysisAcceptanceRepository;
import a509.sai42.reanalysis.service.*;

class ReanalysisAcceptanceServiceTest {
    ApplicationContextGateway contexts=mock(ApplicationContextGateway.class);
    ReanalysisAcceptanceRepository repository=mock(ReanalysisAcceptanceRepository.class);
    a509.sai42.company.api.MembershipQueryService memberships =
        mock(a509.sai42.company.api.MembershipQueryService.class);
    ReanalysisAcceptanceService service = new ReanalysisAcceptanceService(contexts, repository, memberships);

    @Test void companyLeavingAfterTargetSelectionPreventsNewAcceptance() {
        UUID company = UUID.randomUUID();
        var target = new ReanalysisAcceptanceInput.Target(UUID.randomUUID(), company, UUID.randomUUID(), 1L, 2L);
        var input = new ReanalysisAcceptanceInput(UUID.randomUUID(), "BE1", company, DataBasis.COMPANY_SHARED,
            "COMPANY_EVIDENCE_CONFIRMED", "ADDED", null, new SourceVersions(2L, null, null),
            Instant.now(), "{}", List.of(target));
        when(contexts.prepare()).thenReturn(new ApplicationContextGateway.Context("{}", "task-fit-v1"));
        when(repository.accept(eq(input), any(), any())).thenReturn(
            new ReanalysisAcceptanceResult(input.dispatchRequestId(), UUID.randomUUID(), "QUEUED", "CREATED"));
        when(memberships.findAnalysisTargetCompanyIds(DataBasis.COMPANY_SHARED)).thenReturn(List.of());

        assertEquals(a509.sai42.reanalysis.api.ReanalysisErrorCode.COMPANY_NOT_ELIGIBLE,
            assertThrows(BusinessException.class, () -> service.accept(input)).getErrorCode());

        when(memberships.findAnalysisTargetCompanyIds(DataBasis.COMPANY_SHARED)).thenReturn(List.of(company));
        assertEquals("CREATED", service.accept(input).disposition());
    }
    ReanalysisAcceptanceInput empty(DataBasis basis) {
        return new ReanalysisAcceptanceInput(UUID.randomUUID(),"BE1",UUID.randomUUID(),basis,"COMPANY_PROFILE_CHANGED",
            "MODIFIED",null,new SourceVersions(null,null,null),Instant.now(),"{}",List.of());
    }
    @Test void confirmedSharedZeroTargetReachesAcceptanceAndKeepsDuplicateIdentity() {
        var input = empty(DataBasis.COMPANY_SHARED);
        UUID jobId = UUID.randomUUID();
        when(contexts.prepare()).thenReturn(new ApplicationContextGateway.Context("{}", "task-fit-v1"));
        when(repository.accept(eq(input), any(), any())).thenReturn(
            new ReanalysisAcceptanceResult(input.dispatchRequestId(), jobId, "SUCCEEDED", "CREATED"),
            new ReanalysisAcceptanceResult(input.dispatchRequestId(), jobId, "SUCCEEDED", "DUPLICATE"));
        assertEquals("SUCCEEDED", service.accept(input).jobStatus());
        var duplicate = service.accept(input);
        assertEquals("DUPLICATE", duplicate.disposition());
        assertEquals(jobId, duplicate.analysisJobId());
        verifyNoInteractions(memberships);
    }
    @Test void confirmedPublicOnlyZeroTargetExceptionStillReachesAcceptance() {
        var input=empty(DataBasis.PUBLIC_ONLY);
        when(contexts.prepare()).thenReturn(new ApplicationContextGateway.Context("{}","task-fit-v1"));
        when(repository.accept(eq(input),any(),any())).thenReturn(new ReanalysisAcceptanceResult(input.dispatchRequestId(),UUID.randomUUID(),"SUCCEEDED","CREATED"));
        assertEquals("SUCCEEDED",service.accept(input).jobStatus());
    }
}

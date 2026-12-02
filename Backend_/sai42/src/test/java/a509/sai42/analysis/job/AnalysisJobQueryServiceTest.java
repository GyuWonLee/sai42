package a509.sai42.analysis.job;

import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import a509.sai42.company.api.*;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.exception.*;
import a509.sai42.analysis.job.dto.AnalysisJobStatusResponse;
import a509.sai42.analysis.job.repository.AnalysisJobQueryRepository;
import a509.sai42.analysis.job.service.AnalysisJobQueryService;

class AnalysisJobQueryServiceTest {
    final MembershipQueryService memberships = mock(MembershipQueryService.class);
    final AnalysisJobQueryRepository repository = mock(AnalysisJobQueryRepository.class);
    final AnalysisJobQueryService service = new AnalysisJobQueryService(memberships, repository);
    final UUID user = UUID.randomUUID(), company = UUID.randomUUID(), job = UUID.randomUUID();

    @Test void candidateReadsOnlyPublicBasis() {
        when(memberships.requirePublicViewer(user, company)).thenReturn(
            new PublicViewerAccess(user, company, CompanyRole.ADMIN_CANDIDATE, DataBasis.PUBLIC_ONLY));
        var result = new AnalysisJobStatusResponse(job, "PROCESSING", "NOTICE_CORRECTED",
            DataBasis.PUBLIC_ONLY, 10, 3, null);
        when(repository.find(company, job, DataBasis.PUBLIC_ONLY)).thenReturn(Optional.of(result));
        assertEquals(result, service.get(user, company, job));
        verify(repository).find(company, job, DataBasis.PUBLIC_ONLY);
    }
    @Test void deniedCompanyDoesNotRevealJobExistence() {
        when(memberships.requirePublicViewer(user, company)).thenThrow(
            new BusinessException(CommonErrorCode.COMPANY_ACCESS_DENIED));
        assertEquals(CommonErrorCode.RESOURCE_NOT_FOUND,
            assertThrows(BusinessException.class, () -> service.get(user, company, job)).getErrorCode());
        verifyNoInteractions(repository);
    }
    @Test void unauthenticatedIsNotDisguisedAsNotFound() {
        when(memberships.requireAuthenticated(user)).thenThrow(
            new BusinessException(CommonErrorCode.AUTHENTICATION_REQUIRED));
        assertEquals(CommonErrorCode.AUTHENTICATION_REQUIRED,
            assertThrows(BusinessException.class, () -> service.get(user, company, job)).getErrorCode());
        verifyNoInteractions(repository);
    }
    @Test void absentOrWrongBasisIsNotFound() {
        when(memberships.requirePublicViewer(user, company)).thenReturn(
            new PublicViewerAccess(user, company, CompanyRole.MEMBER, DataBasis.COMPANY_SHARED));
        when(repository.find(company, job, DataBasis.COMPANY_SHARED)).thenReturn(Optional.empty());
        assertEquals(CommonErrorCode.RESOURCE_NOT_FOUND,
            assertThrows(BusinessException.class, () -> service.get(user, company, job)).getErrorCode());
    }
}

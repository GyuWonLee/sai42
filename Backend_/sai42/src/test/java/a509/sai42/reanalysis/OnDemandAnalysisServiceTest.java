package a509.sai42.reanalysis;

import java.time.Clock;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import a509.sai42.company.api.*;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.exception.*;
import a509.sai42.reanalysis.api.*;
import a509.sai42.reanalysis.service.*;

class OnDemandAnalysisServiceTest {
    @Test void candidateDenialStopsBeforeNoticeOrAcceptance() {
        var memberships=mock(MembershipQueryService.class);var resolver=mock(ReanalysisTargetResolver.class);
        var acceptance=mock(ReanalysisAcceptanceService.class);UUID user=UUID.randomUUID(),company=UUID.randomUUID();
        doThrow(new BusinessException(CommonErrorCode.AFFILIATION_VERIFICATION_REQUIRED)).when(memberships).requireConnectedMember(user,company);
        var service=new OnDemandAnalysisService(memberships,resolver,acceptance,Clock.systemUTC());
        assertThrows(BusinessException.class,()->service.request(user,company,UUID.randomUUID()));
        verifyNoInteractions(resolver,acceptance);
    }
    @Test void processingResponseAndInternalNullDispatchArePreserved() {
        var memberships=mock(MembershipQueryService.class);var resolver=mock(ReanalysisTargetResolver.class);
        var acceptance=mock(ReanalysisAcceptanceService.class);UUID user=UUID.randomUUID(),company=UUID.randomUUID(),notice=UUID.randomUUID(),job=UUID.randomUUID();
        when(resolver.onDemand(company,notice)).thenReturn(new a509.sai42.reanalysis.model.ReanalysisAcceptanceInput.Target(UUID.randomUUID(),company,notice,1L,7L));
        when(acceptance.accept(any())).thenAnswer(invocation->{
            a509.sai42.reanalysis.model.ReanalysisAcceptanceInput input=invocation.getArgument(0);
            assertNull(input.dispatchRequestId()); assertNull(input.producer());assertNull(input.changeType());
            assertEquals(DataBasis.COMPANY_SHARED,input.basis());
            return new ReanalysisAcceptanceResult(null,job,"PROCESSING","DUPLICATE");
        });
        var response=new OnDemandAnalysisService(memberships,resolver,acceptance,Clock.systemUTC()).request(user,company,notice);
        assertEquals("PROCESSING",response.jobStatus());assertEquals(job,response.analysisJobId());
    }
    @Test void contextUsesDatabaseConstantsWithoutSessionSettings() {
        var jdbc=mock(JdbcTemplate.class);
        var gateway=new ApplicationContextGateway(new a509.sai42.analysis.rules.AnalysisRulesRegistry(new MockEnvironment()),jdbc);
        when(jdbc.queryForObject("SELECT fn_be3_normalize_application_context('{}'::jsonb)::text",String.class))
            .thenReturn("normalized-context");
        var context=gateway.prepare();
        assertEquals("normalized-context",context.normalizedJson());
        assertEquals("task-fit-v1",context.rulesVersion());
        verify(jdbc).queryForObject("SELECT fn_be3_normalize_application_context('{}'::jsonb)::text",String.class);
        verifyNoMoreInteractions(jdbc);
    }
    @Test void cancellationIsRejectedBeforeBuildingATarget() {
        var memberships=mock(MembershipQueryService.class);var profiles=mock(CompanyProfileQueryService.class);
        @SuppressWarnings("unchecked") ObjectProvider<ReanalysisNoticeSource> sources=mock(ObjectProvider.class);
        var source=mock(ReanalysisNoticeSource.class);when(sources.getIfAvailable()).thenReturn(source);
        UUID notice=UUID.randomUUID();when(source.notice(notice)).thenReturn(new ReanalysisNoticeSource.TargetNotice(notice,UUID.randomUUID(),1,"CANCELLED"));
        @SuppressWarnings("unchecked") ObjectProvider<ReanalysisInterestSource> interests=mock(ObjectProvider.class);
        var resolver=new ReanalysisTargetResolver(memberships,profiles,sources,interests);
        assertEquals(CommonErrorCode.STATE_CONFLICT,assertThrows(BusinessException.class,()->resolver.onDemand(UUID.randomUUID(),notice)).getErrorCode());
        verifyNoInteractions(profiles);
    }
}

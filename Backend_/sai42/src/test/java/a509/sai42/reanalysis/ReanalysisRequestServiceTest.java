package a509.sai42.reanalysis;

import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.outbox.ReanalysisRequest;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import a509.sai42.reanalysis.api.*;
import a509.sai42.reanalysis.api.ReanalysisRequestCommand.*;
import a509.sai42.reanalysis.repository.ReanalysisAcceptanceRepository;
import a509.sai42.reanalysis.service.*;

class ReanalysisRequestServiceTest {
    JsonMapper json=new JsonMapper();
    ReanalysisTargetResolver resolver=mock(ReanalysisTargetResolver.class);
    ReanalysisAcceptanceService acceptance=mock(ReanalysisAcceptanceService.class);
    ReanalysisAcceptanceRepository repository=mock(ReanalysisAcceptanceRepository.class);
    ReanalysisRequestServiceImpl service=new ReanalysisRequestServiceImpl(resolver,acceptance,repository,json);
    ReanalysisRequestCommand command(boolean mismatch) {
        UUID dispatch=UUID.randomUUID(),company=UUID.randomUUID(),resource=UUID.randomUUID();
        String raw=json.writeValueAsString(Map.of("dispatchRequestId",dispatch,"companyId",company,
            "dataBasis",mismatch?"PUBLIC_ONLY":"COMPANY_SHARED","trigger","COMPANY_PROFILE_CHANGED","changeType","ADDED",
            "changedResource",Map.of("type","COMPANY_PROFILE","id",resource,"version",1),
            "sourceVersions",Map.of("companyProfileVersion",1),"affectedNoticeIds",List.of(),"requestedAt","2026-10-27T01:00:00Z"));
        return new ReanalysisRequestCommand(dispatch,Producer.BE1,company,DataBasis.COMPANY_SHARED,Trigger.COMPANY_PROFILE_CHANGED,
            ChangeType.ADDED,new ChangedResource("COMPANY_PROFILE",resource,1L),new SourceVersions(1L,null,null),
            List.of(),Instant.parse("2026-10-27T01:00:00Z"),raw);
    }
    @Test void duplicateReturnsStoredResultWithoutDependingOnCurrentTargetsOrConfiguration() {
        var command=command(false);var result=new ReanalysisAcceptanceResult(command.dispatchRequestId(),UUID.randomUUID(),"PROCESSING","DUPLICATE");
        when(repository.replay(command)).thenReturn(Optional.of(result));
        assertEquals(result,service.request(command));verifyNoInteractions(resolver,acceptance);
    }
    @Test void commandAndOriginalPayloadMustAgreeBeforeAnyPersistence() {
        assertThrows(BusinessException.class,()->service.request(command(true)));
        verifyNoInteractions(repository,resolver,acceptance);
    }
    @Test void omittedAffectedIdsAreAcceptedButExplicitJsonNullIsNot() {
        var original=command(false); var tree=json.readTree(original.requestPayloadJson()).deepCopy();
        ((tools.jackson.databind.node.ObjectNode)tree).remove("affectedNoticeIds");
        var omitted=new ReanalysisRequestCommand(original.dispatchRequestId(),original.producer(),original.companyId(),
            original.dataBasis(),original.trigger(),original.changeType(),original.changedResource(),original.sourceVersions(),
            null,original.requestedAt(),json.writeValueAsString(tree));
        when(repository.replay(omitted)).thenReturn(Optional.of(new ReanalysisAcceptanceResult(omitted.dispatchRequestId(),UUID.randomUUID(),"QUEUED","DUPLICATE")));
        assertNotNull(service.request(omitted));
        ((tools.jackson.databind.node.ObjectNode)tree).putNull("affectedNoticeIds");
        var invalid=new ReanalysisRequestCommand(omitted.dispatchRequestId(),omitted.producer(),omitted.companyId(),omitted.dataBasis(),
            omitted.trigger(),omitted.changeType(),omitted.changedResource(),omitted.sourceVersions(),null,omitted.requestedAt(),json.writeValueAsString(tree));
        assertThrows(BusinessException.class,()->service.request(invalid));
        verify(repository,never()).replay(invalid);
    }

    @Test void readyIgnoresAnAdvancedPointerWithoutCreatingAJob() {
        var version=UUID.randomUUID();
        var unit=UUID.randomUUID();
        var parent=UUID.randomUUID();
        var transition=UUID.randomUUID();
        var bundle=new ReanalysisRequest.Bundle(UUID.randomUUID(),2);
        var ready=new ReanalysisRequest.Ready(transition,new ReanalysisRequest.Transition(transition,3,parent),bundle);
        var payload=new ReanalysisRequest(UUID.randomUUID(),null,"PUBLIC_ONLY","NOTICE_VERSION_READY","MODIFIED",
            new ReanalysisRequest.ChangedResource("NOTICE_VERSION",version.toString(),1L),
            new ReanalysisRequest.SourceVersions(null,version,1L),List.of(unit),Instant.EPOCH,ready);
        var command=new ReanalysisRequestCommand(payload.dispatchRequestId(),Producer.BE2,null,DataBasis.PUBLIC_ONLY,
            Trigger.NOTICE_VERSION_READY,ChangeType.MODIFIED,new ChangedResource("NOTICE_VERSION",version,1L),
            new SourceVersions(null,version,1L),List.of(unit),Instant.EPOCH,json.writeValueAsString(payload),ready);
        var notices=mock(ReanalysisNoticeSource.class);
        when(resolver.source()).thenReturn(notices);
        when(notices.notice(unit)).thenReturn(new ReanalysisNoticeSource.TargetNotice(unit,version,1L,"ACTIVE"));
        var readiness=mock(NoticeReadyStateSource.class);
        when(readiness.currentTransition(version)).thenReturn(Optional.of(
            new NoticeReadyStateSource.CurrentTransition(version,parent,"READY",transition,3)));
        var beans=new StaticListableBeanFactory(Map.of("readiness",readiness));
        var service=new ReanalysisRequestServiceImpl(resolver,acceptance,repository,json,beans.getBeanProvider(NoticeReadyStateSource.class));

        when(readiness.checkAdoption(version,2,bundle.bundleId())).thenReturn("POINTER_ADVANCED");
        assertEquals(new ReanalysisAcceptanceResult(payload.dispatchRequestId(),null,null,"STALE_IGNORED"),service.request(command));
        verifyNoInteractions(acceptance);
        when(readiness.checkAdoption(version,2,bundle.bundleId())).thenReturn("MISMATCH");
        assertThrows(BusinessException.class,()->service.request(command));
        verifyNoInteractions(acceptance);
        when(readiness.checkAdoption(version,2,bundle.bundleId())).thenReturn("MATCHES");
        when(resolver.resolve(command)).thenReturn(List.of());
        var accepted=new ReanalysisAcceptanceResult(payload.dispatchRequestId(),UUID.randomUUID(),"QUEUED","CREATED");
        when(acceptance.accept(any())).thenReturn(accepted);
        assertEquals(accepted,service.request(command));
    }
}

package a509.sai42.reanalysis.adapter;
import java.util.*;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import a509.sai42.reanalysis.api.*;
import a509.sai42.common.outbox.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class ReanalysisRequestGatewayAdapterTest {
    ReanalysisRequestService service=mock(ReanalysisRequestService.class);
    ReanalysisProducerSource producers=mock(ReanalysisProducerSource.class);
    ReanalysisRequestGatewayAdapter adapter=new ReanalysisRequestGatewayAdapter(service,producers);
    ReanalysisRequest request(List<UUID> affected) { return new ReanalysisRequest(UUID.randomUUID(),UUID.randomUUID(),"COMPANY_SHARED","COMPANY_PROFILE_CHANGED","MODIFIED",
        new ReanalysisRequest.ChangedResource("COMPANY_PROFILE",UUID.randomUUID().toString(),1L),new ReanalysisRequest.SourceVersions(1L,null,null),affected,Instant.now()); }
    @Test void rawPayloadAndOmittedVersusEmptyArrayArePreserved() {
        for(var ids:Arrays.asList(null,List.<UUID>of())) {
            var r=request(ids);when(producers.producer(r.dispatchRequestId())).thenReturn(ReanalysisRequestCommand.Producer.BE1);
            when(service.request(any())).thenReturn(new ReanalysisAcceptanceResult(r.dispatchRequestId(),UUID.randomUUID(),"QUEUED","CREATED"));
            String raw=" { \"exact\":true } ";adapter.submit(r,raw);
            var capture=ArgumentCaptor.forClass(ReanalysisRequestCommand.class);verify(service,atLeastOnce()).request(capture.capture());
            assertEquals(raw,capture.getValue().requestPayloadJson());assertEquals(ids,capture.getValue().affectedNoticeIds());
        }
    }
    @Test void nonCanonicalResourceIdIsRejectedBeforeAcceptance() {
        for(String id:List.of("1-1-1-1-1",UUID.randomUUID().toString().toUpperCase())) {
            var r=new ReanalysisRequest(UUID.randomUUID(),UUID.randomUUID(),"COMPANY_SHARED","COMPANY_PROFILE_CHANGED","MODIFIED",
                new ReanalysisRequest.ChangedResource("COMPANY_PROFILE",id,1L),new ReanalysisRequest.SourceVersions(1L,null,null),null,Instant.now());
            when(producers.producer(r.dispatchRequestId())).thenReturn(ReanalysisRequestCommand.Producer.BE1);
            assertThrows(IllegalArgumentException.class,()->adapter.submit(r,"{}"));
        }
        verifyNoInteractions(service);
    }
    /** BE1 공용 미준비 예외로 매핑: 공고·프로필 미확정(BE3)·분류 미준비(BE2)는 미준비, 자격 없음 등은 일반 실패. */
    @Test void notReadyAcceptanceBecomesTheSharedOutboxNotReadyException() {
        var r=request(null);when(producers.producer(r.dispatchRequestId())).thenReturn(ReanalysisRequestCommand.Producer.BE1);
        record Case(RuntimeException thrown, OutboxNotReadyException.Reason expected) {}
        for(var c:List.of(
            new Case(new ReanalysisNotReadyException(ReanalysisNotReadyException.Reason.PROFILE_NOT_FINALIZED,"profile behind"),OutboxNotReadyException.Reason.PROFILE_NOT_FINALIZED),
            new Case(new ReanalysisNotReadyException(ReanalysisNotReadyException.Reason.NOTICE_NOT_FINALIZED,"notice behind"),OutboxNotReadyException.Reason.NOTICE_NOT_FINALIZED),
            new Case(new a509.sai42.notice.outbox.NoticeReanalysisSource.ClassificationNotReadyException(
                a509.sai42.notice.classification.NoticeClassificationStatus.NOT_READY,2),OutboxNotReadyException.Reason.CLASSIFICATION_NOT_READY),
            new Case(new a509.sai42.notice.outbox.NoticeReanalysisSource.ClassificationNotReadyException(
                a509.sai42.notice.classification.NoticeClassificationStatus.UNKNOWN,1),OutboxNotReadyException.Reason.CLASSIFICATION_NOT_READY),
            new Case(new IllegalStateException("wrapped",new ReanalysisNotReadyException(ReanalysisNotReadyException.Reason.NOTICE_NOT_FINALIZED,"x")),
                OutboxNotReadyException.Reason.NOTICE_NOT_FINALIZED))) {
            doThrow(c.thrown()).when(service).request(any());
            var mapped=assertThrows(OutboxNotReadyException.class,()->adapter.submit(r,"{}"));
            assertEquals(c.expected(),mapped.reason());assertNotNull(mapped.getCause());
        }
        // 이미 공용 예외면 그대로, 자격 없음·일반 상태 충돌은 미준비가 아니다(시도 상한 뒤 FAILED)
        var shared=new OutboxNotReadyException(OutboxNotReadyException.Reason.CLASSIFICATION_NOT_READY,"be2");
        doThrow(shared).when(service).request(any());
        assertSame(shared,assertThrows(OutboxNotReadyException.class,()->adapter.submit(r,"{}")));
        for(var plain:List.<RuntimeException>of(new a509.sai42.common.exception.BusinessException(ReanalysisErrorCode.COMPANY_NOT_ELIGIBLE),
                new a509.sai42.common.exception.BusinessException(a509.sai42.common.exception.CommonErrorCode.STATE_CONFLICT))) {
            doThrow(plain).when(service).request(any());
            assertSame(plain,assertThrows(RuntimeException.class,()->adapter.submit(r,"{}")));
        }
    }
    @Test void producerIsNotGuessedFromTriggerAndFailureIsNotAcknowledged() {
        var r=request(null);when(producers.producer(r.dispatchRequestId())).thenReturn(ReanalysisRequestCommand.Producer.BE2);
        assertThrows(IllegalArgumentException.class,()->adapter.submit(r,"{}"));verifyNoInteractions(service);
        when(producers.producer(r.dispatchRequestId())).thenReturn(ReanalysisRequestCommand.Producer.BE1);
        when(service.request(any())).thenThrow(new IllegalStateException("unavailable"));
        assertThrows(IllegalStateException.class,()->adapter.submit(r,"{}"));
    }
}

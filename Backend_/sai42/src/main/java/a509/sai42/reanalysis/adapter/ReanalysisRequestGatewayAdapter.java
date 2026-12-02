package a509.sai42.reanalysis.adapter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.outbox.*;
import a509.sai42.reanalysis.api.*;
import java.util.*;

/**
 * 재분석 접수 Gateway. 기본 꺼짐이며 개방 순서 7단계에서 BE3 결정으로 켠다(서버 반영은 인프라).
 * 예전에 켜지 못한 이유였던 네 가지(접수 SQL, 담당 어댑터, 관심 분야 버전, 0건 정책)는 준비됐다:
 * 관심 분야가 없으면 대상 0건으로 정상 종료하고 {@code INTEREST_INDUSTRIES_CHANGED}로 다시 접수되며,
 * 공고·프로필·분류가 아직 준비되지 않은 요청은 실패가 아니라 QUEUED로 기다린다({@link #notReady}).
 */
@Component
@ConditionalOnProperty(name="sai42.analysis.reanalysis-gateway.enabled",havingValue="true")
public class ReanalysisRequestGatewayAdapter implements ReanalysisRequestGateway {
    private final ReanalysisRequestService service; private final ReanalysisProducerSource producers;
    public ReanalysisRequestGatewayAdapter(ReanalysisRequestService service,ReanalysisProducerSource producers) {
        this.service=service; this.producers=producers;
    }
    @Override
    @Transactional(propagation=Propagation.REQUIRES_NEW)
    public OutboxDelivery submit(ReanalysisRequest r,String originalJson) {
        Objects.requireNonNull(r); Objects.requireNonNull(originalJson);
        var resource=Objects.requireNonNull(r.changedResource()); var versions=Objects.requireNonNull(r.sourceVersions());
        var command=new ReanalysisRequestCommand(r.dispatchRequestId(),Objects.requireNonNull(producers.producer(r.dispatchRequestId())),
            r.companyId(),DataBasis.valueOf(r.dataBasis()),ReanalysisRequestCommand.Trigger.valueOf(r.trigger()),
            ReanalysisRequestCommand.ChangeType.valueOf(r.changeType()),
            new ReanalysisRequestCommand.ChangedResource(resource.type(),canonicalUuid(resource.id()),resource.version()),
            new ReanalysisRequestCommand.SourceVersions(versions.companyProfileVersion(),versions.noticeVersionId(),versions.noticeVersionNo()),
            r.affectedNoticeIds(),r.requestedAt(),originalJson,r.ready());
        ReanalysisAcceptanceResult result;
        try {
            result=service.request(command);
        } catch(RuntimeException ex) {
            var notReady=notReady(ex);
            if(notReady!=null) throw notReady;
            throw ex;
        }
        return new OutboxDelivery(result.analysisJobId(),result.disposition());
    }
    /**
     * BE3·BE2 미준비를 공용 미준비 예외로 바꾼다(BE1·BE2·BE3 11-09 합의, BE1). 공통 발송기는 이 예외면 시도 횟수를 세지 않고
     * QUEUED로 기다린다. 원래 예외는 cause로 남긴다. 미준비가 아니면 null(일반 실패: 시도 상한 뒤 FAILED, 예: COMPANY_NOT_ELIGIBLE).
     * <ul>
     *   <li>{@link ReanalysisNotReadyException}: 공고·프로필 미확정 → 같은 이름의 {@link OutboxNotReadyException.Reason}</li>
     *   <li>BE2 {@code ClassificationNotReadyException}(공고 분류 전·코드표 불일치) → {@code CLASSIFICATION_NOT_READY}.
     *       BE2가 공용 예외를 cause로 달면 그대로 쓴다(겹쳐도 무방).</li>
     * </ul>
     */
    static OutboxNotReadyException notReady(Throwable error) {
        for(Throwable cause=error;cause!=null;cause=cause.getCause()) {
            if(cause instanceof OutboxNotReadyException existing) return existing;
            if(cause instanceof ReanalysisNotReadyException be3)
                return new OutboxNotReadyException(OutboxNotReadyException.Reason.valueOf(be3.reason().name()),be3.detail(),be3);
            if(cause instanceof a509.sai42.notice.outbox.NoticeReanalysisSource.ClassificationNotReadyException be2)
                return new OutboxNotReadyException(OutboxNotReadyException.Reason.CLASSIFICATION_NOT_READY,
                    "notice classification "+be2.status().name(),be2);
        }
        return null;
    }
    /** UUID.fromString accepts non-canonical text such as "1-1-1-1-1"; the outbox id must be the canonical lower-case form. */
    private static UUID canonicalUuid(String value) {
        UUID id=UUID.fromString(Objects.requireNonNull(value));
        if(!id.toString().equals(value)) throw new IllegalArgumentException("Non-canonical changedResource.id");
        return id;
    }
}

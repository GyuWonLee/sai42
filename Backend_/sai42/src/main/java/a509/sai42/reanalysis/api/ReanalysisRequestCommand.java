package a509.sai42.reanalysis.api;

import java.time.Instant;
import java.util.*;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.outbox.ReanalysisRequest.Ready;

/** Trusted in-process API 10.1 command; producer comes from the invoking module, not an HTTP header. */
public record ReanalysisRequestCommand(UUID dispatchRequestId,Producer producer,UUID companyId,DataBasis dataBasis,
    Trigger trigger,ChangeType changeType,ChangedResource changedResource,SourceVersions sourceVersions,
    List<UUID> affectedNoticeIds,Instant requestedAt,String requestPayloadJson,Ready ready) {
    public ReanalysisRequestCommand(UUID dispatchRequestId,Producer producer,UUID companyId,DataBasis dataBasis,
        Trigger trigger,ChangeType changeType,ChangedResource changedResource,SourceVersions sourceVersions,
        List<UUID> affectedNoticeIds,Instant requestedAt,String requestPayloadJson) {
        this(dispatchRequestId,producer,companyId,dataBasis,trigger,changeType,changedResource,sourceVersions,
            affectedNoticeIds,requestedAt,requestPayloadJson,null);
    }
    public enum Producer { BE1,BE2 }
    public enum ChangeType { ADDED,MODIFIED,REMOVED }
    public enum Trigger {
        COMPANY_PROFILE_CHANGED,COMPANY_EVIDENCE_CONFIRMED,COMPANY_EVIDENCE_DELETED,
        COMPANY_INFO_RESPONSE_RECORDED,ADMIN_AUTHORITY_REVOKED,INTEREST_INDUSTRIES_CHANGED,
        NOTICE_VERSION_CREATED,NOTICE_CORRECTED,NOTICE_VERSION_READY,NOTICE_ANALYSIS_INPUT_CHANGED,
        /** 정정 DRAFT 관측 전용(작업 미생성, OBSERVED 응답). */
        NOTICE_CORRECTION_DRAFTED;

        public boolean requiresCurrentAdoption() {
            return this==NOTICE_VERSION_READY || this==NOTICE_ANALYSIS_INPUT_CHANGED;
        }
    }
    public record ChangedResource(String type,UUID id,Long version) {
        public ChangedResource {
            Objects.requireNonNull(type); Objects.requireNonNull(id);
            if(type.isBlank() || version!=null && version<=0) throw new IllegalArgumentException("Invalid changed resource");
        }
    }
    public record SourceVersions(Long companyProfileVersion,UUID noticeVersionId,Long noticeVersionNo) {
        public SourceVersions {
            if(companyProfileVersion!=null && companyProfileVersion<=0 || noticeVersionNo!=null && noticeVersionNo<=0)
                throw new IllegalArgumentException("Versions must be positive");
        }
    }
    public ReanalysisRequestCommand {
        Objects.requireNonNull(dispatchRequestId); Objects.requireNonNull(producer); Objects.requireNonNull(dataBasis);
        Objects.requireNonNull(trigger); Objects.requireNonNull(changeType); Objects.requireNonNull(changedResource);
        Objects.requireNonNull(sourceVersions); Objects.requireNonNull(requestedAt); Objects.requireNonNull(requestPayloadJson);
        // null represents an omitted property; explicit JSON null is rejected against the original envelope.
        affectedNoticeIds=affectedNoticeIds==null?null:List.copyOf(affectedNoticeIds);
        if (trigger == Trigger.COMPANY_EVIDENCE_CONFIRMED
            && (dataBasis != DataBasis.COMPANY_SHARED || changeType != ChangeType.ADDED
                || !"COMPANY_DOCUMENT".equals(changedResource.type()) || changedResource.version() == null
                || sourceVersions.companyProfileVersion() == null)) {
            throw new IllegalArgumentException("Invalid confirmed company evidence event");
        }
        boolean notice=trigger==Trigger.NOTICE_VERSION_CREATED || trigger==Trigger.NOTICE_CORRECTED || trigger.requiresCurrentAdoption()
            || trigger==Trigger.NOTICE_CORRECTION_DRAFTED;
        if(notice!=(producer==Producer.BE2) || !notice && companyId==null)
            throw new IllegalArgumentException("Producer/company scope does not match trigger");
        if((trigger==Trigger.NOTICE_VERSION_READY)!=(ready!=null))
            throw new IllegalArgumentException("READY payload does not match trigger");
        if(trigger.requiresCurrentAdoption() && (companyId!=null || changeType!=ChangeType.MODIFIED
            || !"NOTICE_VERSION".equals(changedResource.type())
            || !changedResource.id().equals(sourceVersions.noticeVersionId())
            || changedResource.version()==null || !changedResource.version().equals(sourceVersions.noticeVersionNo())
            || sourceVersions.companyProfileVersion()!=null || affectedNoticeIds==null || affectedNoticeIds.size()!=1))
            throw new IllegalArgumentException("Invalid adoption-scoped notice event");
        // 정정 DRAFT 관측: changedResource는 DRAFT 003(NOTICE_VERSION), affectedNoticeIds는 그 공고(002) 하나
        if(trigger==Trigger.NOTICE_CORRECTION_DRAFTED && (companyId!=null || changeType!=ChangeType.MODIFIED || ready!=null
            || !"NOTICE_VERSION".equals(changedResource.type())
            || !changedResource.id().equals(sourceVersions.noticeVersionId())
            || changedResource.version()==null || !changedResource.version().equals(sourceVersions.noticeVersionNo())
            || sourceVersions.companyProfileVersion()!=null || affectedNoticeIds==null || affectedNoticeIds.size()!=1))
            throw new IllegalArgumentException("Invalid correction-draft observation event");
    }
}

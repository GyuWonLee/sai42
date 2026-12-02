package a509.sai42.reanalysis.repository;

import java.sql.Timestamp;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.reanalysis.api.ReanalysisAcceptanceResult;
import a509.sai42.reanalysis.api.ReanalysisRequestCommand;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.reanalysis.model.ReanalysisAcceptanceInput;
import a509.sai42.reanalysis.service.ApplicationContextGateway.Context;
import a509.sai42.common.outbox.ReanalysisRequest.Bundle;

@Repository
public class ReanalysisAcceptanceRepository {
    private final JdbcTemplate jdbc; private final JsonMapper json;
    public ReanalysisAcceptanceRepository(JdbcTemplate jdbc,JsonMapper json) {this.jdbc=jdbc;this.json=json;}
    public ReanalysisAcceptanceResult accept(ReanalysisAcceptanceInput in,Context context,UUID jobId) {
        var resource=in.changedResource(); var versions=in.versions();
        return jdbc.queryForObject("""
            SELECT * FROM sp_accept_reanalysis_request(?::uuid,?::text,?::uuid,?::text,?::text,?::text,
                ?::text,?::uuid,?::bigint,?::bigint,?::bigint,?::jsonb,?::text,?::timestamptz,?::jsonb,?::uuid,?::jsonb)
            """,(r,row)->new ReanalysisAcceptanceResult(in.dispatchRequestId(),r.getObject("accepted_job_id",UUID.class),
                r.getString("accepted_job_status"),r.getString("accepted_disposition")),
            in.dispatchRequestId(),in.producer(),in.companyId(),in.basis().name(),in.trigger(),in.changeType(),
            resource==null?null:resource.type(),resource==null?null:resource.id(),resource==null?null:resource.version(),
            versions.companyProfileVersion(),versions.noticeVersionNo(),context.normalizedJson(),context.rulesVersion(),
            Timestamp.from(in.requestedAt()),in.requestPayloadJson(),jobId,json.writeValueAsString(in.targets()));
    }
    /** The adoption-change envelope carries the generation in 139, outside the JSON payload. */
    public Bundle adoptionChangedBundle(ReanalysisRequestCommand command) {
        return jdbc.query("""
            SELECT e.source_pointer_seq,h.adoption_bundle_id
            FROM notice_outbox_events e
            JOIN opportunity_revision r ON r.id=e.aggregate_id
            JOIN notice_adoption_pointer_history h ON h.opportunity_revision_id=r.parent_opportunity_revision_id
                AND h.pointer_seq=e.source_pointer_seq
            WHERE e.id=? AND e.producer='BE2' AND e.trigger_type='NOTICE_ANALYSIS_INPUT_CHANGED'
                AND e.aggregate_id=? AND e.opportunity_id=? AND e.data_basis=? AND e.payload_json=?::jsonb
            """,(r,row)->new Bundle(r.getObject("adoption_bundle_id",UUID.class),r.getLong("source_pointer_seq")),
            command.dispatchRequestId(),command.sourceVersions().noticeVersionId(),command.affectedNoticeIds().getFirst(),
            command.dataBasis().name(),command.requestPayloadJson()).stream().findFirst()
            .orElseThrow(()->new BusinessException(CommonErrorCode.STATE_CONFLICT));
    }
    public java.util.Optional<ReanalysisAcceptanceResult> replay(ReanalysisRequestCommand c) {
        return jdbc.query("""
            SELECT d.analysis_job_id,j.job_status,
                (d.producer=? AND d.company_id IS NOT DISTINCT FROM ?::uuid AND d.data_basis=?
                 AND d.trigger_type=? AND d.change_type=? AND d.source_profile_version IS NOT DISTINCT FROM ?::bigint
                 AND d.source_notice_version_no IS NOT DISTINCT FROM ?::bigint
                 -- 11-10 기업 이탈 정리로 비운 디스패치는 원래 본문의 SHA-256으로 재전달을 판별한다
                 AND (d.request_payload_json=?::jsonb OR d.request_payload_json=jsonb_build_object('contentPurgedPayloadSha256',
                      encode(sha256(convert_to(CAST(? AS jsonb)::text,'UTF8')),'hex')))) matches
            FROM analysis_job_dispatches d LEFT JOIN analysis_jobs j ON j.id=d.analysis_job_id WHERE d.dispatch_request_id=?
            """,(r,row)->{
                if(!r.getBoolean("matches")) throw new BusinessException(CommonErrorCode.STATE_CONFLICT);
                UUID job=r.getObject("analysis_job_id",UUID.class);
                // 정정 DRAFT 관측(작업 없음)은 재전달에도 같은 OBSERVED 응답을 준다
                if(job==null) return new ReanalysisAcceptanceResult(c.dispatchRequestId(),null,null,"OBSERVED");
                return new ReanalysisAcceptanceResult(c.dispatchRequestId(),job,r.getString("job_status"),"DUPLICATE");
            },c.producer().name(),c.companyId(),c.dataBasis().name(),c.trigger().name(),c.changeType().name(),
            c.sourceVersions().companyProfileVersion(),c.sourceVersions().noticeVersionNo(),c.requestPayloadJson(),c.requestPayloadJson(),c.dispatchRequestId())
            .stream().findFirst();
    }
}

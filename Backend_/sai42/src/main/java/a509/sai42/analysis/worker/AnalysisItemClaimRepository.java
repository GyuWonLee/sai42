package a509.sai42.analysis.worker;
import java.util.*;
import org.springframework.jdbc.core.namedparam.*;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.*;
import a509.sai42.common.domain.DataBasis;
/**
 * 111 항목 점유(세대 = attempt_count). 11-09부터 점유마다 claim_token·lease를 남기고 워커가 heartbeat로 연장한다.
 * 만료 점유의 재큐잉은 복구 실행자({@link AnalysisItemRecoveryRepository})만 하며, 유료 호출 불명 원장이 있으면 하지 않는다.
 */
@Repository
public class AnalysisItemClaimRepository {
    public static final int DEFAULT_LEASE_SECONDS=300;
    private final NamedParameterJdbcTemplate jdbc;
    public AnalysisItemClaimRepository(NamedParameterJdbcTemplate jdbc) { this.jdbc=jdbc; }
    public record Claim(UUID itemId,UUID jobId,UUID companyId,UUID noticeId,DataBasis basis,Long profileVersion,
                        Long noticeVersionNo,long requestSequence,int attempt,String contextJson,String rulesVersion,UUID claimToken) {
        /** 토큰 없는 점유(이전 형식·테스트 대역). heartbeat는 할 수 없다. */
        public Claim(UUID itemId,UUID jobId,UUID companyId,UUID noticeId,DataBasis basis,Long profileVersion,
                     Long noticeVersionNo,long requestSequence,int attempt,String contextJson,String rulesVersion) {
            this(itemId,jobId,companyId,noticeId,basis,profileVersion,noticeVersionNo,requestSequence,attempt,contextJson,rulesVersion,null);
        }
    }
    @Transactional(propagation=Propagation.MANDATORY)
    public List<Claim> claim(int limit) { return claim(limit,DEFAULT_LEASE_SECONDS); }
    @Transactional(propagation=Propagation.MANDATORY)
    public List<Claim> claim(int limit,int leaseSeconds) {
        if(limit<1 || limit>100) throw new IllegalArgumentException();
        if(leaseSeconds<30 || leaseSeconds>3600) throw new IllegalArgumentException("Item lease outside 30..3600 seconds");
        var jobs=jdbc.queryForList("""
            SELECT j.id FROM analysis_jobs j WHERE j.job_status IN ('QUEUED','PROCESSING') AND EXISTS (
              SELECT 1 FROM analysis_job_items i WHERE i.analysis_job_id=j.id AND i.item_status='QUEUED'
                AND (i.next_retry_at IS NULL OR i.next_retry_at<=CURRENT_TIMESTAMP))
            ORDER BY j.requested_at,j.id LIMIT :limit FOR UPDATE OF j SKIP LOCKED
            """,Map.of("limit",limit),UUID.class);
        List<Claim> result=new ArrayList<>();
        for(UUID job:jobs) {
            jdbc.update("UPDATE analysis_jobs SET job_status='PROCESSING',started_at=COALESCE(started_at,CURRENT_TIMESTAMP) WHERE id=:job AND job_status='QUEUED'",Map.of("job",job));
            result.addAll(jdbc.query("""
                WITH picked AS (
                  SELECT id FROM analysis_job_items WHERE analysis_job_id=:job AND item_status='QUEUED'
                    AND (next_retry_at IS NULL OR next_retry_at<=CURRENT_TIMESTAMP)
                  ORDER BY id LIMIT :remaining FOR UPDATE SKIP LOCKED
                ), claimed AS (
                  UPDATE analysis_job_items i SET item_status='PROCESSING',started_at=COALESCE(started_at,CURRENT_TIMESTAMP),
                    attempt_count=attempt_count+1,updated_at=CURRENT_TIMESTAMP,
                    claim_token=gen_random_uuid(),lease_expires_at=clock_timestamp()+make_interval(secs=>:lease)
                  FROM picked p WHERE i.id=p.id AND i.item_status='QUEUED' RETURNING i.*
                ) SELECT c.*,j.application_context_json::text context,j.rules_version
                  FROM claimed c JOIN analysis_jobs j ON j.id=c.analysis_job_id ORDER BY c.id
                """,Map.of("job",job,"remaining",limit-result.size(),"lease",leaseSeconds),(r,n)->new Claim(r.getObject("id",UUID.class),job,
                    r.getObject("company_id",UUID.class),r.getObject("opportunity_id",UUID.class),DataBasis.valueOf(r.getString("data_basis")),
                    r.getObject("target_profile_version",Long.class),r.getObject("target_notice_version_no",Long.class),r.getLong("request_sequence"),
                    r.getInt("attempt_count"),r.getString("context"),r.getString("rules_version"),r.getObject("claim_token",UUID.class))));
            if(result.size()==limit) break;
        }
        return List.copyOf(result);
    }
    /**
     * 같은 세대·토큰이고 lease가 아직 살아 있을 때만 연장한다(자동 커밋 또는 짧은 TX). 만료됐거나 재큐잉·재점유됐으면 false이며,
     * 호출자는 그 항목 처리를 멈춰야 한다. 토큰 없는 점유는 연장할 수 없다.
     */
    /**
     * 늦은 재저장 차단(11-10): 이 점유가 아직 같은 세대·토큰으로 처리 중이고 lease가 살아 있는지.
     * <ul>
     *   <li>{@code lock=true}: 결과 저장 TX 끝에서 부른다. 항목을 FOR SHARE로 잡아 커밋까지 재큐잉·취소를 막는다. 저장이 이미 101을
     *       잡은 뒤라 순서가 무효화(분석 → 작업 → 항목)와 같다.</li>
     *   <li>{@code lock=false}: 최종화 TX에서 최종화 함수보다 먼저 부른다. 최종화 함수는 공고·기업을 먼저 잠그므로 여기서 항목을 잠그지
     *       않는다(순서 역전 방지). 취소·재큐잉 상태는 항목 상태 가드가 최종화를 막는다.</li>
     * </ul>
     * 토큰 없는 점유(이전 형식·테스트 대역)는 소유를 증명할 수 없어 false다.
     */
    public boolean stillOwns(Claim claim,boolean lock) {
        if(claim.claimToken()==null) return false;
        return !jdbc.queryForList("""
            SELECT id FROM analysis_job_items
            WHERE id=:item AND item_status='PROCESSING' AND attempt_count=:attempt AND claim_token=:token
              AND lease_expires_at>clock_timestamp()
            """+(lock?" FOR SHARE":""),Map.of("item",claim.itemId(),"attempt",claim.attempt(),"token",claim.claimToken()),UUID.class).isEmpty();
    }
    public boolean extendLease(Claim claim,int leaseSeconds) {
        if(claim.claimToken()==null) return false;
        if(leaseSeconds<30 || leaseSeconds>3600) throw new IllegalArgumentException("Item lease outside 30..3600 seconds");
        return jdbc.update("""
            UPDATE analysis_job_items SET lease_expires_at=GREATEST(lease_expires_at,clock_timestamp()+make_interval(secs=>:lease))
            WHERE id=:item AND item_status='PROCESSING' AND attempt_count=:attempt AND claim_token=:token
              AND lease_expires_at>clock_timestamp()
            """,Map.of("item",claim.itemId(),"attempt",claim.attempt(),"token",claim.claimToken(),"lease",leaseSeconds))==1;
    }
}

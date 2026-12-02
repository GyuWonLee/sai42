package a509.sai42.analysis.worker;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import jakarta.annotation.PreDestroy;
/**
 * Opt-in only; missing pipeline is a startup error rather than consuming queued jobs.
 * 11-09: 항목마다 시작 전 lease를 연장하고(이미 만료·재큐잉됐으면 건너뜀), 처리 중에는 heartbeat로 연장한다.
 */
@Component
@ConditionalOnProperty(name="sai42.analysis-worker.enabled",havingValue="true")
public class AnalysisWorker {
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(AnalysisWorker.class);
    private final AnalysisExecutionPipeline pipeline; private final AnalysisItemClaimRepository claims;
    private final AnalysisExecutionService execution; private final TransactionTemplate tx; private final int batchSize;
    private final int leaseSeconds; private final Duration heartbeat;
    private final ScheduledExecutorService heartbeats=Executors.newSingleThreadScheduledExecutor(r->{
        var thread=new Thread(r,"analysis-item-heartbeat"); thread.setDaemon(true); return thread;
    });
    public AnalysisWorker(AnalysisExecutionPipeline pipeline,AnalysisItemClaimRepository claims,AnalysisExecutionService execution,
        PlatformTransactionManager manager,@Value("${sai42.analysis-worker.batch-size:10}") int batchSize) {
        this(pipeline,claims,execution,manager,batchSize,AnalysisItemClaimRepository.DEFAULT_LEASE_SECONDS,Duration.ofSeconds(60));
    }
    @org.springframework.beans.factory.annotation.Autowired
    public AnalysisWorker(AnalysisExecutionPipeline pipeline,AnalysisItemClaimRepository claims,AnalysisExecutionService execution,
        PlatformTransactionManager manager,@Value("${sai42.analysis-worker.batch-size:10}") int batchSize,
        @Value("${sai42.analysis-worker.lease-seconds:300}") int leaseSeconds,
        @Value("${sai42.analysis-worker.heartbeat-interval:PT60S}") Duration heartbeat) {
        if(batchSize<1 || batchSize>100) throw new IllegalArgumentException("Worker batch size outside 1..100");
        if(leaseSeconds<30 || leaseSeconds>3600 || heartbeat.isNegative() || heartbeat.isZero()
            || heartbeat.toSeconds()*2>leaseSeconds) throw new IllegalArgumentException("Heartbeat must be at most half of the item lease");
        this.pipeline=pipeline;this.claims=claims;this.execution=execution;this.tx=new TransactionTemplate(manager);this.batchSize=batchSize;
        this.leaseSeconds=leaseSeconds;this.heartbeat=heartbeat;
    }
    @Scheduled(fixedDelayString="${sai42.analysis-worker.poll-interval:PT5S}")
    public void poll() {
        pipeline.assertReady();
        var batch=tx.execute(status->claims.claim(batchSize,leaseSeconds));
        if(batch!=null) for(var claim:batch) {
            if(!claims.extendLease(claim,leaseSeconds)) {
                // 배치 대기 중 lease가 만료돼 복구 실행자가 되돌렸을 수 있다. 다른 세대가 처리하도록 손대지 않는다.
                log.warn("analysis_worker_lease_lost jobId={} itemId={} attempt={}",claim.jobId(),claim.itemId(),claim.attempt());
                continue;
            }
            var beat=heartbeats.scheduleAtFixedRate(()->{
                try { if(!claims.extendLease(claim,leaseSeconds)) log.warn("analysis_worker_heartbeat_lost itemId={}",claim.itemId()); }
                catch(RuntimeException ex) { log.warn("analysis_worker_heartbeat_failed itemId={}",claim.itemId()); }
            },heartbeat.toMillis(),heartbeat.toMillis(),TimeUnit.MILLISECONDS);
            try { execution.execute(claim); }
            catch(RuntimeException failure) {
                // One failing failure-handler must not strand every other item already claimed in this batch.
                // Do not log raw model output, SQL exception messages or source text.
                log.error("analysis_worker_failure_handler_failed jobId={} itemId={}",claim.jobId(),claim.itemId());
            } finally { beat.cancel(false); }
        }
    }
    @PreDestroy
    void stop() { heartbeats.shutdownNow(); }
}

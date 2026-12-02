package a509.sai42.analysis.worker;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.*;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.*;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;
import a509.sai42.analysis.result.AnalysisFinalizationRepository;
import a509.sai42.analysis.worker.AnalysisExecutionPipeline.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
@Testcontainers
class AnalysisWorkerDatabaseTest {
    @Container static final PostgreSQLContainer DB=new PostgreSQLContainer("postgres:16-alpine");
    JdbcTemplate jdbc;JdbcTransactionManager manager;TransactionTemplate tx;AnalysisItemClaimRepository claims;
    @BeforeEach void setup() {
        var ds=new DriverManagerDataSource(DB.getJdbcUrl(),DB.getUsername(),DB.getPassword());jdbc=new JdbcTemplate(ds);manager=new JdbcTransactionManager(ds);tx=new TransactionTemplate(manager);
        claims=new AnalysisItemClaimRepository(new NamedParameterJdbcTemplate(ds));
        jdbc.execute("DROP TABLE IF EXISTS analysis_job_items,analysis_jobs,audit");
        jdbc.execute("CREATE TABLE analysis_jobs(id uuid PRIMARY KEY,job_status text,requested_at timestamptz DEFAULT now(),started_at timestamptz,application_context_json jsonb DEFAULT '{}',rules_version text DEFAULT 'task-fit-v1')");
        jdbc.execute("CREATE TABLE analysis_job_items(id uuid PRIMARY KEY,analysis_job_id uuid,company_id uuid,opportunity_id uuid,data_basis text,item_status text,started_at timestamptz,attempt_count int DEFAULT 0,updated_at timestamptz,next_retry_at timestamptz,target_profile_version bigint,target_notice_version_no bigint,request_sequence bigint,claim_token uuid,lease_expires_at timestamptz)");
        jdbc.execute("CREATE OR REPLACE FUNCTION require_parent_processing() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.item_status='PROCESSING' AND NOT EXISTS (SELECT 1 FROM analysis_jobs WHERE id=NEW.analysis_job_id AND job_status='PROCESSING') THEN RAISE EXCEPTION 'parent first'; END IF; RETURN NEW; END $$");
        jdbc.execute("CREATE TRIGGER parent_first BEFORE UPDATE ON analysis_job_items FOR EACH ROW EXECUTE FUNCTION require_parent_processing()");
        jdbc.execute("CREATE TABLE audit(label text)");
    }
    AnalysisItemClaimRepository.Claim seed() {
        UUID job=UUID.randomUUID(),item=UUID.randomUUID(),company=UUID.randomUUID(),notice=UUID.randomUUID();
        jdbc.update("INSERT INTO analysis_jobs(id,job_status) VALUES(?,'QUEUED')",job);
        jdbc.update("INSERT INTO analysis_job_items(id,analysis_job_id,company_id,opportunity_id,data_basis,item_status,target_profile_version,target_notice_version_no,request_sequence) VALUES(?,?,?,?,'COMPANY_SHARED','QUEUED',1,1,1)",item,job,company,notice);
        return tx.execute(s->claims.claim(1)).getFirst();
    }
    private a509.sai42.company.api.MembershipQueryService eligibleMembership(AnalysisItemClaimRepository.Claim claim) {
        var memberships = mock(a509.sai42.company.api.MembershipQueryService.class);
        when(memberships.findAnalysisTargetCompanyIds(claim.basis())).thenReturn(List.of(claim.companyId()));
        return memberships;
    }
    @Test void parentIsProcessedFirstAndClaimIsNotRepeated() {
        var claim=seed();assertEquals(1,claim.attempt());
        assertEquals("PROCESSING",jdbc.queryForObject("SELECT job_status FROM analysis_jobs WHERE id=?",String.class,claim.jobId()));
        assertTrue(tx.execute(s->claims.claim(10)).isEmpty());
    }
    @Test void parallelClaimersNeverReceiveTheSameItem() throws Exception {
        for(int i=0;i<6;i++) { var first=seed();jdbc.update("UPDATE analysis_job_items SET item_status='QUEUED' WHERE id=?",first.itemId()); }
        List<AnalysisItemClaimRepository.Claim> found=new ArrayList<>();
        try(var pool=Executors.newFixedThreadPool(2)) {
            var a=pool.submit(()->tx.execute(s->claims.claim(3)));var b=pool.submit(()->tx.execute(s->claims.claim(3)));
            found.addAll(a.get(15,TimeUnit.SECONDS));found.addAll(b.get(15,TimeUnit.SECONDS));
        }
        found.addAll(tx.execute(s->claims.claim(10)));
        assertEquals(6,found.size());assertEquals(6,found.stream().map(AnalysisItemClaimRepository.Claim::itemId).distinct().count());
    }
    @Test void resultsCommitBeforeFinalizationAndModelRunsOutsideTransaction() {
        var claim=seed();var steps=mock(AnalysisExecutionPipeline.class);var finalizer=mock(AnalysisFinalizationRepository.class);
        var draft=new Draft(UUID.randomUUID(),"a".repeat(64),"real-model","real-prompt");
        when(steps.prepare(claim)).thenAnswer(i->{assertTrue(TransactionSynchronizationManager.isActualTransactionActive());jdbc.update("INSERT INTO audit VALUES('fixed')");return draft;});
        when(steps.infer(claim,draft)).thenAnswer(i->{assertFalse(TransactionSynchronizationManager.isActualTransactionActive());assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM audit",Integer.class));return new Inference("real-model","real-prompt","raw");});
        doAnswer(i->{assertTrue(TransactionSynchronizationManager.isActualTransactionActive());jdbc.update("INSERT INTO audit VALUES('results')");return null;}).when(steps).persist(eq(claim),eq(draft),any());
        when(finalizer.finalizeAnalysis(any(),any(),any(),any())).thenAnswer(i->{assertTrue(TransactionSynchronizationManager.isActualTransactionActive());assertEquals(2,jdbc.queryForObject("SELECT count(*) FROM audit",Integer.class));jdbc.update("INSERT INTO audit VALUES('published')");return AnalysisFinalizationRepository.Outcome.PUBLISHED;});
        new AnalysisExecutionService(steps, manager, finalizer, eligibleMembership(claim)).execute(claim);
        assertEquals(List.of("fixed","results","published"),jdbc.queryForList("SELECT label FROM audit",String.class));verify(steps,never()).failed(any(),any(),any());
    }
    @Test void resultFailureRollsBackOnlyThatPhaseAndNeverPublishes() {
        var claim=seed();var steps=mock(AnalysisExecutionPipeline.class);var finalizer=mock(AnalysisFinalizationRepository.class);
        var draft=new Draft(UUID.randomUUID(),"a".repeat(64),"m","p");
        when(steps.prepare(claim)).thenReturn(draft);when(steps.infer(claim,draft)).thenReturn(new Inference("m","p","raw"));
        doAnswer(i->{jdbc.update("INSERT INTO audit VALUES('must rollback')");throw new IllegalStateException("bad result");}).when(steps).persist(any(),any(),any());
        new AnalysisExecutionService(steps, manager, finalizer, eligibleMembership(claim)).execute(claim);
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM audit",Integer.class));
        verify(steps).failed(eq(claim),eq(Stage.SAVE_RESULTS),any());verifyNoInteractions(finalizer);
    }
    @Test void readinessFailureDoesNotClaimAndWorkerBatchLimitsAreValidated() {
        var steps=mock(AnalysisExecutionPipeline.class);var execution=mock(AnalysisExecutionService.class);var claimRepo=mock(AnalysisItemClaimRepository.class);
        doThrow(new IllegalStateException("not ready")).when(steps).assertReady();
        var worker=new AnalysisWorker(steps,claimRepo,execution,manager,10);
        assertThrows(IllegalStateException.class,worker::poll);verifyNoInteractions(claimRepo,execution);
        assertThrows(IllegalArgumentException.class,()->new AnalysisWorker(steps,claimRepo,execution,manager,101));
    }
    /** 늦은 재저장 차단(11-10): 같은 세대·토큰·살아 있는 lease일 때만 소유. 만료·재큐잉·새 세대·취소·위조·토큰 없음은 소유가 아니다. */
    @Test void onlyTheLiveSameGenerationClaimStillOwnsTheItem() {
        var claim=seed();
        assertEquals(Boolean.TRUE,tx.execute(st->claims.stillOwns(claim,true)));assertTrue(claims.stillOwns(claim,false));
        var forged=new AnalysisItemClaimRepository.Claim(claim.itemId(),claim.jobId(),claim.companyId(),claim.noticeId(),claim.basis(),
            claim.profileVersion(),claim.noticeVersionNo(),claim.requestSequence(),claim.attempt(),claim.contextJson(),claim.rulesVersion(),UUID.randomUUID());
        assertFalse(claims.stillOwns(forged,false));
        var tokenless=new AnalysisItemClaimRepository.Claim(claim.itemId(),claim.jobId(),claim.companyId(),claim.noticeId(),claim.basis(),
            claim.profileVersion(),claim.noticeVersionNo(),claim.requestSequence(),claim.attempt(),claim.contextJson(),claim.rulesVersion());
        assertFalse(claims.stillOwns(tokenless,false));
        jdbc.update("UPDATE analysis_job_items SET lease_expires_at=now()-interval '1 second' WHERE id=?",claim.itemId());
        assertFalse(claims.stillOwns(claim,false),"만료");
        // 재큐잉 뒤 새 세대가 다시 점유
        jdbc.update("UPDATE analysis_job_items SET item_status='QUEUED',claim_token=NULL,lease_expires_at=NULL WHERE id=?",claim.itemId());
        assertFalse(claims.stillOwns(claim,false),"재큐잉");
        var next=tx.execute(st->claims.claim(1)).getFirst();
        assertEquals(claim.itemId(),next.itemId());
        assertFalse(claims.stillOwns(claim,false),"새 세대");assertTrue(claims.stillOwns(next,false));
        jdbc.update("UPDATE analysis_job_items SET item_status='CANCELLED' WHERE id=?",claim.itemId());
        assertFalse(claims.stillOwns(next,false),"취소");
    }
    /** 유료 추론 동안 점유를 잃은 옛 세대는 결과를 저장하지 않고(저장 TX 롤백) 최종화도 하지 않는다. */
    @Test void aLateResultFromALostClaimIsNotSavedNorFinalized() {
        var claim=seed();var steps=mock(AnalysisExecutionPipeline.class);var finalizer=mock(AnalysisFinalizationRepository.class);
        var draft=new Draft(UUID.randomUUID(),"a".repeat(64),"m","p");
        when(steps.prepare(claim)).thenReturn(draft);
        when(steps.infer(claim,draft)).thenAnswer(i->{
            // 추론 중 lease가 만료돼 재큐잉되고 새 세대가 점유했다
            jdbc.update("UPDATE analysis_job_items SET item_status='QUEUED',claim_token=NULL,lease_expires_at=NULL WHERE id=?",claim.itemId());
            tx.execute(st->claims.claim(1));
            return new Inference("m","p","raw");
        });
        doAnswer(i->{jdbc.update("INSERT INTO audit VALUES('late results')");return null;}).when(steps).persist(any(),any(),any());
        new AnalysisExecutionService(steps, manager, finalizer, eligibleMembership(claim), claims).execute(claim);
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM audit",Integer.class),"늦은 결과는 롤백");
        verify(steps).failed(eq(claim),eq(Stage.SAVE_RESULTS),argThat(e->e.getMessage().startsWith("CLAIM_LOST")));
        verifyNoInteractions(finalizer);
        // 이미 저장된 결과의 최종화 재시도도 점유를 잃었으면 하지 않는다
        assertThrows(IllegalStateException.class,()->new AnalysisExecutionService(steps, manager, finalizer, eligibleMembership(claim), claims)
            .finalizeStored(claim,draft));
        verifyNoInteractions(finalizer);
    }
    /** 11-09 lease: 점유마다 토큰·만료를 남기고, 같은 토큰·살아 있는 lease만 연장된다. */
    @Test void claimCarriesTokenAndLeaseAndOnlyALiveSameTokenLeaseExtends() {
        var claim=seed();assertNotNull(claim.claimToken());
        assertTrue(jdbc.queryForObject("SELECT lease_expires_at>now()+interval '200 seconds' FROM analysis_job_items WHERE id=?",Boolean.class,claim.itemId()));
        assertTrue(claims.extendLease(claim,300));
        var forged=new AnalysisItemClaimRepository.Claim(claim.itemId(),claim.jobId(),claim.companyId(),claim.noticeId(),claim.basis(),
            claim.profileVersion(),claim.noticeVersionNo(),claim.requestSequence(),claim.attempt(),claim.contextJson(),claim.rulesVersion(),UUID.randomUUID());
        assertFalse(claims.extendLease(forged,300));
        var tokenless=new AnalysisItemClaimRepository.Claim(claim.itemId(),claim.jobId(),claim.companyId(),claim.noticeId(),claim.basis(),
            claim.profileVersion(),claim.noticeVersionNo(),claim.requestSequence(),claim.attempt(),claim.contextJson(),claim.rulesVersion());
        assertFalse(claims.extendLease(tokenless,300));
        jdbc.update("UPDATE analysis_job_items SET lease_expires_at=now()-interval '1 second' WHERE id=?",claim.itemId());
        assertFalse(claims.extendLease(claim,300),"만료된 lease는 연장하지 않는다");
    }
    @Test void workerSkipsAnItemWhoseLeaseWasLostWhileWaitingInTheBatch() {
        var steps=mock(AnalysisExecutionPipeline.class);var execution=mock(AnalysisExecutionService.class);var claimRepo=mock(AnalysisItemClaimRepository.class);
        var lost=new AnalysisItemClaimRepository.Claim(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),
            a509.sai42.common.domain.DataBasis.COMPANY_SHARED,1L,1L,1,1,"{}","task-fit-v1",UUID.randomUUID());
        var live=new AnalysisItemClaimRepository.Claim(UUID.randomUUID(),lost.jobId(),UUID.randomUUID(),UUID.randomUUID(),
            a509.sai42.common.domain.DataBasis.COMPANY_SHARED,1L,1L,1,1,"{}","task-fit-v1",UUID.randomUUID());
        when(claimRepo.claim(10,300)).thenReturn(List.of(lost,live));
        when(claimRepo.extendLease(lost,300)).thenReturn(false);when(claimRepo.extendLease(live,300)).thenReturn(true);
        new AnalysisWorker(steps,claimRepo,execution,manager,10).poll();
        verify(execution,never()).execute(lost);verify(execution).execute(live);
        assertThrows(IllegalArgumentException.class,()->new AnalysisWorker(steps,claimRepo,execution,manager,10,300,java.time.Duration.ofSeconds(200)));
    }
}

package a509.sai42.reanalysis;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.reanalysis.api.ReanalysisRequestCommand.*;
import a509.sai42.reanalysis.model.ReanalysisAcceptanceInput;
import a509.sai42.reanalysis.model.ReanalysisAcceptanceInput.Target;
import a509.sai42.reanalysis.repository.ReanalysisAcceptanceRepository;
import a509.sai42.reanalysis.service.ApplicationContextGateway;

@Testcontainers
class ReanalysisAcceptanceRepositoryTest {
    @Container static final PostgreSQLContainer DB=new PostgreSQLContainer("postgres:16-alpine");
    JdbcTemplate jdbc; TransactionTemplate tx; ApplicationContextGateway contexts; ReanalysisAcceptanceRepository repository;
    UUID company=UUID.randomUUID(),notice=UUID.randomUUID();
    @BeforeEach void setup() throws Exception {
        var ds=new DriverManagerDataSource(DB.getJdbcUrl(),DB.getUsername(),DB.getPassword());
        jdbc=new JdbcTemplate(ds); tx=new TransactionTemplate(new JdbcTransactionManager(ds));
        jdbc.execute("DROP SCHEMA public CASCADE"); jdbc.execute("CREATE SCHEMA public");
        try(var c=ds.getConnection()) {ScriptUtils.executeSqlScript(c,new ClassPathResource("db/testmigration/be3-acceptance/api_acceptance_fixture.sql"));}
        jdbc.execute(resource("db/testmigration/be3-acceptance/00_create_be3_context_functions.sql"));
        String integrity=resource("db/testmigration/be3-acceptance/05_create_be3_integrity_functions.sql");
        jdbc.execute(function(integrity,"fn_lock_company_opportunity_basis"));
        jdbc.execute(function(integrity,"fn_be3_has_active_admin_candidate"));
        jdbc.execute(function(resource("db/testmigration/be3-acceptance/07_create_be3_publication_workflows.sql"),"fn_be3_lock_revision_chain"));
        jdbc.execute(resource("db/testmigration/be3-acceptance/09_create_be3_reanalysis_acceptance.sql"));
        jdbc.update("INSERT INTO companies VALUES(?)",company);
        jdbc.update("INSERT INTO opportunity VALUES(?,'ACTIVE')",notice);
        jdbc.update("INSERT INTO opportunity_revision VALUES(?,?,1,NULL)",UUID.randomUUID(),notice);
        jdbc.update("INSERT INTO company_profile_revisions VALUES(?,?,1,'COMPANY_SHARED')",UUID.randomUUID(),company);
        // Context constants are supplied only by the database; Java selects a registered rules version.
        var env=new MockEnvironment().withProperty("be3.analysis.rules-version","task-fit-v1");
        contexts=new ApplicationContextGateway(new a509.sai42.analysis.rules.AnalysisRulesRegistry(env),jdbc); repository=new ReanalysisAcceptanceRepository(jdbc,new JsonMapper());
    }
    private static String resource(String name) throws Exception {
        return new ClassPathResource(name).getContentAsString(StandardCharsets.UTF_8);
    }
    private static String function(String source,String name) {
        int start=source.indexOf("CREATE FUNCTION "+name+"(");
        return source.substring(start,source.indexOf("$$;",start)+3);
    }
    private ReanalysisAcceptanceInput input(UUID dispatch,String change,Long sourceProfile) {
        return new ReanalysisAcceptanceInput(dispatch,dispatch==null?null:"BE1",company,DataBasis.COMPANY_SHARED,
            dispatch==null?"ON_DEMAND_REQUESTED":"COMPANY_PROFILE_CHANGED",change,null,
            new SourceVersions(sourceProfile,null,null),Instant.parse("2026-10-27T01:00:00Z"),
            dispatch==null?null:"{\"dispatch\":\""+dispatch+"\"}",
            List.of(new Target(UUID.randomUUID(),company,notice,1L,1L)));
    }
    private a509.sai42.reanalysis.api.ReanalysisAcceptanceResult accept(ReanalysisAcceptanceInput in) {
        return tx.execute(status->repository.accept(in,contexts.prepare(),UUID.randomUUID()));
    }
    @Test void acceptanceHoldsCompanyForUpdateUntilCallerTransactionEnds() {
        tx.executeWithoutResult(status->{
            repository.accept(input(null,null,null),contexts.prepare(),UUID.randomUUID());
            try(var competing=DriverManager.getConnection(DB.getJdbcUrl(),DB.getUsername(),DB.getPassword());
                var statement=competing.createStatement()) {
                statement.execute("SET lock_timeout='150ms'");
                // FOR SHARE conflicts with FOR UPDATE, but would have succeeded under the old FOR SHARE lock.
                var failure=assertThrows(SQLException.class,()->statement.executeQuery(
                    "SELECT id FROM companies WHERE id='"+company+"' FOR SHARE"));
                assertEquals("55P03",failure.getSQLState());
            } catch(SQLException failure) { throw new AssertionError(failure); }
        });
    }
    @Test void databaseNormalizesAndHashesAndRejectsNullUnknownAndDifferentConstants() {
        tx.executeWithoutResult(status->{
            var context=contexts.prepare();
            String expected="{\"schema_version\": 1, \"application_role\": \"PARTICIPATING_COMPANY\", \"application_scope\": \"SINGLE\"}";
            assertEquals(expected,context.normalizedJson());
            // Fixed hash vector of the normalized jsonb text (ERD 5장 fn_be3_application_context_hash).
            assertEquals("503e1d160352d837eec8081f1ba38d3329507a48f5b78f0887e94bd341d05023",
                jdbc.queryForObject("SELECT fn_be3_application_context_hash('{}'::jsonb)",String.class));
            assertEquals("503e1d160352d837eec8081f1ba38d3329507a48f5b78f0887e94bd341d05023",
                jdbc.queryForObject("SELECT encode(sha256(convert_to(?,'UTF8')),'hex')",String.class,context.normalizedJson()));
        });
        for(String invalid:List.of("[]","null","{\"schema_version\":1.0}","{\"schema_version\":null}",
            "{\"application_role\":\"OTHER\"}","{\"extra\":1}")) {
            assertThrows(org.springframework.dao.DataAccessException.class,()->tx.execute(status->{
                contexts.prepare(); return jdbc.queryForObject("SELECT fn_be3_normalize_application_context(?::jsonb)::text",String.class,invalid);
            }));
        }
        var result=accept(input(null,null,null));
        assertEquals(jdbc.queryForObject("SELECT encode(sha256(convert_to(application_context_json::text,'UTF8')),'hex') FROM analysis_jobs WHERE id=?",String.class,result.analysisJobId()),
            jdbc.queryForObject("SELECT application_context_hash FROM analysis_jobs WHERE id=?",String.class,result.analysisJobId()));
    }
    @Test void duplicateAndProcessingReuseKeepActualJobState() {
        var in=input(UUID.randomUUID(),"ADDED",1L); var first=accept(in);
        assertEquals("CREATED",first.disposition());
        assertEquals("DUPLICATE",accept(in).disposition());
        jdbc.update("UPDATE analysis_jobs SET job_status='PROCESSING' WHERE id=?",first.analysisJobId());
        jdbc.update("UPDATE analysis_job_items SET item_status='PROCESSING' WHERE analysis_job_id=?",first.analysisJobId());
        var reused=accept(input(null,null,null));
        assertEquals(first.analysisJobId(),reused.analysisJobId()); assertEquals("PROCESSING",reused.jobStatus());
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM analysis_jobs",Integer.class));
    }
    @Test void dispatchPayloadUsesJsonbEqualityAndDifferentBodyRollsBack() {
        var in=input(UUID.randomUUID(),"ADDED",1L);accept(in);
        var equivalent=new ReanalysisAcceptanceInput(in.dispatchRequestId(),in.producer(),in.companyId(),in.basis(),in.trigger(),
            in.changeType(),in.changedResource(),in.versions(),in.requestedAt(),"{ \"dispatch\" : \""+in.dispatchRequestId()+"\" }",in.targets());
        assertEquals("DUPLICATE",accept(equivalent).disposition());
        var different=new ReanalysisAcceptanceInput(in.dispatchRequestId(),in.producer(),in.companyId(),in.basis(),in.trigger(),
            in.changeType(),in.changedResource(),in.versions(),in.requestedAt(),"{\"other\":true}",in.targets());
        assertThrows(org.springframework.dao.DataAccessException.class,()->accept(different));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM analysis_jobs",Integer.class));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM analysis_job_dispatches",Integer.class));
    }
    @Test void mergingStaleOrderingAndZeroTargetPublicOnly() {
        var first=accept(input(UUID.randomUUID(),"ADDED",null));
        assertEquals("MERGED",accept(input(UUID.randomUUID(),"ADDED",null)).disposition());
        assertEquals("STALE_IGNORED",accept(input(UUID.randomUUID(),"MODIFIED",1L)).disposition());
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM analysis_job_items",Integer.class));
        var empty=new ReanalysisAcceptanceInput(UUID.randomUUID(),"BE1",company,DataBasis.PUBLIC_ONLY,"COMPANY_PROFILE_CHANGED",
            "ADDED",null,new SourceVersions(null,null,null),Instant.now(),"{}",List.of());
        assertEquals("SUCCEEDED",accept(empty).jobStatus());
        assertEquals("QUEUED",first.jobStatus());
    }
    @Test void emptySharedRequestIsNotFalselyReportedAsSuccessful() {
        var empty=new ReanalysisAcceptanceInput(UUID.randomUUID(),"BE1",company,DataBasis.COMPANY_SHARED,"COMPANY_PROFILE_CHANGED",
            "ADDED",null,new SourceVersions(null,null,null),Instant.now(),"{}",List.of());
        assertEquals("QUEUED",accept(empty).jobStatus());
    }
    @Test void concurrentFirstRequestsShareOneJob() throws Exception {
        try(var executor=Executors.newFixedThreadPool(2)) {
            var start=new CountDownLatch(1);
            Callable<UUID> task=()->{start.await();return accept(input(null,null,null)).analysisJobId();};
            var a=executor.submit(task);var b=executor.submit(task); start.countDown();
            assertEquals(a.get(20,TimeUnit.SECONDS),b.get(20,TimeUnit.SECONDS));
            assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM analysis_jobs",Integer.class));
        }
    }
    @Test void cancellationWinningTheSourceLockRejectsAcceptanceAndRollsBack() throws Exception {
        try(var writer=DriverManager.getConnection(DB.getJdbcUrl(),DB.getUsername(),DB.getPassword());
            var executor=Executors.newSingleThreadExecutor()) {
            writer.setAutoCommit(false);
            try(var statement=writer.prepareStatement("UPDATE opportunity SET record_status='CANCELLED' WHERE id=?")) {
                statement.setObject(1,notice);statement.executeUpdate();
            }
            var pending=executor.submit(()->accept(input(null,null,null)));
            try {
                long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5); boolean waiting=false;
                while(System.nanoTime()<deadline) {
                    waiting=Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM pg_stat_activity WHERE wait_event_type='Lock' AND query LIKE '%sp_accept_reanalysis_request%')",Boolean.class));
                    if(waiting) break;
                    Thread.sleep(20);
                }
                assertTrue(waiting,"Acceptance must actually wait for the cancellation transaction's source lock");
            } finally {writer.commit();}
            assertThrows(ExecutionException.class,()->pending.get(20,TimeUnit.SECONDS));
            assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM analysis_jobs",Integer.class));
        }
    }
}

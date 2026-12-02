package a509.sai42.recommendation;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import static org.junit.jupiter.api.Assertions.*;
import a509.sai42.recommendation.repository.RecommendationChangeQueryRepository;
import a509.sai42.recommendation.pagination.AnalysisChangeCursorCodec.Position;

/** Actual UNION/cursor query on PG16. Minimal tables are query fixtures, not migration validation. */
@Testcontainers
class RecommendationChangeQueryRepositoryTest {
    @Container static final PostgreSQLContainer DB=new PostgreSQLContainer("postgres:16-alpine");
    JdbcTemplate jdbc; RecommendationChangeQueryRepository repository;
    UUID company=UUID.randomUUID(),notice=UUID.randomUUID(),job=UUID.randomUUID();
    Instant at=Instant.parse("2026-10-27T01:00:00.123456Z");
    @BeforeEach void setup() {
        jdbc=new JdbcTemplate(new DriverManagerDataSource(DB.getJdbcUrl(),DB.getUsername(),DB.getPassword()));
        jdbc.execute("DROP VIEW IF EXISTS v_analysis_identity");
        jdbc.execute("DROP TABLE IF EXISTS recommendation_changes,company_opportunity_analyses,analysis_invalidations,analysis_job_items,analysis_jobs");
        jdbc.execute("CREATE TABLE analysis_jobs(id uuid, data_basis text,trigger_type text,job_status text)");
        jdbc.execute("CREATE TABLE analysis_job_items(id uuid,analysis_job_id uuid,company_id uuid,opportunity_id uuid,data_basis text,item_status text,completed_at timestamptz,target_notice_version_no bigint,target_profile_version bigint)");
        jdbc.execute("CREATE TABLE company_opportunity_analyses(id uuid,company_id uuid,opportunity_id uuid,analysis_status text,data_basis text,analysis_job_id uuid,analysis_job_item_id uuid,opportunity_revision_id uuid,analysis_version bigint,recommendation_group text,eligibility_summary text,task_fit_summary text,invalidation_id uuid,current_validity text,invalidated_at timestamptz)");
        jdbc.execute("CREATE VIEW v_analysis_identity AS SELECT id analysis_id,company_id,opportunity_id FROM company_opportunity_analyses");
        jdbc.execute("CREATE TABLE recommendation_changes(id uuid,company_id uuid,opportunity_id uuid,data_basis text,changed_at timestamptz,new_analysis_id uuid,previous_analysis_id uuid,change_type text)");
        jdbc.execute("CREATE TABLE analysis_invalidations(id uuid,reason text,processed_at timestamptz,occurred_at timestamptz)");
        jdbc.update("INSERT INTO analysis_jobs VALUES(?,'COMPANY_SHARED','NOTICE_CORRECTED','FAILED')",job);
        repository=new RecommendationChangeQueryRepository(jdbc);
    }
    @Test void unionOrdersMixedEventsAndPagesAtIdenticalTimestamps() {
        UUID analysis=UUID.randomUUID(), inv=UUID.randomUUID(), item=UUID.randomUUID();
        jdbc.update("INSERT INTO analysis_job_items VALUES(?,?,?,?,'COMPANY_SHARED','FAILED',?,3,7)",item,job,company,notice,Timestamp.from(at));
        jdbc.update("INSERT INTO company_opportunity_analyses VALUES(?,?,?,'SUCCEEDED','COMPANY_SHARED',?,?,?,1,'PRIORITY_REVIEW','SATISFIED','HIGH',?,'INVALIDATED',?)",analysis,company,notice,job,item,UUID.randomUUID(),inv,Timestamp.from(at));
        jdbc.update("INSERT INTO recommendation_changes VALUES(?,?,?,'COMPANY_SHARED',?,?,NULL,'INITIAL')",UUID.randomUUID(),company,notice,Timestamp.from(at),analysis);
        jdbc.update("INSERT INTO analysis_invalidations VALUES(?,'NOTICE_CANCELLED',?,?)",inv,Timestamp.from(at),Timestamp.from(at.minusSeconds(10)));
        var first=repository.find(company,notice,null,2);
        assertEquals(2,first.size());
        assertEquals("ANALYSIS_PUBLISHED",first.getFirst().eventType());
        assertNull(first.getFirst().publication().before());
        assertEquals(1L,first.getFirst().publication().after().analysisVersion());
        assertEquals("ANALYSIS_INVALIDATED",first.getLast().eventType());
        var last=first.getLast();
        var next=repository.find(company,notice,new Position(last.occurredAt(),last.eventId()),2);
        assertEquals(1,next.size());
        assertEquals("ANALYSIS_FAILED",next.getFirst().eventType());
        assertNull(next.getFirst().failure().error().retryable());
        assertEquals("INTERNAL_ERROR",next.getFirst().failure().error().code());
        assertTrue(repository.find(UUID.randomUUID(),notice,null,100).isEmpty());
    }
    @Test void parentFailureAndIntermediateRetriesDoNotCreateEvents() {
        jdbc.update("INSERT INTO analysis_job_items VALUES(?,?,?,?,'COMPANY_SHARED','QUEUED',NULL,3,7)",UUID.randomUUID(),job,company,notice);
        jdbc.update("INSERT INTO analysis_job_items VALUES(?,?,?,?,'PUBLIC_ONLY','FAILED',?,3,7)",UUID.randomUUID(),job,company,notice,Timestamp.from(at));
        jdbc.update("INSERT INTO analysis_invalidations VALUES(?,'NOTICE_CANCELLED',?,?)",UUID.randomUUID(),Timestamp.from(at),Timestamp.from(at));
        assertTrue(repository.find(company,notice,null,100).isEmpty());
    }
}

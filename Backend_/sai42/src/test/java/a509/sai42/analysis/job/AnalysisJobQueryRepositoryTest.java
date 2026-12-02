package a509.sai42.analysis.job;

import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import static org.junit.jupiter.api.Assertions.*;
import a509.sai42.analysis.job.repository.AnalysisJobQueryRepository;
import a509.sai42.common.domain.DataBasis;

/** Tests the actual query on PostgreSQL, without pretending to deploy the full owner schemas. */
@Testcontainers
class AnalysisJobQueryRepositoryTest {
    @Container static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:16-alpine");
    JdbcTemplate jdbc;
    AnalysisJobQueryRepository repository;
    UUID company = UUID.randomUUID(), other = UUID.randomUUID(), job = UUID.randomUUID();
    @BeforeEach void setup() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword()));
        jdbc.execute("DROP TABLE IF EXISTS analysis_job_items, analysis_jobs");
        jdbc.execute("""
            CREATE TABLE analysis_jobs(id uuid PRIMARY KEY, company_id uuid, job_status text,
                trigger_type text, data_basis text, affected_notice_count int,
                completed_notice_count int, error_code text)
            """);
        jdbc.execute("CREATE TABLE analysis_job_items(analysis_job_id uuid, company_id uuid, data_basis text)");
        repository = new AnalysisJobQueryRepository(jdbc);
    }
    @Test void fanOutIsVisibleOnlyThroughMatchingCompanyAndBasisItem() {
        jdbc.update("INSERT INTO analysis_jobs VALUES(?,NULL,'PROCESSING','NOTICE_CORRECTED','PUBLIC_ONLY',8,2,NULL)", job);
        jdbc.update("INSERT INTO analysis_job_items VALUES(?,?,'PUBLIC_ONLY')", job, company);
        assertEquals(8, repository.find(company, job, DataBasis.PUBLIC_ONLY).orElseThrow().affectedNoticeCount());
        assertTrue(repository.find(other, job, DataBasis.PUBLIC_ONLY).isEmpty());
        assertTrue(repository.find(company, job, DataBasis.COMPANY_SHARED).isEmpty());
    }
    @Test void directCompanyJobDoesNotExposeStoredInternalError() {
        jdbc.update("INSERT INTO analysis_jobs VALUES(?,?,'FAILED','COMPANY_PROFILE_CHANGED','COMPANY_SHARED',1,1,?)",
            job, company, "secret provider detail");
        assertEquals("INTERNAL_ERROR", repository.find(company, job, DataBasis.COMPANY_SHARED)
            .orElseThrow().error().code());
        assertTrue(repository.find(other, job, DataBasis.COMPANY_SHARED).isEmpty());
    }
}

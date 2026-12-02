package a509.sai42.analysis.invalidation;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.junit.jupiter.api.Assertions.*;

/** Exercises the production target query against retained supplement versions on PostgreSQL 16. */
@Testcontainers
class ProfileItemInvalidationTargetsTest {
    @Container
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:16-alpine");

    JdbcTemplate jdbc;
    UUID company = UUID.randomUUID();
    UUID item = UUID.randomUUID();

    @BeforeEach
    void setUp() throws Exception {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword()));
        jdbc.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public");
        jdbc.execute("CREATE TABLE current_recommendations(company_id uuid, opportunity_id uuid, data_basis text, analysis_id uuid)");
        jdbc.execute("CREATE TABLE company_opportunity_analyses(id uuid, publication_outcome text, current_validity text, opportunity_revision_id uuid)");
        jdbc.execute("CREATE TABLE analysis_evidence_links(analysis_id uuid, company_profile_revision_evidence_id uuid, evidence_role text)");
        jdbc.execute("CREATE TABLE company_profile_revision_evidence(id uuid, company_evidence_id uuid)");
        jdbc.execute("CREATE TABLE company_evidence(id uuid, company_id uuid, user_supplement_id uuid)");
        jdbc.execute("CREATE TABLE user_supplements(id uuid, item_id uuid, item_version bigint, item_status text, company_document_value_review_id uuid, author_user_id uuid)");
        jdbc.execute("CREATE TABLE company_document_value_reviews(id uuid, company_document_extracted_value_id uuid)");
        jdbc.execute("CREATE TABLE company_document_extracted_values(id uuid, company_document_extraction_run_id uuid)");
        jdbc.execute("CREATE TABLE company_document_extraction_runs(id uuid, company_document_id uuid)");
        jdbc.execute("CREATE TABLE company_documents(id uuid, uploaded_by_user_id uuid)");
        jdbc.execute("CREATE TABLE company_members(id uuid, company_id uuid, user_id uuid)");
        // Read the shipped production migration, not the ignored local phase-2 draft directory.
        String workflow = new ClassPathResource("db/migration/V202611052111_03__create_be3_invalidation_workflow.sql")
            .getContentAsString(StandardCharsets.UTF_8).replace("${flyway:defaultSchema}", "public");
        jdbc.execute(workflow.substring(0, workflow.indexOf("CREATE FUNCTION sp_invalidate_analyses(")));
    }

    @Test
    void stableItemIdFindsEveryReferencedVersionAndEveryEvidenceRole() {
        UUID oldRow = supplement(item, 1, "ACTIVE");
        UUID newRow = supplement(item, 2, "ACTIVE");
        supplement(item, 3, "DELETED");
        UUID first = analysis(company, oldRow, "COMPANY_SHARED", "CURRENT", "SUPPORTING");
        UUID second = analysis(company, newRow, "COMPANY_SHARED", "REVIEW_REQUIRED", "CONTRADICTING");
        UUID third = analysis(company, oldRow, "COMPANY_SHARED", "CURRENT", "REFERENCE");

        assertNotEquals(item, oldRow);
        assertEquals(3, targets(company, item).size());
        assertTrue(targets(company, item).containsAll(List.of(first, second, third)));
        assertTrue(targets(company, oldRow).isEmpty(), "A version row ID is not the public item ID");
    }

    @Test
    void unrelatedItemsTenantsPublicResultsAndAlreadyInvalidatedResultsAreExcluded() {
        UUID row = supplement(item, 1, "ACTIVE");
        UUID expected = analysis(company, row, "COMPANY_SHARED", "CURRENT", "SUPPORTING");
        analysis(company, supplement(UUID.randomUUID(), 1, "ACTIVE"), "COMPANY_SHARED", "CURRENT", "SUPPORTING");
        analysis(UUID.randomUUID(), row, "COMPANY_SHARED", "CURRENT", "SUPPORTING");
        analysis(company, row, "PUBLIC_ONLY", "CURRENT", "SUPPORTING");
        analysis(company, row, "COMPANY_SHARED", "INVALIDATED", "SUPPORTING");

        assertEquals(List.of(expected), targets(company, item));
        assertTrue(targets(company, UUID.randomUUID()).isEmpty());
    }

    @Test
    void repeatedEvidenceLinksDoNotDuplicateAnAnalysis() {
        UUID result = analysis(company, supplement(item, 1, "ACTIVE"), "COMPANY_SHARED", "CURRENT", "REFERENCE");
        jdbc.update("INSERT INTO analysis_evidence_links SELECT * FROM analysis_evidence_links");
        assertEquals(List.of(result), targets(company, item));
    }

    private UUID supplement(UUID itemId, long version, String status) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO user_supplements(id,item_id,item_version,item_status) VALUES(?,?,?,?)",
            id, itemId, version, status);
        return id;
    }

    private UUID analysis(UUID owner, UUID supplement, String basis, String validity, String role) {
        UUID result = UUID.randomUUID(), evidence = UUID.randomUUID(), link = UUID.randomUUID();
        jdbc.update("INSERT INTO company_evidence VALUES(?,?,?)", evidence, owner, supplement);
        jdbc.update("INSERT INTO company_profile_revision_evidence VALUES(?,?)", link, evidence);
        jdbc.update("INSERT INTO analysis_evidence_links VALUES(?,?,?)", result, link, role);
        jdbc.update("INSERT INTO company_opportunity_analyses VALUES(?,'PUBLISHED',?,?)", result, validity, UUID.randomUUID());
        jdbc.update("INSERT INTO current_recommendations VALUES(?,?,?,?)", owner, UUID.randomUUID(), basis, result);
        return result;
    }

    private List<UUID> targets(UUID owner, UUID itemId) {
        return jdbc.queryForList("SELECT analysis_id FROM fn_be3_invalidation_targets('COMPANY_PROFILE_ITEM',?,?)",
            UUID.class, itemId, owner);
    }
}

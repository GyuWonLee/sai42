package a509.sai42.analysis.migration;

import static org.assertj.core.api.Assertions.*;

import java.sql.*;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Phase 2-1 (V202611071300_03, V202611071301_03): integrity triggers, sp_block_recommendations and the runtime role
 * configurator. Owner-side checks only; deployment grants and the activation decision stay with operations.
 */
@Testcontainers
class Be3PhaseTwoAMigrationTest {
    @Container static final PostgreSQLContainer DB=new PostgreSQLContainer("postgres:16-alpine");
    static final String NOT_READY="{\"collection_status\":\"RUNNING\",\"extraction_status\":\"NOT_STARTED\",\"normalization_status\":\"NOT_STARTED\",\"review_status\":\"UNREVIEWED\"}";
    static final String READY="{\"collection_status\":\"SUCCEEDED\",\"extraction_status\":\"SUCCEEDED\",\"normalization_status\":\"SUCCEEDED\",\"review_status\":\"APPROVED\"}";

    @BeforeAll static void migrate() throws Exception {
        try(var c=connect();var s=c.createStatement()) {
            s.execute("CREATE ROLE sai42_app NOLOGIN");
            s.execute("ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT,INSERT,UPDATE,DELETE ON TABLES TO sai42_app");
            s.execute("ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT EXECUTE ON FUNCTIONS TO sai42_app");
        }
        var flyway=Flyway.configure().dataSource(DB.getJdbcUrl(),DB.getUsername(),DB.getPassword())
            .locations("classpath:db/migration").group(false).outOfOrder(false).load();
        flyway.migrate();flyway.validate();
    }
    static Connection connect() throws SQLException { return DriverManager.getConnection(DB.getJdbcUrl(),DB.getUsername(),DB.getPassword()); }
    static Object scalar(Connection c,String sql,Object... args) throws SQLException {
        try(var s=c.prepareStatement(sql)) { for(int i=0;i<args.length;i++)s.setObject(i+1,args[i]);try(var r=s.executeQuery()){assertThat(r.next()).isTrue();return r.getObject(1);} }
    }
    static String sqlState(Connection c,String sql,Object... args) {
        try(var s=c.prepareStatement(sql)) { for(int i=0;i<args.length;i++)s.setObject(i+1,args[i]);s.execute();return "OK"; }
        catch(SQLException e) { return e.getSQLState(); }
    }
    static void exec(Connection c,String sql,Object... args) throws SQLException {
        try(var s=c.prepareStatement(sql)) { for(int i=0;i<args.length;i++)s.setObject(i+1,args[i]);s.execute(); }
    }

    @Test void integrityTriggersAreInstalledOnEveryGuardedTableAndRemainClosedToTheAppRole() throws Exception {
        try(var c=connect()) {
            for(String table:new String[]{"company_opportunity_analyses","eligibility_results","requirement_results","evaluation_preparation_results",
                "analysis_evidence_links","analysis_filter_results","analysis_jobs","analysis_job_items","analysis_job_dispatches",
                "analysis_invalidations","current_recommendations","recommendation_changes"})
                assertThat((Long)scalar(c,"SELECT count(*) FROM pg_trigger WHERE tgrelid=to_regclass(?) AND NOT tgisinternal","public."+table)).as(table).isGreaterThan(0L);
            assertThat(scalar(c,"SELECT tgdeferrable AND tginitdeferred FROM pg_trigger WHERE tgname='tg_be3_pointer_change_logged'")).isEqualTo(true);
            assertThat(scalar(c,"SELECT count(*) FROM pg_trigger WHERE tgname='tg_be3_result_guard' AND NOT tgisinternal")).isEqualTo(5L);
            // B7: application-unit analyses accept 010/011/012 rows of the parent ANNOUNCEMENT revision.
            assertThat(scalar(c,"SELECT pg_get_functiondef('public.fn_be3_result_guard()'::regprocedure)")).asString()
                .contains("parent_opportunity_revision_id").contains("related_revision IS DISTINCT FROM parent_revision");
            assertThat(scalar(c,"SELECT has_function_privilege('sai42_app','public.fn_be3_result_guard()','EXECUTE')")).isEqualTo(false);
            assertThat(scalar(c,"SELECT has_function_privilege('sai42_app','public.sp_block_recommendations(uuid,bigint,text)','EXECUTE')")).isEqualTo(false);
            assertThat(scalar(c,"SELECT has_function_privilege('sai42_app','public.sp_configure_be3_runtime_role(name)','EXECUTE')")).isEqualTo(false);
            // Direct app-role writes to 101 stay closed; the installed guards do not open anything by themselves.
            assertThat(scalar(c,"SELECT has_table_privilege('sai42_app','public.company_opportunity_analyses','INSERT')")).isEqualTo(false);
        }
    }

    @Test void blockFunctionValidatesRevisionSeqTransitionAndPolicyBeforeTouchingPointers() throws Exception {
        try(var c=connect()) {
            UUID opportunity=UUID.randomUUID(),revision=UUID.randomUUID();
            String noticeNo="R2A"+revision.toString().substring(0,8);
            exec(c,"""
                INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status, opportunity_kind, unit_type, source_record_key, source_unit_key)
                VALUES (?, 'G2B', ?, now(), now(), 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
                """,opportunity,noticeNo,noticeNo);
            exec(c,"""
                INSERT INTO opportunity_revision (id, opportunity_id, revision_no, notice_title, schema_version, structure_version, input_hash, canonical_hash,
                    canonical_payload, input_source_refs_json, input_components_json, quality_state_json, overall_status, current_transition_seq,
                    history_completeness, revision_status)
                VALUES (?, ?, 1, '2차-1 테스트', 'test', 'test', ?, 'cn', '{}'::jsonb, '[]'::jsonb,
                    '{"schema":"test","components":{"list_item":{"status":"COLLECTED","content_sha256":"0000000000000000000000000000000000000000000000000000000000000000"},"basis_amount":{"status":"EMPTY","content_sha256":null},"license_limit":{"status":"EMPTY","content_sha256":null},"participation_region":{"status":"EMPTY","content_sha256":null}}}'::jsonb,
                    ?::jsonb, 'NOT_READY', 1, 'UNKNOWN', 'DRAFT')
                """,revision,opportunity,"in-"+revision,NOT_READY);
            String call="SELECT sp_block_recommendations(?,?,?)";
            assertThat(sqlState(c,call,UUID.randomUUID(),1L,"QUALITY_DOWNGRADE")).isEqualTo("23514"); // unknown revision
            assertThat(sqlState(c,call,revision,1L," ")).isEqualTo("22023");                          // blank reason
            assertThat(sqlState(c,call,revision,2L,"QUALITY_DOWNGRADE")).isEqualTo("55000");           // stale seq
            assertThat(sqlState(c,call,revision,1L,"QUALITY_DOWNGRADE")).isEqualTo("23514");           // no 015 row for seq 1
            exec(c,"""
                INSERT INTO processing_run (id, opportunity_revision_id, event_type, policy_version, transition_seq, idempotency_key,
                    previous_quality_json, next_quality_json, actor_type, actor_ref, occurred_at, reason_code, reason_text)
                VALUES (?, ?, 'QUALITY_TRANSITION', 'test', 1, ?, '{"initial":true}'::jsonb, ?::jsonb, 'SYSTEM', 'test', now(), 'TEST', 'test')
                """,UUID.randomUUID(),revision,"qt:"+revision+":1","{\"overall_status\":\"NOT_READY\",\"quality_state_json\":"+NOT_READY+"}");
            // Policy denies publication for NOT_READY: a downgrade with no published pointers blocks zero rows (normal).
            assertThat(scalar(c,call,revision,1L,"QUALITY_DOWNGRADE")).isEqualTo(0);
            exec(c,"UPDATE opportunity_revision SET overall_status='READY', quality_state_json=?::jsonb WHERE id=?",READY,revision);
            assertThat(sqlState(c,call,revision,1L,"QUALITY_DOWNGRADE")).isEqualTo("23514");           // policy allows publication: not a downgrade
        }
    }

    @Test void blockReasonKeepsOnlyTheAgreedCodeAndRejectsMalformedReasons() throws Exception {
        try(var c=connect()) {
            String code="SELECT fn_be3_block_reason_code(?)";
            assertThat(scalar(c,code,"NOTICE_REVIEW_REJECTED")).isEqualTo("NOTICE_REVIEW_REJECTED");
            assertThat(scalar(c,code,"NOTICE_REVIEW_REVOKED")).isEqualTo("NOTICE_REVIEW_REVOKED");
            assertThat(scalar(c,code,"QUALITY_DOWNGRADE")).isEqualTo("QUALITY_DOWNGRADE");
            // Transition: the legacy "code: memo" form keeps only the code; the operator memo never reaches 113.
            assertThat(scalar(c,code,"NOTICE_REVIEW_REJECTED: 원문과 추출 결과 불일치")).isEqualTo("NOTICE_REVIEW_REJECTED");
            // Any other well-formed code is recorded as QUALITY_DOWNGRADE (BE2 11-07 rule).
            assertThat(scalar(c,code,"COLLECTION_FAILED: 수집 실패")).isEqualTo("QUALITY_DOWNGRADE");
            for(String bad:new String[]{" ","notice_review_rejected","반려","NOTICE REVIEW",": memo"})
                assertThat(sqlState(c,code,bad)).as(bad).isEqualTo("22023");
            assertThat(sqlState(c,"SELECT fn_be3_block_reason_code(NULL)")).isEqualTo("22023");
            // The block entry point validates the reason before touching any revision.
            assertThat(sqlState(c,"SELECT sp_block_recommendations(?,?,?)",UUID.randomUUID(),1L,"notice_review_rejected")).isEqualTo("22023");
            assertThat(scalar(c,"SELECT has_function_privilege('sai42_app','public.fn_be3_block_reason_code(text)','EXECUTE')")).isEqualTo(false);
        }
    }

    @Test void runtimeConfiguratorGrantsOnlyTheAgreedSurfaceAndRejectsPrivilegedRoles() throws Exception {
        try(var c=connect();var s=c.createStatement()) {
            s.execute("CREATE ROLE c02_runtime NOLOGIN");
            s.execute("CREATE ROLE c02_privileged NOLOGIN CREATEROLE");
            try {
                assertThat(sqlState(c,"SELECT sp_configure_be3_runtime_role('c02_privileged')")).isEqualTo("42501");
                assertThat(sqlState(c,"SELECT sp_configure_be3_runtime_role('missing_role')")).isEqualTo("22023");
                s.execute("SELECT sp_configure_be3_runtime_role('c02_runtime')");
                assertThat(scalar(c,"SELECT has_table_privilege('c02_runtime','public.current_recommendations','SELECT')")).isEqualTo(true);
                assertThat(scalar(c,"SELECT has_table_privilege('c02_runtime','public.current_recommendations','INSERT,UPDATE,DELETE')")).isEqualTo(false);
                assertThat(scalar(c,"SELECT has_table_privilege('c02_runtime','public.company_opportunity_analyses','INSERT,UPDATE')")).isEqualTo(true);
                assertThat(scalar(c,"SELECT has_table_privilege('c02_runtime','public.analysis_jobs','INSERT')")).isEqualTo(false);
                assertThat(scalar(c,"SELECT has_table_privilege('c02_runtime','public.analysis_jobs','UPDATE')")).isEqualTo(true);
                assertThat(scalar(c,"SELECT has_table_privilege('c02_runtime','public.analysis_llm_ledger','SELECT')")).isEqualTo(false);
                assertThat(scalar(c,"SELECT has_function_privilege('c02_runtime','public.sp_block_recommendations(uuid,bigint,text)','EXECUTE')")).isEqualTo(true);
                assertThat(scalar(c,"SELECT has_function_privilege('c02_runtime','public.sp_configure_be3_runtime_role(name)','EXECUTE')")).isEqualTo(false);
                assertThat(scalar(c,"""
                    SELECT bool_and(has_function_privilege('c02_runtime',p.oid,'EXECUTE')) FROM pg_proc p
                    WHERE p.pronamespace='public'::regnamespace AND p.proname IN ('sp_accept_reanalysis_request','sp_invalidate_analyses','fn_be3_lock_revision_chain')
                    """)).isEqualTo(true);
                // Re-running is idempotent and the untouched application role stays closed.
                s.execute("SELECT sp_configure_be3_runtime_role('c02_runtime')");
                assertThat(scalar(c,"SELECT has_function_privilege('sai42_app','public.sp_block_recommendations(uuid,bigint,text)','EXECUTE')")).isEqualTo(false);
            } finally {
                s.execute("DROP OWNED BY c02_runtime");s.execute("DROP ROLE c02_runtime");
                s.execute("DROP OWNED BY c02_privileged");s.execute("DROP ROLE c02_privileged");
            }
        }
    }
}

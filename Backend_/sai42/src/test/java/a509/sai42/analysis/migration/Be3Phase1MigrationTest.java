package a509.sai42.analysis.migration;

import static org.assertj.core.api.Assertions.*;

import java.sql.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Real migrations only: no TEST_ONLY domains or permissive quality-validator doubles. */
@Testcontainers
class Be3Phase1MigrationTest {
    @Container static final PostgreSQLContainer DB=new PostgreSQLContainer("postgres:16-alpine");
    static final String START="""
        {"policy_version":"v1","allowed_for_analysis":true,"allowed_for_publication":true,"reason_code":null}
        """.strip();
    static final String DENY="""
        {"policy_version":"v1","allowed_for_analysis":false,"allowed_for_publication":false,"reason_code":"OVERALL_NOT_READY"}
        """.strip();
    static final String READY="""
        {"collection_status":"SUCCEEDED","extraction_status":"SUCCEEDED","normalization_status":"SUCCEEDED","review_status":"APPROVED"}
        """.strip();
    static Flyway flyway;

    @BeforeAll static void migrate() throws Exception {
        try(var c=connect();var s=c.createStatement()) {
            s.execute("CREATE ROLE sai42_app NOLOGIN");
            s.execute("ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT,INSERT,UPDATE,DELETE ON TABLES TO sai42_app");
            s.execute("ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT USAGE,SELECT ON SEQUENCES TO sai42_app");
            s.execute("ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT EXECUTE ON FUNCTIONS TO sai42_app");
        }
        // Upgrade an installed ec baseline, including tables already granted to the application.
        var baseline=Arrays.stream(configure().load().info().all())
            .map(org.flywaydb.core.api.MigrationInfo::getVersion)
            .filter(v->v!=null && !v.getVersion().endsWith(".03"))
            .max(java.util.Comparator.naturalOrder()).orElseThrow();
        configure().target(baseline).load().migrate();
        flyway=configure().load();flyway.migrate();flyway.validate();
    }
    static org.flywaydb.core.api.configuration.FluentConfiguration configure() {
        return Flyway.configure().dataSource(DB.getJdbcUrl(),DB.getUsername(),DB.getPassword())
            .locations(System.getenv().getOrDefault("BE3_MIGRATION_TEST_LOCATION","classpath:db/migration"))
            .group(false).outOfOrder(false);
    }
    static org.springframework.core.io.Resource[] migrationResources() throws Exception {
        String location=configure().getLocations()[0].getDescriptor();
        if(location.startsWith("filesystem:")) {
            try(var paths=Files.list(Path.of(location.substring("filesystem:".length())))) {
                return paths.filter(p->p.getFileName().toString().endsWith(".sql"))
                    .map(org.springframework.core.io.FileSystemResource::new)
                    .toArray(org.springframework.core.io.Resource[]::new);
            }
        }
        return new org.springframework.core.io.support.PathMatchingResourcePatternResolver()
            .getResources(location+"/*.sql");
    }
    static Connection connect() throws SQLException { return DriverManager.getConnection(DB.getJdbcUrl(),DB.getUsername(),DB.getPassword()); }
    static Object scalar(Connection c,String sql,Object... args) throws SQLException {
        try(var s=c.prepareStatement(sql)) { for(int i=0;i<args.length;i++)s.setObject(i+1,args[i]);try(var r=s.executeQuery()){assertThat(r.next()).isTrue();return r.getObject(1);} }
    }
    static String doc(String start,String end) { return "{\"schema_version\":1,\"start\":"+start+(end==null?"":",\"final\":"+end)+"}"; }

    @Test void migrationValidatesAndCanBeRepeatedWithoutReapplying() {
        assertThat(flyway.validateWithResult().validationSuccessful).isTrue();
        assertThat(flyway.migrate().migrationsExecuted).isZero();
        assertThat(flyway.info().pending()).isEmpty();
    }

    /** Owner-side fixture oracle only; deployment grants/state inspection remains infra-owned. */
    enum InstallationState { NOT_INSTALLED, PARTIAL_OR_INCONSISTENT, STRUCTURE_INSTALLED }

    /** Flyway version text is "202611052100.03"; phase-1 is the 2100..2111 range of 2026-11-05. */
    static boolean isPhaseOne(String version) {
        if(!version.endsWith(".03")) return false;
        String number=version.substring(0,version.indexOf('.'));
        return number.compareTo("202611052100")>=0 && number.compareTo("202611052111")<=0;
    }

    InstallationState installationState(Flyway candidate,Connection c,String schema) throws Exception {
        // Phase-1 scope only: V202611052100_03~V202611052111_03. Later _03 files (LLM ledger extensions) are tracked separately.
        var expected=Arrays.stream(candidate.info().all())
            .filter(m->m.getVersion()!=null && isPhaseOne(m.getVersion().getVersion()))
            .toList();
        assertThat(expected).hasSize(12);
        long applied=Arrays.stream(candidate.info().applied())
            .filter(m->m.getVersion()!=null && isPhaseOne(m.getVersion().getVersion()))
            .filter(m->m.getState().isApplied() && !m.getState().isFailed()).count();
        int found=0,total=0;
        try(var in=getClass().getResourceAsStream("/db/be3-phase1-objects.tsv")) {
            for(String line:new String(in.readAllBytes(),StandardCharsets.UTF_8).lines().skip(1).toList()) {
                var fields=line.split("\t",-1);total++;
                String name=schema+"."+fields[2];
                if(fields[0].equals("FUNCTION")) {
                    String signature=name+"("+(fields[3].equals("-")?"":fields[3])+")";
                    if(Boolean.TRUE.equals(scalar(c,"SELECT to_regprocedure(?) IS NOT NULL",signature)))found++;
                } else if(Boolean.TRUE.equals(scalar(c,"SELECT EXISTS(SELECT 1 FROM pg_class WHERE oid=to_regclass(?) AND relkind::text=?)",
                        name,fields[0].equals("VIEW")?"v":"r")))found++;
            }
        }
        if(applied==0 && found==0)return InstallationState.NOT_INSTALLED;
        if(applied!=12 || found!=total || !candidate.validateWithResult().validationSuccessful)
            return InstallationState.PARTIAL_OR_INCONSISTENT;
        return InstallationState.STRUCTURE_INSTALLED;
    }

    @Test void installationStateSeparatesUninstalledStructureAndOrphanObjects() throws Exception {
        try(var c=connect();var statement=c.createStatement()) {
            statement.execute("CREATE SCHEMA phase1_absent");
            var absent=configure().schemas("phase1_absent").defaultSchema("phase1_absent").load();
            assertThat(installationState(absent,c,"phase1_absent")).isEqualTo(InstallationState.NOT_INSTALLED);
            statement.execute("CREATE TABLE phase1_absent.quality_policies(id uuid)");
            assertThat(installationState(absent,c,"phase1_absent")).isEqualTo(InstallationState.PARTIAL_OR_INCONSISTENT);
            assertThat(installationState(flyway,c,"public")).isEqualTo(InstallationState.STRUCTURE_INSTALLED);
        }
    }

    @Test void completedHistoryWithoutRequiredObjectIsNotAnUninstalledDatabase() throws Exception {
        String schema="phase1_missing_view";
        var installed=configure().schemas(schema).defaultSchema(schema).load();installed.migrate();
        try(var c=connect();var statement=c.createStatement()) {
            // v_current_recommendation_detail(V202611102210_03)이 이 뷰를 읽으므로 의존 뷰까지 함께 지운다
            statement.execute("DROP VIEW "+schema+".v_operational_readiness CASCADE");
            assertThat(installationState(installed,c,schema)).isEqualTo(InstallationState.PARTIAL_OR_INCONSISTENT);
        }
    }

    @Test void middleFileFailureLeavesEarlierCommitsAndIsClassifiedAsPartial(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        // Copy the actual migration resources; inject a failure into file seven, never a permissive DB double.
        var resources=migrationResources();
        assertThat(resources).isNotEmpty();
        for(var resource:resources) {
            byte[] bytes=resource.getInputStream().readAllBytes();
            if(resource.getFilename().equals("V202611052106_03__add_be3_internal_foreign_keys.sql"))
                bytes=(new String(bytes,StandardCharsets.UTF_8)+"\nSELECT 1/0;\n").getBytes(StandardCharsets.UTF_8);
            Files.write(dir.resolve(resource.getFilename()),bytes);
        }
        var failing=configure().schemas("phase1_partial").defaultSchema("phase1_partial")
            .locations("filesystem:"+dir.toAbsolutePath()).load();
        assertThatThrownBy(failing::migrate).hasStackTraceContaining("division by zero");
        try(var c=connect()) {
            assertThat(scalar(c,"SELECT count(*) FROM phase1_partial.flyway_schema_history WHERE version LIKE '%.03' AND success")).isEqualTo(6L);
            assertThat(scalar(c,"SELECT to_regclass('phase1_partial.company_opportunity_analyses') IS NOT NULL")).isEqualTo(true);
            assertThat(installationState(failing,c,"phase1_partial")).isEqualTo(InstallationState.PARTIAL_OR_INCONSISTENT);
        }
    }

    @Test void changedInstalledFileChecksumIsRejected(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        var resources=migrationResources();
        for(var resource:resources) {
            var text=resource.getContentAsString(StandardCharsets.UTF_8);
            if(resource.getFilename().equals("V202611052100_03__create_be3_quality_policies.sql"))text+="\nSELECT 1;\n";
            Files.writeString(dir.resolve(resource.getFilename()),text,StandardCharsets.UTF_8);
        }
        var changed=configure().locations("filesystem:"+dir.toAbsolutePath()).load();
        assertThat(changed.validateWithResult().validationSuccessful).isFalse();
        try(var c=connect()) {
            assertThat(installationState(changed,c,"public")).isEqualTo(InstallationState.PARTIAL_OR_INCONSISTENT);
        }
    }
    @Test void qualityDecisionRequiresFinalOnlyAtFinalizationAndAllowsPolicyDenial() throws Exception {
        try(var c=connect()) {
            assertThat(scalar(c,"SELECT fn_check_quality_decision_json(?::jsonb)",doc(START,null))).isEqualTo(true);
            assertThat(scalar(c,"SELECT fn_check_quality_decision_json(?::jsonb,true)",doc(START,null))).isEqualTo(false);
            assertThat(scalar(c,"SELECT fn_check_quality_decision_json(?::jsonb,true)",doc(START,DENY))).isEqualTo(true);
            assertThat(scalar(c,"SELECT fn_check_quality_decision_json(?::jsonb,true)",doc(START,START.replace("v1","v2")))).isEqualTo(true);
            String missing="{\"policy_version\":null,\"allowed_for_analysis\":false,\"allowed_for_publication\":false,\"reason_code\":\"POLICY_MISSING\"}";
            assertThat(scalar(c,"SELECT fn_check_quality_decision_json(?::jsonb)",doc(missing,null))).isEqualTo(true);
            assertThat(scalar(c,"SELECT fn_check_quality_decision_json(NULL::jsonb)")).isNull();
            assertThat(scalar(c,"SELECT fn_check_quality_decision_json(?::jsonb,NULL::boolean)",doc(START,null))).isNull();
        }
    }
    static Stream<String> malformedDecisions() {
        return Stream.of("[]","null","{}",doc(START,null).replace("schema_version\":1","schema_version\":1.0"),
            doc(START,null).replace("schema_version\":1","schema_version\":\"1\""),
            doc(START,null).replace("\"start\":", "\"extra\":0,\"start\":"),
            doc("null",null),doc(START,"null"),doc(START.replace("\"v1\"","null"),null),
            doc(START.replace("\"v1\"","\" \""),null),
            doc(START.replace("\"allowed_for_analysis\":true","\"allowed_for_analysis\":false"),null),
            doc(DENY.replace("\"OVERALL_NOT_READY\"","null"),null),
            doc(DENY.replace("OVERALL_NOT_READY","bad code"),null),
            doc(START.replace("\"allowed_for_analysis\":true","\"allowed_for_analysis\":\"true\""),null),
            doc(DENY.replace("OVERALL_NOT_READY","POLICY_MISSING"),null),
            doc(START.replace("\"reason_code\":null","\"reason_code\":\"STAGE_MISSING\""),null),
            doc(START.replace("\"reason_code\":null","\"reason_code\":null,\"extra\":1"),null));
    }
    @ParameterizedTest @MethodSource("malformedDecisions") void malformedDecisionsReturnFalseWithoutExceptions(String value) throws Exception {
        try(var c=connect()) { assertThat(scalar(c,"SELECT fn_check_quality_decision_json(?::jsonb)",value)).isEqualTo(false); }
    }
    @Test void qualityPolicyUsesSeedAndDeterministicReasonPriority() throws Exception {
        try(var c=connect()) {
            assertThat(scalar(c,"SELECT allowed_for_analysis FROM fn_quality_policy('READY',?::jsonb)",READY)).isEqualTo(true);
            assertThat(scalar(c,"SELECT reason_code FROM fn_quality_policy('NOT_READY',?::jsonb)",READY)).isEqualTo("OVERALL_NOT_READY");
            assertThat(scalar(c,"SELECT reason_code FROM fn_quality_policy('NOT_READY','{}')")).isEqualTo("STAGE_MISSING");
            assertThat(scalar(c,"SELECT reason_code FROM fn_quality_policy('READY',?::jsonb)",READY.replace("SUCCEEDED","FAILED"))).isEqualTo("STAGE_NOT_ALLOWED");
            assertThat(scalar(c,"SELECT reason_code FROM fn_quality_policy('READY',?::jsonb)",READY.replace("APPROVED","PENDING"))).isEqualTo("REVIEW_NOT_APPROVED");
            assertThat(scalar(c,"SELECT allowed_for_publication FROM fn_quality_policy('READY',?::jsonb)",READY.replace("SUCCEEDED","NOT_APPLICABLE"))).isEqualTo(true);
            c.setAutoCommit(false);c.createStatement().execute("UPDATE quality_policies SET is_current=false");
            assertThat(scalar(c,"SELECT reason_code FROM fn_quality_policy('READY',?::jsonb)",READY)).isEqualTo("POLICY_MISSING");
            assertThat(scalar(c,"SELECT allowed_for_analysis FROM fn_quality_policy('READY',?::jsonb)",READY)).isEqualTo(false);
            assertThat(scalar(c,"SELECT policy_version FROM fn_quality_policy('READY',?::jsonb)",READY)).isNull();c.rollback();
        }
    }
    @Test void policyBodyIsImmutableAndCurrentIsUnique() throws Exception {
        try(var c=connect()) {
            assertThatThrownBy(()->c.createStatement().execute("UPDATE quality_policies SET rules_json='{}'"))
                .isInstanceOf(SQLException.class).extracting(e->((SQLException)e).getSQLState()).isEqualTo("23514");
            assertThatThrownBy(()->c.createStatement().execute("DELETE FROM quality_policies"))
                .isInstanceOf(SQLException.class).extracting(e->((SQLException)e).getSQLState()).isEqualTo("23514");
            assertThatThrownBy(()->c.createStatement().execute("INSERT INTO quality_policies(id,policy_version,is_current,rules_json,activated_at) VALUES(gen_random_uuid(),'v2',true,'{}',now())"))
                .isInstanceOf(SQLException.class).extracting(e->((SQLException)e).getSQLState()).isEqualTo("23505");
        }
    }
    @Test void applicationHasNoPhase1WritesEvenWithDefaultGrants() throws Exception {
        try(var c=connect()) {
            assertThat(scalar(c,"SELECT has_table_privilege('sai42_app','public.companies','INSERT')")).isEqualTo(true);
            assertThat(scalar(c,"""
                SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
                WHERE n.nspname='public' AND c.relname=ANY(ARRAY['company_opportunity_analyses','eligibility_results',
                'requirement_results','evaluation_preparation_results','analysis_evidence_links','analysis_filter_results',
                'analysis_jobs','analysis_job_items','analysis_job_dispatches','analysis_invalidations',
                'current_recommendations','recommendation_changes','quality_policies'])
                AND (has_table_privilege('sai42_app',c.oid,'SELECT') OR has_table_privilege('sai42_app',c.oid,'INSERT') OR has_table_privilege('sai42_app',c.oid,'UPDATE')
                  OR has_table_privilege('sai42_app',c.oid,'DELETE') OR has_table_privilege('sai42_app',c.oid,'TRUNCATE'))
                """)).isEqualTo(0L);
            assertThat(scalar(c,"SELECT count(*) FROM pg_proc WHERE proname IN ('sp_accept_reanalysis_request','sp_invalidate_analyses') AND has_function_privilege('sai42_app',oid,'EXECUTE')")).isEqualTo(0L);
            c.createStatement().execute("SET ROLE sai42_app");
            assertThatThrownBy(()->c.createStatement().execute("SELECT * FROM v_operational_readiness"))
                .isInstanceOf(SQLException.class).extracting(e->((SQLException)e).getSQLState()).isEqualTo("42501");
            assertThatThrownBy(()->c.createStatement().execute("INSERT INTO analysis_jobs DEFAULT VALUES"))
                .isInstanceOf(SQLException.class).extracting(e->((SQLException)e).getSQLState()).isEqualTo("42501");
            assertThatThrownBy(()->c.createStatement().execute("SELECT sp_invalidate_analyses(gen_random_uuid(),'NOTICE_CANCELLED','NOTICE',gen_random_uuid(),NULL,'BE2',now(),NULL)"))
                .isInstanceOf(SQLException.class).extracting(e->((SQLException)e).getSQLState()).isEqualTo("42501");
        }
    }

    @Test void objectManifestMatchesInstalledCatalogAndAllEffectivePrivilegesAreClosed() throws Exception {
        List<String[]> objects;
        try(var in=getClass().getResourceAsStream("/db/be3-phase1-objects.tsv")) {
            assertThat(in).isNotNull();
            objects=new String(in.readAllBytes(),StandardCharsets.UTF_8).lines().skip(1)
                .map(line->line.split("\t",-1)).toList();
        }
        assertThat(objects).hasSize(49); // 13 tables, 1 view, 35 exact function signatures
        assertThat(objects.stream().map(o->String.join("\t",o))).doesNotHaveDuplicates();
        assertThat(objects.stream().filter(o->o[0].equals("TABLE")).count()).isEqualTo(13);
        assertThat(objects.stream().filter(o->o[0].equals("VIEW")).count()).isEqualTo(1);
        assertThat(objects.stream().filter(o->o[0].equals("FUNCTION")).count()).isEqualTo(35);
        try(var c=connect()) {
            for(var obj:objects) {
                String name=obj[1]+"."+obj[2];
                if(obj[0].equals("FUNCTION")) {
                    String signature=name+"("+(obj[3].equals("-")?"":obj[3])+")";
                    assertThat(scalar(c,"SELECT to_regprocedure(?) IS NOT NULL",signature)).as(signature).isEqualTo(true);
                    assertThat(scalar(c,"SELECT has_function_privilege('sai42_app',to_regprocedure(?),'EXECUTE')",signature)).as(signature).isEqualTo(false);
                } else {
                    assertThat(scalar(c,"SELECT relkind::text FROM pg_class WHERE oid=to_regclass(?)",name))
                        .as(name).isEqualTo(obj[0].equals("VIEW")?"v":"r");
                    for(String privilege:List.of("SELECT","INSERT","UPDATE","DELETE","TRUNCATE","REFERENCES","TRIGGER"))
                        assertThat(scalar(c,"SELECT has_table_privilege('sai42_app',to_regclass(?),?)",name,privilege)).as(name+" "+privilege).isEqualTo(false);
                }
            }
            assertThat(scalar(c,"""
                SELECT count(*) FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
                WHERE n.nspname='public' AND p.proname NOT LIKE 'fn_be3_llm_%' AND p.proname NOT LIKE 'sp_be3_llm_%'
                  AND p.proname NOT IN ('fn_be3_evidence_matches_invalidation','fn_be3_invalidation_lock_targets',
                                        'sp_check_be3_llm_runtime_role','sp_configure_be3_llm_runtime_roles','fn_check_model_output_json',
                                        'fn_be3_guard_abandoned_profile','fn_be3_block_reason_code',
                                        'fn_be3_check_finalization_inputs', -- V202611081000_03 finalization check
                                        'fn_be3_adopted_output', -- V202611122100_03 adopted output builder
                                        -- V202611171000_03 source extraction mode: notice extraction guard/input check, renamed adopted finalization check
                                        'fn_be3_notice_extraction_guard','fn_be3_notice_extraction_input','fn_be3_check_adopted_finalization_inputs')
                  -- V202611052300_03 adds text-target overloads next to the phase-1 uuid signatures
                  AND NOT (p.proname='fn_be3_invalidation_targets' AND oidvectortypes(p.proargtypes)<>'text, uuid, uuid')
                  AND NOT (p.proname='sp_invalidate_analyses'
                           AND oidvectortypes(p.proargtypes)<>'uuid, text, text, uuid, uuid, text, timestamp with time zone, text')
                  AND (p.proname LIKE 'fn_be3_%' OR p.proname IN
                  ('fn_quality_policy','fn_check_application_context_json','fn_check_result_summary_json',
                   'fn_check_quality_decision_json','fn_lock_company_opportunity_basis',
                   'sp_accept_reanalysis_request','sp_invalidate_analyses'))
                """)).isEqualTo(35L);
            assertThat(scalar(c,"SELECT has_function_privilege('sai42_app','public.fn_be3_guard_abandoned_profile()','EXECUTE')"))
                .isEqualTo(false);
            for(var obj:objects.stream().filter(o->o[0].equals("TABLE")).toList()) {
                assertThat(scalar(c,"""
                    SELECT count(*) FROM pg_depend d JOIN pg_class s ON s.oid=d.objid
                    WHERE d.classid='pg_class'::regclass AND d.refclassid='pg_class'::regclass
                      AND d.refobjid=to_regclass(?) AND d.deptype IN ('a','i') AND s.relkind='S'
                    """,obj[1]+"."+obj[2])).as(obj[2]+" dependent sequences").isEqualTo(0L);
            }
            for(String shared:List.of("companies","opportunity"))
                for(String privilege:List.of("SELECT","INSERT","UPDATE","DELETE"))
                    assertThat(scalar(c,"SELECT has_table_privilege('sai42_app',?,?)","public."+shared,privilege))
                        .as(shared+" "+privilege+" preserved").isEqualTo(true);
        }
    }

    static Stream<String> inheritedPrivileges() { return Stream.of("table","view","function"); }

    @ParameterizedTest @MethodSource("inheritedPrivileges")
    void inheritedDefaultPrivilegesFailClosedWithoutChangingMembership(String kind) throws Exception {
        String schema="c02_inherited_"+kind;
        String role="c02_"+kind+"_reader";
        try(var c=connect();var s=c.createStatement()) {
            s.execute("CREATE ROLE "+role+" NOLOGIN");
            s.execute("GRANT "+role+" TO sai42_app");
            var config=configure().schemas(schema).defaultSchema(schema);
            try {
                s.execute("CREATE SCHEMA "+schema);
                if(!kind.equals("table"))
                    config.target(kind.equals("view")?"202611052108.03":"202611052100.03").load().migrate();
                s.execute("ALTER DEFAULT PRIVILEGES IN SCHEMA "+schema+" GRANT "+
                    (kind.equals("function")?"EXECUTE ON FUNCTIONS":"SELECT ON TABLES")+" TO "+role);
                assertThatThrownBy(()->configure().schemas(schema).defaultSchema(schema).load().migrate())
                    .hasStackTraceContaining("42501");
                assertThat(scalar(c,"SELECT pg_has_role('sai42_app',?,'MEMBER')",role)).isEqualTo(true);
                if(kind.equals("view"))
                    assertThat(scalar(c,"SELECT to_regclass(?)",schema+".v_operational_readiness")).isNull();
            } finally {
                s.execute("DROP SCHEMA "+schema+" CASCADE");
                s.execute("REVOKE "+role+" FROM sai42_app");
                s.execute("DROP OWNED BY "+role);
                s.execute("DROP ROLE "+role);
            }
        }
    }
    @Test void qualityReferencesAreInstalledWithoutRuntimeActivation() throws Exception {
        try(var c=connect()) {
            assertThat(scalar(c,"SELECT reloptions::text FROM pg_class WHERE oid='v_analysis_identity'::regclass")).asString().contains("security_invoker=true");
            assertThat(scalar(c,"SELECT has_table_privilege('sai42_app','public.v_analysis_identity','SELECT')")).isEqualTo(false);
            assertThat(scalar(c,"SELECT to_regprocedure('public.sp_finalize_analysis(uuid,uuid,uuid,text)')")).isNotNull(); // V202611081000_03
            assertThat(scalar(c,"SELECT has_function_privilege('sai42_app','public.sp_finalize_analysis(uuid,uuid,uuid,text)','EXECUTE')")).isEqualTo(false);
            assertThat(scalar(c,"SELECT to_regprocedure('public.sp_block_recommendations(uuid,bigint,text)')")).isNotNull(); // phase 2-1
            assertThat(scalar(c,"SELECT count(*) FROM pg_constraint WHERE conrelid='public.company_opportunity_analyses'::regclass AND conname IN ('fk_be3_101_start_quality_transition','fk_be3_101_final_quality_transition')")).isEqualTo(2L);
            // V202611082000_03이 단 103 FK는 V202611171000_03(원문 추출 모드)에서 지웠다. 없는 과업은 103 가드가 통합 뷰로 거절한다
            assertThat(scalar(c,"SELECT count(*) FROM pg_constraint WHERE conname='fk_be3_103_requirement' AND conrelid='public.requirement_results'::regclass")).isEqualTo(0L);
            assertThat(scalar(c,"SELECT count(*) FROM pg_trigger WHERE tgrelid='current_recommendations'::regclass AND NOT tgisinternal")).isEqualTo(3L); // phase 2-1 triggers
            assertThat(scalar(c,"SELECT count(*) FROM pg_proc WHERE pronamespace='public'::regnamespace AND proname='fn_check_quality_decision_json' AND provolatile='i' AND proisstrict")).isEqualTo(1L);
            assertThat(scalar(c,"SELECT reloptions::text FROM pg_class WHERE oid='v_operational_readiness'::regclass")).asString().contains("security_invoker=true");
        }
    }
}

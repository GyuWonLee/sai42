import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import org.flywaydb.core.Flyway;

/** 일회성 이관 작업. 인자나 출력에 비밀값을 담지 않는다. */
class Migrate {
    /**
     * BE3 미활성 객체: BE3 Flyway 파일로 설치하되 2단계 활성화 전에는 sai42_app 접근을 차단한다.
     * 전체 업무 객체 권한 검사에서는 제외하고, 접근이 닫혀 있는지 별도로 확인한다.
     * 객체 목록은 after-migration-grants.sql과 동일하게 유지한다.
     */
    static final String BE3_INACTIVE_TABLES = "'quality_policies','company_opportunity_analyses','eligibility_results','requirement_results',"
        + "'evaluation_preparation_results','analysis_evidence_links','analysis_filter_results','analysis_jobs',"
        + "'analysis_job_items','analysis_job_dispatches','analysis_invalidations','current_recommendations',"
        + "'recommendation_changes','analysis_llm_ledger','analysis_correction_observations','notice_llm_extractions'";
    static final String BE3_INACTIVE_VIEWS = "'v_operational_readiness', 'v_analysis_identity', 'v_current_recommendation_detail',"
        + "'v_be3_eligibility_rule','v_be3_evaluation_criterion','v_be3_requirement'";
    static final String BE3_INACTIVE_FUNCTIONS = "'fn_be3_analysis_guard','fn_be3_analysis_version_guard','fn_be3_append_only','fn_be3_application_context_hash',"
        + "'fn_be3_change_scope_guard','fn_be3_check_json_api_refs','fn_be3_combine_judgments','fn_be3_dispatch_guard',"
        + "'fn_be3_evidence_matches_invalidation','fn_be3_has_active_admin_candidate','fn_be3_invalidation_guard',"
        + "'fn_be3_invalidation_lock_targets','fn_be3_invalidation_targets','fn_be3_is_table_owner','fn_be3_item_guard',"
        + "'fn_be3_job_guard','fn_be3_json_refs_guard','fn_be3_llm_analysis_guard','fn_be3_llm_guard',"
        + "'fn_be3_llm_invalidation_targets','fn_be3_llm_keys','fn_be3_llm_limits','fn_be3_llm_lock_analysis',"
        + "'fn_be3_llm_request_lock','fn_be3_llm_role_allowed','fn_be3_llm_scoring_valid','fn_be3_llm_sha',"
        + "'fn_be3_llm_sources_usable','fn_be3_lock_dispatch_id','fn_be3_lock_invalidation_id','fn_be3_lock_job_queue_key',"
        + "'fn_be3_lock_revision_chain','fn_be3_normalize_application_context','fn_be3_pointer_change_logged',"
        + "'fn_be3_pointer_guard','fn_be3_profile_evidence_usable','fn_be3_quality_policy_immutable','fn_be3_refresh_job_counts',"
        + "'fn_be3_result_guard','fn_be3_rule_judgment','fn_be3_touch_updated_at','fn_check_application_context_json',"
        + "'fn_check_model_output_json','fn_check_quality_decision_json','fn_check_result_summary_json',"
        + "'fn_lock_company_opportunity_basis','fn_quality_policy','sp_accept_reanalysis_request','sp_be3_llm_purge',"
        + "'sp_be3_llm_read_call','sp_be3_llm_read_plan','sp_be3_llm_record_call','sp_be3_llm_register_plan',"
        + "'sp_check_be3_llm_runtime_role','sp_configure_be3_llm_runtime_roles','sp_configure_be3_runtime_role',"
        + "'sp_invalidate_analyses','sp_block_recommendations','fn_be3_guard_abandoned_profile','fn_be3_block_reason_code','sp_be3_observe_correction_draft',"
        + "'sp_finalize_analysis','fn_be3_check_finalization_inputs',"
        + "'sp_be3_requeue_expired_analysis_item','sp_configure_be3_item_recovery_role','sp_be3_postpone_analysis_item',"
        + "'sp_be3_hold_analysis_item_for_operator','sp_be3_release_operator_held_analysis_item','fn_be3_adopted_output',"
        + "'fn_be3_notice_extraction_guard','fn_be3_notice_extraction_input','fn_be3_check_adopted_finalization_inputs'";

    /**
     * BE3 조회 단계: 접수·워커 활성화 전에는 조회 API 5개에 필요한 객체만 앱이 읽을 수 있다.
     * BE3 미활성 목록의 부분집합이며 SELECT만 허용한다. security_invoker 뷰가 호출하는 읽기 전용 STABLE 함수는 EXECUTE를 허용한다.
     * 목록은 after-migration-grants.sql의 {@code be3_read_only_*}와 동일하게 유지한다.
     */
    static final String BE3_READ_ONLY_TABLES = "'quality_policies','company_opportunity_analyses','eligibility_results','requirement_results',"
        + "'evaluation_preparation_results','analysis_evidence_links','analysis_jobs','analysis_job_items',"
        + "'analysis_invalidations','current_recommendations','recommendation_changes'";
    static final String BE3_READ_ONLY_VIEWS = "'v_operational_readiness','v_analysis_identity','v_current_recommendation_detail',"
        + "'v_be3_eligibility_rule','v_be3_evaluation_criterion','v_be3_requirement'";
    static final String BE3_READ_ONLY_FUNCTIONS = "'fn_quality_policy'";

    /**
     * BE2 함수 전용 쓰기 객체: 앱 역할은 SELECT만 할 수 있고, 지정된 SECURITY DEFINER 함수로만 쓴다.
     * after-migration-grants.sql은 일괄 권한 부여 후 직접 DML 권한을 다시 회수한다.
     * 표 목록은 after-migration-grants.sql의 {@code be2_function_only_tables}와 동일하게 유지한다.
     */
    static final String BE2_FUNCTION_ONLY_TABLES = "'entity_evidence','notice_document_parse_result','notice_document_parse_body',"
        + "'notice_parse_block','notice_document_current_parse','evidence_span','notice_structuring_call',"
        + "'notice_structuring_retry_approval'";
    static final String BE2_FUNCTION_ONLY_FUNCTIONS = "'public.fn_be2_store_entity_evidence(uuid,jsonb)','public.fn_be2_seal_result_set(uuid,text,text)',"
        + "'public.fn_be2_store_parse_result(uuid,jsonb,jsonb,text)','public.fn_be2_apply_parse_selection(uuid,uuid)',"
        + "'public.fn_be2_record_parse_outcome(uuid,uuid,text)','public.fn_be2_set_evidence_availability(uuid,text,text)',"
        // 159 구조화 호출 원장: 실행기는 아래 함수로만 기록한다.
        + "'public.fn_be2_prepare_structuring_call(uuid,uuid,text,text,text,text,bytea,text,integer,integer)',"
        + "'public.fn_be2_mark_structuring_call_sending(uuid,uuid)','public.fn_be2_close_structuring_call_not_sent(uuid,uuid,text)',"
        + "'public.fn_be2_record_structuring_call_result(uuid,uuid,text,integer,bytea,bigint,boolean,text,text,boolean,text,text,integer,integer)',"
        + "'public.fn_be2_reclaim_structuring_attempt(uuid)','public.fn_be2_purge_structuring_call_bodies(timestamptz)'";
    /** BE2 소유자 전용 함수: 앱 역할의 실행을 허용하지 않는다. */
    static final String BE2_OWNER_ONLY_FUNCTIONS = "'public.fn_be2_approve_structuring_retry(uuid,uuid,text)',"
        + "'public.fn_be2_lock_structuring_run(uuid,uuid)',"
        // 운영자 단회 복구(4번째 시도): 앱이 스스로 허용할 수 없다.
        + "'public.fn_be2_approve_structuring_recovery(uuid,uuid,text)'";
    /** 006 문서: 앱은 SELECT/INSERT/DELETE와 extraction_status 외 컬럼 UPDATE를 유지한다. 해당 상태는 파싱 선택 함수만 바꾼다. */
    static final String BE2_COLUMN_RESTRICTED_TABLES = "'document'";
    /**
     * 약관·동의 이력 제한: 144 policy_document_versions는 앱이 SELECT만 한다(버전은 Flyway로만 들어온다). 145
     * user_consent_events는 SELECT와 INSERT만 한다(동의 이력은 추가 전용). 054 company_profile_revision_values와
     * 056 company_profile_revision_evidence도 추가 전용이다(056은 fn_be1_purge_profile_evidence로만 비운다). 이 목록은
     * after-migration-grants.sql의 {@code be1_select_only_tables}·{@code be1_append_only_tables}와 같게 둔다.
     * be1_gms_usage_events(기업 문서 추출의 GMS 사용 원장)도 추가 전용이다. 보관 기간이 지난 145 동의 이력과
     * 141 운영자 감사 로그는 소유자 함수 fn_be1_purge_expired_retention으로만 지우므로 앱에는 145 DELETE 권한이 없다
     * (권한 부여와 검사는 after-migration-grants.sql에서 한다).
     */
    static final String BE1_SELECT_ONLY_TABLES = "'policy_document_versions'";
    static final String BE1_APPEND_ONLY_TABLES = "'user_consent_events','company_profile_revision_values',"
        + "'company_profile_revision_evidence','be1_gms_usage_events'";
    static final String[] BE2_RESTRICT_CALLS = {
        "fn_be2_restrict_entity_evidence_privileges('sai42_app')", "fn_be2_restrict_parse_privileges('sai42_app')",
        "fn_be2_restrict_structuring_call_privileges('sai42_app')"};

    public static void main(String[] args) throws Exception {
        String url = System.getenv("PG_JDBC_URL");
        String password = System.getenv("FLYWAY_PASSWORD");
        // 이관 전에 권한 스크립트 목록을 대조해, 목록 불일치로 DB가 일부만 반영되는 일을 막는다.
        String grants = Files.readString(Path.of("/ops/after-migration-grants.sql"));
        requireSameList("be3_tables", BE3_INACTIVE_TABLES, grants);
        requireSameList("be3_views", BE3_INACTIVE_VIEWS, grants);
        requireSameList("be3_functions", BE3_INACTIVE_FUNCTIONS, grants);
        requireSameList("be3_read_only_tables", BE3_READ_ONLY_TABLES, grants);
        requireSameList("be3_read_only_views", BE3_READ_ONLY_VIEWS, grants);
        requireSameList("be3_read_only_functions", BE3_READ_ONLY_FUNCTIONS, grants);
        requireSubset("BE3_READ_ONLY_TABLES", BE3_READ_ONLY_TABLES, BE3_INACTIVE_TABLES);
        requireSubset("BE3_READ_ONLY_VIEWS", BE3_READ_ONLY_VIEWS, BE3_INACTIVE_VIEWS);
        requireSubset("BE3_READ_ONLY_FUNCTIONS", BE3_READ_ONLY_FUNCTIONS, BE3_INACTIVE_FUNCTIONS);
        requireSameList("be2_function_only_tables", BE2_FUNCTION_ONLY_TABLES, grants);
        requireSameList("be1_select_only_tables", BE1_SELECT_ONLY_TABLES, grants);
        requireSameList("be1_append_only_tables", BE1_APPEND_ONLY_TABLES, grants);
        for (String call : BE2_RESTRICT_CALLS)
            if (!grants.contains(call)) throw new IllegalStateException("after-migration-grants.sql does not call " + call);
        try (Connection connection = DriverManager.getConnection(url, "sai42_migrator", password)) {
            try (var statement = connection.createStatement()) {
                ResultSet history = statement.executeQuery("SELECT to_regclass('public.flyway_schema_history') IS NOT NULL");
                history.next();
                if (!history.getBoolean(1)) {
                    ResultSet objects = statement.executeQuery("SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname NOT LIKE 'pg_%' AND n.nspname <> 'information_schema'");
                    objects.next();
                    if (objects.getInt(1) != 0) throw new IllegalStateException("Existing objects without Flyway history; migration stopped");
                }
            }
        }
        Flyway flyway = Flyway.configure().dataSource(url, "sai42_migrator", password)
            .locations("filesystem:/workspace/src/main/resources/db/migration")
            .defaultSchema("public").schemas("public").cleanDisabled(true).baselineOnMigrate(false)
            .outOfOrder(false).validateMigrationNaming(true).load();
        var migrated = flyway.migrate();
        flyway.validate();
        try (Connection connection = DriverManager.getConnection(url, "sai42_migrator", password)) {
            connection.setAutoCommit(false);
            try (var statement = connection.createStatement()) {
                statement.execute(grants);
            }
            connection.commit();
        }
        try (Connection app = DriverManager.getConnection(url, "sai42_app", System.getenv("DB_PASSWORD"))) {
            app.setReadOnly(true);
            try (var statement = app.createStatement()) {
                ResultSet invalid = statement.executeQuery("SELECT has_schema_privilege(current_user,'public','CREATE') OR pg_has_role(current_user,'sai42_migrator','MEMBER') OR has_table_privilege(current_user,'public.flyway_schema_history','INSERT') OR has_table_privilege(current_user,'public.flyway_schema_history','UPDATE') OR has_table_privilege(current_user,'public.flyway_schema_history','DELETE')");
                invalid.next();
                if (invalid.getBoolean(1)) throw new IllegalStateException("App privilege isolation failed");
                ResultSet missing = statement.executeQuery("SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname='public' AND c.relkind IN ('r','p') AND c.relowner='sai42_migrator'::regrole AND c.relname <> 'flyway_schema_history' AND c.relname NOT IN (" + BE3_INACTIVE_TABLES + ") AND c.relname NOT IN (" + BE2_FUNCTION_ONLY_TABLES + "," + BE2_COLUMN_RESTRICTED_TABLES + "," + BE1_SELECT_ONLY_TABLES + "," + BE1_APPEND_ONLY_TABLES + ") AND NOT (has_table_privilege(current_user,c.oid,'SELECT') AND has_table_privilege(current_user,c.oid,'INSERT') AND has_table_privilege(current_user,c.oid,'UPDATE') AND has_table_privilege(current_user,c.oid,'DELETE'))");
                missing.next();
                if (missing.getInt(1) != 0) throw new IllegalStateException("Business grants missing");
                // BE3 미활성 객체는 앱 접근을 차단하며, 조회 단계 객체의 SELECT만 예외로 허용한다.
                ResultSet be3Open = statement.executeQuery(be3InactiveObjectCheckSql());
                be3Open.next();
                if (be3Open.getInt(1) != 0) throw new IllegalStateException("BE3 inactive tables/views are accessible to the app role");
                ResultSet be3Read = statement.executeQuery(be3ReadOnlyCheckSql());
                be3Read.next();
                if (be3Read.getInt("readable") != names(BE3_READ_ONLY_TABLES).size() + names(BE3_READ_ONLY_VIEWS).size()
                    || be3Read.getInt("functions_missing") != 0)
                    throw new IllegalStateException("BE3 read stage objects are not readable by the app role");
                ResultSet be3Exec = statement.executeQuery("SELECT count(*) FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace WHERE n.nspname='public' AND p.proname IN (" + BE3_INACTIVE_FUNCTIONS + ") AND p.proname NOT IN (" + BE3_READ_ONLY_FUNCTIONS + ") AND has_function_privilege(current_user,p.oid,'EXECUTE')");
                be3Exec.next();
                if (be3Exec.getInt(1) != 0) throw new IllegalStateException("BE3 inactive functions are executable by the app role");
                // BE2 함수 전용 쓰기 객체는 존재해야 하며, SELECT와 지정 함수에 의한 쓰기만 허용한다.
                ResultSet be2Tables = statement.executeQuery(be2FunctionOnlyTableCheckSql());
                be2Tables.next();
                if (be2Tables.getInt("present") != names(BE2_FUNCTION_ONLY_TABLES).size() || be2Tables.getInt("not_select_only") != 0)
                    throw new IllegalStateException("BE2 function-only tables are not SELECT-only for the app role");
                ResultSet be2Exec = statement.executeQuery(be2FunctionOnlyExecuteCheckSql());
                be2Exec.next();
                if (be2Exec.getInt(1) != 0) throw new IllegalStateException("BE2 function-only write functions are not executable by the app role");
                ResultSet be2OwnerOnly = statement.executeQuery(be2OwnerOnlyExecuteCheckSql());
                be2OwnerOnly.next();
                if (be2OwnerOnly.getInt(1) != 0) throw new IllegalStateException("BE2 owner-only functions are executable by the app role");
                ResultSet be2Document = statement.executeQuery(be2DocumentCheckSql());
                be2Document.next();
                if (!be2Document.getBoolean(1)) throw new IllegalStateException("BE2 document privileges are not as expected for the app role");
                ResultSet be1Restricted = statement.executeQuery(be1RestrictedTableCheckSql());
                be1Restricted.next();
                if (be1Restricted.getInt("present") != names(BE1_SELECT_ONLY_TABLES).size() + names(BE1_APPEND_ONLY_TABLES).size()
                    || be1Restricted.getInt("unexpected") != 0)
                    throw new IllegalStateException("BE1 restricted tables do not have the expected app privileges");
                System.out.println("APP_PRIVILEGE_CHECK passed");
            }
        }
        System.out.println("MIGRATION_SUCCESS applied=" + migrated.migrationsExecuted);
    }

    /**
     * 앱 역할로 실행한다. BE3 미활성 표·뷰 중 표 또는 컬럼 단위 쓰기 권한이 있거나,
     * 조회 단계 목록 밖인데 SELECT가 허용된 객체 수를 반환한다.
     */
    static String be3InactiveObjectCheckSql() {
        return "SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname='public' AND c.relkind IN ('r','p','v') "
            + "AND c.relname IN (" + BE3_INACTIVE_TABLES + "," + BE3_INACTIVE_VIEWS + ") AND ("
            + "(has_table_privilege(current_user,c.oid,'SELECT') AND c.relname NOT IN (" + BE3_READ_ONLY_TABLES + "," + BE3_READ_ONLY_VIEWS + ")) "
            + "OR has_table_privilege(current_user,c.oid,'INSERT') OR has_table_privilege(current_user,c.oid,'UPDATE') "
            + "OR has_table_privilege(current_user,c.oid,'DELETE') OR has_table_privilege(current_user,c.oid,'TRUNCATE') "
            + "OR has_any_column_privilege(current_user,c.oid,'INSERT') OR has_any_column_privilege(current_user,c.oid,'UPDATE'))";
    }

    /** 앱 역할로 실행한다. {@code readable}은 SELECT 가능한 조회 단계 표·뷰 수, {@code functions_missing}은 실행 불가한 조회 함수 수다. */
    static String be3ReadOnlyCheckSql() {
        return "SELECT (SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname='public' "
            + "AND c.relkind IN ('r','p','v') AND c.relname IN (" + BE3_READ_ONLY_TABLES + "," + BE3_READ_ONLY_VIEWS + ") "
            + "AND has_table_privilege(current_user,c.oid,'SELECT')) AS readable, "
            + "(SELECT count(*) FROM unnest(ARRAY[" + BE3_READ_ONLY_FUNCTIONS + "]::text[]) f(name) WHERE NOT EXISTS ("
            + "SELECT FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace WHERE n.nspname='public' AND p.proname=f.name "
            + "AND has_function_privilege(current_user,p.oid,'EXECUTE'))) AS functions_missing";
    }

    /** 앱 역할로 실행한다. {@code present}는 존재하는 대상 표 수, {@code not_select_only}는 권한이 SELECT 전용이 아닌 표 수다. */
    static String be2FunctionOnlyTableCheckSql() {
        return "SELECT count(*) AS present, count(*) FILTER (WHERE NOT has_table_privilege(current_user,c.oid,'SELECT') "
            + "OR has_table_privilege(current_user,c.oid,'INSERT') OR has_table_privilege(current_user,c.oid,'UPDATE') "
            + "OR has_table_privilege(current_user,c.oid,'DELETE') OR has_table_privilege(current_user,c.oid,'TRUNCATE') "
            // has_table_privilege는 직접 또는 다른 역할에서 상속한 컬럼 단위 INSERT/UPDATE 권한을 확인하지 못한다.
            + "OR has_any_column_privilege(current_user,c.oid,'INSERT') OR has_any_column_privilege(current_user,c.oid,'UPDATE')) AS not_select_only "
            + "FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname='public' AND c.relkind IN ('r','p') "
            + "AND c.relname IN (" + BE2_FUNCTION_ONLY_TABLES + ")";
    }

    /**
     * 앱 역할로 실행한다. {@code present}는 BE1 제한 대상 테이블 중 발견된 수, {@code unexpected}는 그중 권한이 SELECT만(144) 또는
     * SELECT + INSERT만(145)과 다른 수다. 컬럼 단위 INSERT/UPDATE(직접 부여·상속)도 쓰기로 센다.
     */
    static String be1RestrictedTableCheckSql() {
        return "SELECT count(*) AS present, count(*) FILTER (WHERE NOT has_table_privilege(current_user,c.oid,'SELECT') "
            + "OR has_table_privilege(current_user,c.oid,'INSERT') <> (c.relname IN (" + BE1_APPEND_ONLY_TABLES + ")) "
            + "OR (c.relname IN (" + BE1_SELECT_ONLY_TABLES + ") AND has_any_column_privilege(current_user,c.oid,'INSERT')) "
            + "OR has_table_privilege(current_user,c.oid,'UPDATE') OR has_any_column_privilege(current_user,c.oid,'UPDATE') "
            + "OR has_table_privilege(current_user,c.oid,'DELETE') "
            + "OR has_table_privilege(current_user,c.oid,'TRUNCATE')) AS unexpected "
            + "FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname='public' AND c.relkind IN ('r','p') "
            + "AND c.relname IN (" + BE1_SELECT_ONLY_TABLES + "," + BE1_APPEND_ONLY_TABLES + ")";
    }

    /** 앱 역할로 실행한다. 006 문서가 SELECT/INSERT와 extraction_status 외 컬럼 UPDATE를 유지하면 참이다. */
    static String be2DocumentCheckSql() {
        return "SELECT has_table_privilege(current_user,'public.document','SELECT') AND has_table_privilege(current_user,'public.document','INSERT') "
            + "AND has_column_privilege(current_user,'public.document','download_status','UPDATE') "
            + "AND NOT has_column_privilege(current_user,'public.document','extraction_status','UPDATE')";
    }

    /** 앱 역할로 실행한다. 지정한 쓰기 함수 중 없거나 실행할 수 없는 함수 수를 반환한다. */
    static String be2FunctionOnlyExecuteCheckSql() {
        return "SELECT count(*) FROM unnest(ARRAY[" + BE2_FUNCTION_ONLY_FUNCTIONS + "]::text[]) f(signature) "
            + "WHERE to_regprocedure(f.signature) IS NULL OR NOT has_function_privilege(current_user,to_regprocedure(f.signature),'EXECUTE')";
    }

    /** 앱 역할로 실행한다. BE2 소유자 전용 함수 중 없거나 앱이 잘못 실행할 수 있는 함수 수를 반환한다. */
    static String be2OwnerOnlyExecuteCheckSql() {
        return "SELECT count(*) FROM unnest(ARRAY[" + BE2_OWNER_ONLY_FUNCTIONS + "]::text[]) f(signature) "
            + "WHERE to_regprocedure(f.signature) IS NULL OR has_function_privilege(current_user,to_regprocedure(f.signature),'EXECUTE')";
    }

    /** {@code 'a','b'} 형태의 Java 상수 목록에서 이름을 읽는다. 중복 이름이 있으면 거절한다. */
    static java.util.List<String> names(String quotedList) {
        var names = new java.util.ArrayList<String>();
        var matcher = java.util.regex.Pattern.compile("'([A-Za-z0-9_]+)'").matcher(quotedList);
        while (matcher.find()) names.add(matcher.group(1));
        return names;
    }

    /** {@code subsetList}의 모든 이름이 {@code supersetList}에 포함돼야 한다. */
    static void requireSubset(String name, String subsetList, String supersetList) {
        var extra = new java.util.TreeSet<>(names(subsetList));
        extra.removeAll(names(supersetList));
        if (!extra.isEmpty()) throw new IllegalStateException(name + " has names outside the BE3 inactive list: " + extra);
    }

    /**
     * 권한 스크립트에서 {@code <arrayName> CONSTANT text[] := ARRAY[...]} 선언을 읽어
     * Java 상수와 이름이 정확히 같은지 확인한다. 양쪽 모두 누락·추가·중복을 허용하지 않는다.
     */
    static void requireSameList(String arrayName, String javaList, String grants) {
        var declaration = java.util.regex.Pattern.compile(arrayName + "\\s+CONSTANT\\s+text\\[\\]\\s*:=\\s*ARRAY\\[(.*?)\\];", java.util.regex.Pattern.DOTALL)
            .matcher(grants);
        if (!declaration.find()) throw new IllegalStateException("after-migration-grants.sql lacks array " + arrayName);
        String body = declaration.group(1);
        // 주석 처리된 원소('x', -- 또는 /* 'x', */)도 이름 패턴에 걸리므로,
        // 배열 안의 주석은 건너뛰어 해석하지 않고 모두 거절한다.
        if (body.contains("--") || body.contains("/*") || body.contains("*/"))
            throw new IllegalStateException("BE3 inactive object list " + arrayName + " contains a comment inside ARRAY[...]; remove it");
        var sql = names(body);
        var java = names(javaList);
        var sqlSet = new java.util.TreeSet<>(sql);
        var javaSet = new java.util.TreeSet<>(java);
        if (sqlSet.size() != sql.size() || javaSet.size() != java.size())
            throw new IllegalStateException("BE3 inactive object list " + arrayName + " has duplicates");
        var missingInSql = new java.util.TreeSet<>(javaSet); missingInSql.removeAll(sqlSet);
        var extraInSql = new java.util.TreeSet<>(sqlSet); extraInSql.removeAll(javaSet);
        if (!missingInSql.isEmpty() || !extraInSql.isEmpty())
            throw new IllegalStateException("BE3 inactive object list " + arrayName + " differs: missingInSql=" + missingInSql + " extraInSql=" + extraInSql);
    }
}

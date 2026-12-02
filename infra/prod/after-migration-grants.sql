-- Flyway 성공 후 앱 트래픽을 받기 전에 sai42_migrator로 실행한다.
-- 이관 역할이 소유한 업무 객체에만 권한을 부여하며 Flyway 이력 표는 제외한다.
--
-- BE3 미활성 객체: 1단계 표·뷰·함수와 LLM 원장은 설치하되,
-- BE3 2단계 활성화 전에는 sai42_app 접근을 차단한다. 활성화는 운영 절차에 따라
-- sp_configure_be3_runtime_role / sp_configure_be3_llm_runtime_roles로 수행한다.
-- 아래 일괄 권한 부여에서 제외하고 다시 차단한다. 목록은 Migrate.java와 동일하게 유지한다.
-- 출처: Backend_/sai42/src/main/resources/db/be3-phase1-objects.tsv + docs/BE3/BE3_LLM_PHASE2.md.
-- BE3 조회 단계에서는 차단 후 be3_read_only_*의 SELECT만 허용한다(아래 참조).
DO $$
DECLARE
    item record;
    -- V202611171000_03의 BE3 원문 추출 모드: notice_llm_extractions는 공고 단위 GMS 추출 행을 저장한다.
    -- v_be3_* 뷰는 BE2 010/012/011 행과 추출 항목을 결합한다. security_invoker 뷰와 달리 소유자 권한으로 실행하여
    -- 앱이 지정한 컬럼만 읽게 하며, 관련 함수는 3개다. fn_be3_check_finalization_inputs는
    -- 최종화 진입점으로 유지하고, 기존 BE2 채택 검사 본문은 fn_be3_check_adopted_finalization_inputs로 보존한다.
    be3_tables CONSTANT text[] := ARRAY[
        'quality_policies', 'company_opportunity_analyses', 'eligibility_results', 'requirement_results',
        'evaluation_preparation_results', 'analysis_evidence_links', 'analysis_filter_results', 'analysis_jobs',
        'analysis_job_items', 'analysis_job_dispatches', 'analysis_invalidations', 'current_recommendations',
        'recommendation_changes', 'analysis_llm_ledger', 'analysis_correction_observations', 'notice_llm_extractions'];
    be3_views CONSTANT text[] := ARRAY['v_operational_readiness', 'v_analysis_identity', 'v_current_recommendation_detail',
        'v_be3_eligibility_rule', 'v_be3_evaluation_criterion', 'v_be3_requirement'];
    be3_functions CONSTANT text[] := ARRAY[
        'fn_be3_analysis_guard', 'fn_be3_analysis_version_guard', 'fn_be3_append_only', 'fn_be3_application_context_hash',
        'fn_be3_change_scope_guard', 'fn_be3_check_json_api_refs', 'fn_be3_combine_judgments', 'fn_be3_dispatch_guard',
        'fn_be3_evidence_matches_invalidation', 'fn_be3_has_active_admin_candidate', 'fn_be3_invalidation_guard',
        'fn_be3_invalidation_lock_targets', 'fn_be3_invalidation_targets', 'fn_be3_is_table_owner', 'fn_be3_item_guard',
        'fn_be3_job_guard', 'fn_be3_json_refs_guard', 'fn_be3_llm_analysis_guard', 'fn_be3_llm_guard',
        'fn_be3_llm_invalidation_targets', 'fn_be3_llm_keys', 'fn_be3_llm_limits', 'fn_be3_llm_lock_analysis',
        'fn_be3_llm_request_lock', 'fn_be3_llm_role_allowed', 'fn_be3_llm_scoring_valid', 'fn_be3_llm_sha',
        'fn_be3_llm_sources_usable', 'fn_be3_lock_dispatch_id', 'fn_be3_lock_invalidation_id', 'fn_be3_lock_job_queue_key',
        'fn_be3_lock_revision_chain', 'fn_be3_normalize_application_context', 'fn_be3_pointer_change_logged',
        'fn_be3_pointer_guard', 'fn_be3_profile_evidence_usable', 'fn_be3_quality_policy_immutable', 'fn_be3_refresh_job_counts',
        'fn_be3_result_guard', 'fn_be3_rule_judgment', 'fn_be3_touch_updated_at', 'fn_check_application_context_json',
        'fn_check_model_output_json', 'fn_check_quality_decision_json', 'fn_check_result_summary_json',
        'fn_lock_company_opportunity_basis', 'fn_quality_policy', 'sp_accept_reanalysis_request', 'sp_be3_llm_purge',
        'sp_be3_llm_read_call', 'sp_be3_llm_read_plan', 'sp_be3_llm_record_call', 'sp_be3_llm_register_plan',
        'sp_check_be3_llm_runtime_role', 'sp_configure_be3_llm_runtime_roles', 'sp_configure_be3_runtime_role',
        'sp_invalidate_analyses', 'sp_block_recommendations', 'fn_be3_guard_abandoned_profile', 'fn_be3_block_reason_code', 'sp_be3_observe_correction_draft',
        'sp_finalize_analysis', 'fn_be3_check_finalization_inputs',
        'sp_be3_requeue_expired_analysis_item', 'sp_configure_be3_item_recovery_role', 'sp_be3_postpone_analysis_item',
        'sp_be3_hold_analysis_item_for_operator', 'sp_be3_release_operator_held_analysis_item', 'fn_be3_adopted_output',
        'fn_be3_notice_extraction_guard', 'fn_be3_notice_extraction_input', 'fn_be3_check_adopted_finalization_inputs'];
    -- BE3 조회 단계(BE3 결정·인프라 합의): 접수·워커 활성화 전에는 조회 API 5개
    -- (8.1 목록·분석 상세·요약 일괄 조회·작업 상태·변경 이력)에 필요한 읽기만 허용한다.
    -- security_invoker 뷰가 참조하는 원본 표와 읽기 전용 STABLE 함수 fn_quality_policy도 포함한다.
    -- 각 이름은 be3_tables/be3_views/be3_functions에도 있어야 한다. INSERT/UPDATE/DELETE·시퀀스·다른 BE3 함수는 허용하지 않는다.
    -- 목록은 Migrate.java의 BE3_READ_ONLY_*와 동일하게 유지한다.
    be3_read_only_tables CONSTANT text[] := ARRAY[
        'quality_policies', 'company_opportunity_analyses', 'eligibility_results', 'requirement_results',
        'evaluation_preparation_results', 'analysis_evidence_links', 'analysis_jobs', 'analysis_job_items',
        'analysis_invalidations', 'current_recommendations', 'recommendation_changes'];
    be3_read_only_views CONSTANT text[] := ARRAY['v_operational_readiness', 'v_analysis_identity', 'v_current_recommendation_detail',
        'v_be3_eligibility_rule', 'v_be3_evaluation_criterion', 'v_be3_requirement'];
    be3_read_only_functions CONSTANT text[] := ARRAY['fn_quality_policy'];
    -- BE2 함수 전용 쓰기 객체: 아래 일괄 권한 부여로 열린 직접 DML 권한을
    -- fn_be2_restrict_*_privileges로 회수하고, SELECT와 해당 SECURITY DEFINER 함수의 EXECUTE만 남긴다.
    -- 목록은 Migrate.java의 BE2_FUNCTION_ONLY_TABLES와 동일하게 유지한다.
    -- 159 구조화 호출 원장·재시도 승인 표는 앱에 SELECT만 허용한다. 원장 쓰기는
    -- 지정 함수로만 수행하며, 재시도 승인 함수는 앱이 실행할 수 없어야 한다.
    be2_function_only_tables CONSTANT text[] := ARRAY['entity_evidence', 'notice_document_parse_result', 'notice_document_parse_body',
        'notice_parse_block', 'notice_document_current_parse', 'evidence_span', 'notice_structuring_call',
        'notice_structuring_retry_approval'];
    -- 144 약관 버전은 Flyway로만 추가되므로 앱은 SELECT만 한다.
    -- 145 동의 이력은 추가 전용이므로 앱은 SELECT와 INSERT만 한다. Migrate.java의 목록과 같게 둔다.
    -- 054·056 확정된 프로필 값·근거도 추가 전용이다. 기업 정리 작업은 소유자 함수 fn_be1_purge_profile_evidence로만
    -- 056을 비운다(아래에서 실행 권한을 부여한다).
    be1_select_only_tables CONSTANT text[] := ARRAY['policy_document_versions'];
    -- be1_gms_usage_events GMS 사용 원장은 추가 전용이다(예약 행 하나, 이어서 결과 행 하나).
    be1_append_only_tables CONSTANT text[] := ARRAY['user_consent_events', 'company_profile_revision_values',
        'company_profile_revision_evidence', 'be1_gms_usage_events'];
    open_count integer;
BEGIN
    IF current_user <> 'sai42_migrator' OR current_database() <> 'sai42' THEN
        RAISE EXCEPTION 'Expected sai42_migrator on sai42';
    END IF;
    FOR item IN
        SELECT n.nspname, c.relname
        FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
        WHERE n.nspname='public' AND c.relkind IN ('r','p')
          AND c.relowner=current_user::regrole
          AND c.relname <> 'flyway_schema_history'
          AND NOT (c.relname = ANY(be3_tables))
    LOOP
        EXECUTE format('GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE %I.%I TO sai42_app', item.nspname, item.relname);
    END LOOP;
    FOR item IN
        SELECT DISTINCT ns.nspname, seq.relname
        FROM pg_class seq JOIN pg_namespace ns ON ns.oid=seq.relnamespace
        JOIN pg_depend d ON d.classid='pg_class'::regclass AND d.objid=seq.oid
          AND d.refclassid='pg_class'::regclass AND d.deptype IN ('a','i')
        JOIN pg_class tbl ON tbl.oid=d.refobjid
        JOIN pg_namespace nt ON nt.oid=tbl.relnamespace
        WHERE seq.relkind='S' AND ns.nspname='public' AND nt.nspname='public'
          AND seq.relowner=current_user::regrole AND tbl.relowner=current_user::regrole
          AND tbl.relname <> 'flyway_schema_history'
          AND NOT (tbl.relname = ANY(be3_tables))
    LOOP
        EXECUTE format('GRANT USAGE, SELECT ON SEQUENCE %I.%I TO sai42_app', item.nspname, item.relname);
    END LOOP;
    IF to_regclass('public.flyway_schema_history') IS NOT NULL THEN
        REVOKE ALL PRIVILEGES ON TABLE public.flyway_schema_history FROM sai42_app;
    END IF;

    -- BE2 013 entity_evidence: 일괄 부여로 열린 직접 DML 권한을 다시 회수한다(함수 정의: V202611091200_02).
    IF to_regprocedure('public.fn_be2_restrict_entity_evidence_privileges(name)') IS NULL THEN
        RAISE EXCEPTION 'BE2 entity_evidence privilege function is missing';
    END IF;
    PERFORM public.fn_be2_restrict_entity_evidence_privileges('sai42_app');
    -- BE2 파싱 저장소(V202611052030_02): 파싱 표와 009는 SELECT만, 006은 extraction_status 외 컬럼 UPDATE를 허용한다.
    IF to_regprocedure('public.fn_be2_restrict_parse_privileges(name)') IS NULL THEN
        RAISE EXCEPTION 'BE2 parse privilege function is missing';
    END IF;
    PERFORM public.fn_be2_restrict_parse_privileges('sai42_app');
    -- BE2 OCR 단위 확인(V202611141600_02): 추가 전용 기록은 SELECT만 허용하고 확인 함수로만 쓴다.
    IF to_regprocedure('public.fn_be2_restrict_ocr_confirmation_privileges(name)') IS NULL THEN
        RAISE EXCEPTION 'BE2 OCR confirmation privilege function is missing';
    END IF;
    PERFORM public.fn_be2_restrict_ocr_confirmation_privileges('sai42_app');
    IF has_table_privilege('sai42_app', 'public.notice_parse_unit_confirmation', 'INSERT')
       OR has_table_privilege('sai42_app', 'public.notice_parse_unit_confirmation', 'UPDATE')
       OR has_table_privilege('sai42_app', 'public.notice_parse_unit_confirmation', 'DELETE')
       OR NOT has_function_privilege('sai42_app', 'public.fn_be2_confirm_ocr_unit(uuid,uuid,text,uuid,text)', 'EXECUTE') THEN
        RAISE EXCEPTION 'BE2 OCR confirmation privileges are not restricted for sai42_app';
    END IF;
    -- BE2 159 구조화 호출 원장(V202611110910_02, V202611111600_02): 원장·승인 표는 SELECT만,
    -- 원장 쓰기 함수는 EXECUTE를 허용한다. 재시도 승인 함수는 소유자 전용이므로 앱의 EXECUTE를 허용하지 않는다.
    IF to_regprocedure('public.fn_be2_restrict_structuring_call_privileges(name)') IS NULL THEN
        RAISE EXCEPTION 'BE2 structuring call privilege function is missing';
    END IF;
    PERFORM public.fn_be2_restrict_structuring_call_privileges('sai42_app');

    -- BE1 144 약관 버전(SELECT만)과 145 동의 이력(SELECT + INSERT): 공통 grant가 열어 둔 권한을 다시 닫는다.
    FOR item IN
        SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
        WHERE n.nspname='public' AND c.relkind IN ('r','p') AND c.relname = ANY(be1_select_only_tables)
    LOOP
        EXECUTE format('REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON TABLE public.%I FROM sai42_app', item.relname);
    END LOOP;
    FOR item IN
        SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
        WHERE n.nspname='public' AND c.relkind IN ('r','p') AND c.relname = ANY(be1_append_only_tables)
    LOOP
        EXECUTE format('REVOKE UPDATE, DELETE, TRUNCATE ON TABLE public.%I FROM sai42_app', item.relname);
    END LOOP;
    GRANT EXECUTE ON FUNCTION public.fn_be1_purge_profile_evidence(uuid, uuid[]) TO sai42_app;
    -- 보관 기간이 지난 145 동의 이력·141 운영자 감사 로그는 이 소유자 함수로만 지운다.
    GRANT EXECUTE ON FUNCTION public.fn_be1_purge_expired_retention(integer) TO sai42_app;

    -- BE3 미활성 객체: 기본 ACL이나 이전 실행이 열어 둔 권한을 다시 회수하고 검증한다.
    FOR item IN
        SELECT c.relname, c.relkind
        FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
        WHERE n.nspname='public' AND c.relkind IN ('r','p','v') AND c.relname = ANY(be3_tables || be3_views)
    LOOP
        EXECUTE format('REVOKE ALL PRIVILEGES ON TABLE public.%I FROM sai42_app, PUBLIC', item.relname);
    END LOOP;
    FOR item IN
        SELECT DISTINCT seq.relname
        FROM pg_class seq JOIN pg_depend d ON d.classid='pg_class'::regclass AND d.objid=seq.oid
          AND d.refclassid='pg_class'::regclass AND d.deptype IN ('a','i')
        JOIN pg_class tbl ON tbl.oid=d.refobjid JOIN pg_namespace nt ON nt.oid=tbl.relnamespace
        WHERE seq.relkind='S' AND nt.nspname='public' AND tbl.relname = ANY(be3_tables)
    LOOP
        EXECUTE format('REVOKE ALL PRIVILEGES ON SEQUENCE public.%I FROM sai42_app, PUBLIC', item.relname);
    END LOOP;
    FOR item IN
        SELECT p.oid::regprocedure AS signature
        FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
        WHERE n.nspname='public' AND p.proname = ANY(be3_functions)
    LOOP
        EXECUTE format('REVOKE ALL ON FUNCTION %s FROM sai42_app, PUBLIC', item.signature);
    END LOOP;

    -- BE3 조회 단계: 읽기 전용 목록이 미활성 목록의 부분집합인지 확인하고 SELECT(조회 함수는 EXECUTE)만 부여한다.
    IF NOT (be3_read_only_tables <@ be3_tables AND be3_read_only_views <@ be3_views AND be3_read_only_functions <@ be3_functions) THEN
        RAISE EXCEPTION 'BE3 read-only lists must be subsets of the BE3 inactive lists';
    END IF;
    FOR item IN
        SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
        WHERE n.nspname='public' AND c.relkind IN ('r','p','v') AND c.relname = ANY(be3_read_only_tables || be3_read_only_views)
    LOOP
        EXECUTE format('GRANT SELECT ON TABLE public.%I TO sai42_app', item.relname);
    END LOOP;
    FOR item IN
        SELECT p.oid::regprocedure AS signature FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
        WHERE n.nspname='public' AND p.proname = ANY(be3_read_only_functions)
    LOOP
        EXECUTE format('GRANT EXECUTE ON FUNCTION %s TO sai42_app', item.signature);
    END LOOP;

    -- 다른 BE3 객체는 차단하고 조회 객체에는 SELECT만 허용한다. 컬럼 단위 권한도 쓰기로 판정한다.
    SELECT count(*) INTO open_count
    FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
    WHERE n.nspname='public' AND c.relkind IN ('r','p','v') AND c.relname = ANY(be3_tables || be3_views)
      AND ((has_table_privilege('sai42_app', c.oid, 'SELECT') AND NOT (c.relname = ANY(be3_read_only_tables || be3_read_only_views)))
           OR has_table_privilege('sai42_app', c.oid, 'INSERT')
           OR has_table_privilege('sai42_app', c.oid, 'UPDATE') OR has_table_privilege('sai42_app', c.oid, 'DELETE')
           OR has_table_privilege('sai42_app', c.oid, 'TRUNCATE')
           OR has_any_column_privilege('sai42_app', c.oid, 'INSERT') OR has_any_column_privilege('sai42_app', c.oid, 'UPDATE'));
    IF open_count > 0 THEN
        RAISE EXCEPTION 'BE3 inactive objects still accessible to sai42_app (tables/views: %)', open_count;
    END IF;
    SELECT count(*) INTO open_count
    FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
    WHERE n.nspname='public' AND c.relkind IN ('r','p','v') AND c.relname = ANY(be3_read_only_tables || be3_read_only_views)
      AND has_table_privilege('sai42_app', c.oid, 'SELECT');
    IF open_count <> cardinality(be3_read_only_tables) + cardinality(be3_read_only_views) THEN
        RAISE EXCEPTION 'BE3 read-only objects missing or not readable by sai42_app (% of %)', open_count,
            cardinality(be3_read_only_tables) + cardinality(be3_read_only_views);
    END IF;
    SELECT count(*) INTO open_count
    FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
    WHERE n.nspname='public' AND p.proname = ANY(be3_functions) AND NOT (p.proname = ANY(be3_read_only_functions))
      AND has_function_privilege('sai42_app', p.oid, 'EXECUTE');
    IF open_count > 0 THEN
        RAISE EXCEPTION 'BE3 inactive functions still executable by sai42_app (%)', open_count;
    END IF;
    IF EXISTS (SELECT FROM unnest(be3_read_only_functions) f(name) WHERE NOT EXISTS (
            SELECT FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
            WHERE n.nspname='public' AND p.proname=f.name AND has_function_privilege('sai42_app', p.oid, 'EXECUTE'))) THEN
        RAISE EXCEPTION 'BE3 read-only functions missing or not executable by sai42_app';
    END IF;

    -- BE2 함수 전용 쓰기 객체: 대상 표가 모두 존재하고 SELECT 전용이며, 쓰기 함수를 실행할 수 있어야 한다.
    SELECT count(*) INTO open_count
    FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
    WHERE n.nspname='public' AND c.relkind IN ('r','p') AND c.relname = ANY(be2_function_only_tables);
    IF open_count <> cardinality(be2_function_only_tables) THEN
        RAISE EXCEPTION 'BE2 function-only tables missing (% of %)', open_count, cardinality(be2_function_only_tables);
    END IF;
    SELECT count(*) INTO open_count
    FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
    WHERE n.nspname='public' AND c.relkind IN ('r','p') AND c.relname = ANY(be2_function_only_tables)
      AND (NOT has_table_privilege('sai42_app', c.oid, 'SELECT') OR has_table_privilege('sai42_app', c.oid, 'INSERT')
           OR has_table_privilege('sai42_app', c.oid, 'UPDATE') OR has_table_privilege('sai42_app', c.oid, 'DELETE')
           OR has_table_privilege('sai42_app', c.oid, 'TRUNCATE')
           -- has_table_privilege는 직접 또는 다른 역할에서 상속한 컬럼 단위 INSERT/UPDATE 권한을 확인하지 못한다.
           OR has_any_column_privilege('sai42_app', c.oid, 'INSERT')
           OR has_any_column_privilege('sai42_app', c.oid, 'UPDATE'));
    IF open_count > 0 THEN
        RAISE EXCEPTION 'BE2 function-only tables are not SELECT-only for sai42_app (%)', open_count;
    END IF;
    IF NOT has_function_privilege('sai42_app', 'public.fn_be2_store_entity_evidence(uuid,jsonb)', 'EXECUTE')
       OR NOT has_function_privilege('sai42_app', 'public.fn_be2_seal_result_set(uuid,text,text)', 'EXECUTE') THEN
        RAISE EXCEPTION 'BE2 entity_evidence write functions are not executable by sai42_app';
    END IF;
    IF NOT has_function_privilege('sai42_app', 'public.fn_be2_store_parse_result(uuid,jsonb,jsonb,text)', 'EXECUTE')
       OR NOT has_function_privilege('sai42_app', 'public.fn_be2_apply_parse_selection(uuid,uuid)', 'EXECUTE')
       OR NOT has_function_privilege('sai42_app', 'public.fn_be2_record_parse_outcome(uuid,uuid,text)', 'EXECUTE')
       OR NOT has_function_privilege('sai42_app', 'public.fn_be2_set_evidence_availability(uuid,text,text)', 'EXECUTE') THEN
        RAISE EXCEPTION 'BE2 parse store functions are not executable by sai42_app';
    END IF;
    IF NOT has_function_privilege('sai42_app', 'public.fn_be2_prepare_structuring_call(uuid,uuid,text,text,text,text,bytea,text,integer,integer)', 'EXECUTE')
       OR NOT has_function_privilege('sai42_app', 'public.fn_be2_mark_structuring_call_sending(uuid,uuid)', 'EXECUTE')
       OR NOT has_function_privilege('sai42_app', 'public.fn_be2_close_structuring_call_not_sent(uuid,uuid,text)', 'EXECUTE')
       OR NOT has_function_privilege('sai42_app', 'public.fn_be2_record_structuring_call_result(uuid,uuid,text,integer,bytea,bigint,boolean,text,text,boolean,text,text,integer,integer)', 'EXECUTE')
       OR NOT has_function_privilege('sai42_app', 'public.fn_be2_reclaim_structuring_attempt(uuid)', 'EXECUTE')
       OR NOT has_function_privilege('sai42_app', 'public.fn_be2_purge_structuring_call_bodies(timestamptz)', 'EXECUTE') THEN
        RAISE EXCEPTION 'BE2 structuring call ledger functions are not executable by sai42_app';
    END IF;
    IF has_function_privilege('sai42_app', 'public.fn_be2_approve_structuring_retry(uuid,uuid,text)', 'EXECUTE') THEN
        RAISE EXCEPTION 'BE2 structuring retry approval must not be executable by sai42_app';
    END IF;
    -- 운영자 단회 복구(4번째 시도)는 소유자·운영자 전용이며 앱은 실행할 수 없다.
    IF has_function_privilege('sai42_app', 'public.fn_be2_approve_structuring_recovery(uuid,uuid,text)', 'EXECUTE') THEN
        RAISE EXCEPTION 'BE2 structuring operator recovery must not be executable by sai42_app';
    END IF;
    -- 원장 함수 내부의 잠금 보조 함수는 앱이 직접 호출하지 않는다.
    IF has_function_privilege('sai42_app', 'public.fn_be2_lock_structuring_run(uuid,uuid)', 'EXECUTE') THEN
        RAISE EXCEPTION 'BE2 structuring run lock helper must not be executable by sai42_app';
    END IF;
    -- BE1 제한 테이블: 목록의 모든 테이블이 있고 권한이 정확히 의도한 대로인지 확인한다. 컬럼 단위 INSERT/UPDATE
    -- (직접 부여되거나 다른 역할에서 상속된 것)는 has_table_privilege로 보이지 않으므로 컬럼별로도 확인한다.
    SELECT count(*) INTO open_count
    FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
    WHERE n.nspname='public' AND c.relkind IN ('r','p')
      AND (c.relname = ANY(be1_select_only_tables) AND has_table_privilege('sai42_app', c.oid, 'SELECT')
           AND NOT has_table_privilege('sai42_app', c.oid, 'INSERT')
           AND NOT has_any_column_privilege('sai42_app', c.oid, 'INSERT')
        OR c.relname = ANY(be1_append_only_tables) AND has_table_privilege('sai42_app', c.oid, 'SELECT')
           AND has_table_privilege('sai42_app', c.oid, 'INSERT'))
      AND NOT has_table_privilege('sai42_app', c.oid, 'UPDATE') AND NOT has_any_column_privilege('sai42_app', c.oid, 'UPDATE')
      AND NOT has_table_privilege('sai42_app', c.oid, 'DELETE') AND NOT has_table_privilege('sai42_app', c.oid, 'TRUNCATE');
    IF open_count <> cardinality(be1_select_only_tables) + cardinality(be1_append_only_tables) THEN
        RAISE EXCEPTION 'BE1 restricted tables do not have the expected sai42_app privileges';
    END IF;
    IF NOT has_function_privilege('sai42_app', 'public.fn_be1_purge_profile_evidence(uuid,uuid[])', 'EXECUTE') THEN
        RAISE EXCEPTION 'BE1 profile evidence purge function is not executable by sai42_app';
    END IF;
    IF NOT has_function_privilege('sai42_app', 'public.fn_be1_purge_expired_retention(integer)', 'EXECUTE') THEN
        RAISE EXCEPTION 'BE1 retention purge function is not executable by sai42_app';
    END IF;
    -- 006 문서: 파싱 선택 함수가 관리하는 extraction_status 외의 모든 컬럼에 UPDATE를 허용한다.
    IF has_column_privilege('sai42_app', 'public.document', 'extraction_status', 'UPDATE')
       OR NOT has_column_privilege('sai42_app', 'public.document', 'download_status', 'UPDATE')
       OR NOT has_table_privilege('sai42_app', 'public.document', 'SELECT')
       OR NOT has_table_privilege('sai42_app', 'public.document', 'INSERT') THEN
        RAISE EXCEPTION 'BE2 document privileges are not as expected for sai42_app';
    END IF;
END
$$;

-- BE3 앱 런타임 역할 설정기 보강(11-11, 워커 개방 전 필수).
-- 번호: BE2 !400 V202611112100_02 뒤(MR !397 리뷰로 다시 매김, 구 V202611111720_03)
-- 문제: 설정기(sp_configure_be3_runtime_role)는 앱 코드가 직접 부르는 함수만 열었다. 그런데 BE3 표에 쓸 때 호출자 권한으로 실행되는
--       함수가 더 있다 — 트리거 함수 본문·CHECK 제약·기본값이 부르는 함수와, 열린 함수(SECURITY DEFINER가 아닌 것)가 다시 부르는 함수.
--       PostgreSQL은 식을 준비할 때 함수 실행 권한을 검사하므로 그 가지가 실행되지 않아도 거절된다.
--       그래서 앱 런타임 역할은 항목 점유(QUEUED → PROCESSING)·종료, 작업 갱신, 분석 초안·결과 저장에서 "permission denied for function"으로 막혔다.
--       DB 시험이 모두 소유자 계정으로 돌아 드러나지 않았다. 접수·워커가 꺼져 있어 운영 영향은 없었다.
-- 조치: 아래 10개 함수의 실행 권한을 설정기가 함께 연다. 모두 값을 검사·계산하거나 읽기만 하는 함수이고 SECURITY DEFINER가 아니라
--       호출자 권한으로 실행된다(앱이 원래 읽을 수 없는 표를 대신 읽어 주지 않는다). 쓰기 경계(게시·발송 원장·관측·LLM 원장)는 그대로 닫혀 있다.
--   fn_be3_application_context_hash          작업 표 가드가 신청 맥락 해시를 대조
--   fn_be3_check_json_api_refs               JSON 근거 참조 가드
--   fn_be3_evidence_matches_invalidation     무효화 대상 계산(fn_be3_invalidation_targets가 부름)
--   fn_be3_llm_keys                          JSON 키 집합 검사(fn_check_model_output_json이 부름)
--   fn_be3_llm_sources_usable                분석 표의 원장 가드가 참조
--   fn_be3_profile_evidence_usable           위 함수가 부름
--   fn_check_application_context_json        101·작업 표 CHECK 제약
--   fn_check_model_output_json               101 CHECK 제약
--   fn_check_quality_decision_json           101 CHECK 제약
--   fn_check_result_summary_json             101 CHECK 제약
-- 본문은 V202611111910_03의 설정기와 같고 함수 목록만 다르다. 누락을 다시 만들지 않도록
-- Be3RuntimeRoleFunctionClosureTest가 "역할이 쓰는 표·부르는 함수에서 호출자 권한으로 닿는 함수는 모두 실행 가능"을 검사한다.
-- 운영 권한 스크립트(after-migration-grants.sql)의 BE3 비활성 함수 목록은 바꾸지 않는다: 이 함수들은 이미 목록에 있고,
-- 개방 단계에서 설정기를 다시 실행하면 열린다(설정기 재실행은 개방 순서 3단계).

CREATE OR REPLACE FUNCTION sp_configure_be3_runtime_role(runtime_role name)
RETURNS void LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE principal record; owner_name name; table_name text; f record;
BEGIN
    SELECT pg_get_userbyid(relowner) INTO owner_name FROM pg_class WHERE oid='"${flyway:defaultSchema}".company_opportunity_analyses'::regclass;
    IF session_user<>owner_name THEN RAISE EXCEPTION 'Only the BE3 object owner configures the runtime role' USING ERRCODE='42501'; END IF;
    SELECT * INTO principal FROM pg_roles WHERE rolname=runtime_role;
    IF NOT FOUND THEN RAISE EXCEPTION 'Unknown runtime role' USING ERRCODE='22023'; END IF;
    IF principal.rolsuper OR principal.rolcreaterole OR principal.rolcreatedb OR principal.rolbypassrls
       OR has_schema_privilege(runtime_role,'${flyway:defaultSchema}','CREATE')
       OR pg_has_role(runtime_role,owner_name,'MEMBER') THEN
        RAISE EXCEPTION 'Runtime role must be non-owner, non-privileged and unable to CREATE in the schema' USING ERRCODE='42501';
    END IF;
    EXECUTE format('GRANT USAGE ON SCHEMA %I TO %I','${flyway:defaultSchema}',runtime_role);
    FOREACH table_name IN ARRAY ARRAY['quality_policies','company_opportunity_analyses','eligibility_results','requirement_results',
        'evaluation_preparation_results','analysis_evidence_links','analysis_filter_results','analysis_jobs','analysis_job_items',
        'analysis_job_dispatches','analysis_invalidations','current_recommendations','recommendation_changes',
        'analysis_correction_observations'] LOOP
        EXECUTE format('REVOKE ALL ON TABLE %I.%I FROM %I','${flyway:defaultSchema}',table_name,runtime_role);
        EXECUTE format('GRANT SELECT ON TABLE %I.%I TO %I','${flyway:defaultSchema}',table_name,runtime_role);
    END LOOP;
    FOREACH table_name IN ARRAY ARRAY['company_opportunity_analyses','eligibility_results','requirement_results',
        'evaluation_preparation_results','analysis_evidence_links','analysis_filter_results'] LOOP
        EXECUTE format('GRANT INSERT,UPDATE ON TABLE %I.%I TO %I','${flyway:defaultSchema}',table_name,runtime_role);
    END LOOP;
    FOREACH table_name IN ARRAY ARRAY['analysis_jobs','analysis_job_items'] LOOP
        EXECUTE format('GRANT UPDATE ON TABLE %I.%I TO %I','${flyway:defaultSchema}',table_name,runtime_role);
    END LOOP;
    EXECUTE format('GRANT SELECT ON %I.v_operational_readiness TO %I','${flyway:defaultSchema}',runtime_role);
    EXECUTE format('GRANT SELECT ON %I.v_analysis_identity TO %I','${flyway:defaultSchema}',runtime_role);
    EXECUTE format('GRANT SELECT ON %I.v_current_recommendation_detail TO %I','${flyway:defaultSchema}',runtime_role);
    FOR f IN SELECT p.oid::regprocedure AS signature FROM pg_proc p
        WHERE p.pronamespace='${flyway:defaultSchema}'::regnamespace AND p.proname IN
            ('sp_accept_reanalysis_request','sp_invalidate_analyses','sp_block_recommendations','sp_be3_observe_correction_draft',
             'sp_finalize_analysis','sp_be3_postpone_analysis_item','fn_be3_lock_revision_chain','fn_lock_company_opportunity_basis','fn_quality_policy',
             'fn_be3_normalize_application_context','fn_be3_invalidation_targets','fn_be3_is_table_owner',
             'fn_be3_application_context_hash','fn_be3_check_json_api_refs','fn_be3_evidence_matches_invalidation','fn_be3_llm_keys',
             'fn_be3_llm_sources_usable','fn_be3_profile_evidence_usable','fn_check_application_context_json','fn_check_model_output_json',
             'fn_check_quality_decision_json','fn_check_result_summary_json') LOOP
        EXECUTE format('GRANT EXECUTE ON FUNCTION %s TO %I',f.signature,runtime_role);
    END LOOP;
    IF has_table_privilege(runtime_role,'"${flyway:defaultSchema}".current_recommendations','INSERT,UPDATE,DELETE,TRUNCATE')
       OR has_table_privilege(runtime_role,'"${flyway:defaultSchema}".recommendation_changes','INSERT,UPDATE,DELETE,TRUNCATE')
       OR has_table_privilege(runtime_role,'"${flyway:defaultSchema}".analysis_job_dispatches','INSERT')
       OR has_table_privilege(runtime_role,'"${flyway:defaultSchema}".analysis_correction_observations','INSERT,UPDATE,DELETE,TRUNCATE')
       OR has_function_privilege(runtime_role,'"${flyway:defaultSchema}".fn_be3_check_finalization_inputs(uuid)','EXECUTE')
       OR has_function_privilege(runtime_role,'"${flyway:defaultSchema}".sp_configure_be3_runtime_role(name)','EXECUTE') THEN
        RAISE EXCEPTION 'Inherited/default ACL defeats the BE3 privilege boundary' USING ERRCODE='42501';
    END IF;
END;
$$;
REVOKE ALL ON FUNCTION sp_configure_be3_runtime_role(name) FROM PUBLIC;

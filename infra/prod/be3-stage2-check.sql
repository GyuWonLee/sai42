-- BE3 역할별 기대 권한 검사. 결과가 0행이면 통과하며, 반환된 행은 어긋난 항목이다.
-- 실행: DB 관리 계정(소유자) 세션에서 psql 변수로 역할 이름과 앱 단계를 준다. 아무것도 바꾸지 않는다(읽기만).
--   psql -v app=sai42_app -v worker=sai42_be3_llm_worker -v recovery=sai42_be3_llm_recovery \
--        -v cost=sai42_be3_llm_cost_approval -v app_stage=1 -f be3_role_checks.sql
-- app_stage: 1 = 조회 API만 연 상태(현재 운영), 2 = 접수·워커를 열려고 sp_configure_be3_runtime_role(앱)을 실행한 뒤
-- 원장 역할(worker·recovery·cost)의 권한은 개방 3단계 설정기가 준다. 그래서 단계 1에서는 역할이 있든 없든 원장 역할 검사를 하지 않고(앱 역할만),
-- 단계 2에서는 역할별 전체 권한을 보고 없는 역할은 '역할 없음' 행으로 보고한다. 2단계 뒤 단계 1 검사가
-- 3단계 권한까지 요구하던 문제). 개방 2단계의 역할 속성·접속 확인은 be3_role_attribute_checks.sql로 따로 한다.
WITH params AS (
    SELECT 'sai42_app'::name AS app, 'sai42_be3_llm_worker'::name AS worker, 'sai42_be3_llm_recovery'::name AS recovery, 'sai42_be3_llm_cost_approval'::name AS cost, '2'::int AS stage
), expected(who, kind, object, privilege, allowed, min_stage, max_stage) AS (VALUES
    -- ── 앱: 단계 1·2 공통 ──
    ('app','table','quality_policies','SELECT',true,1,2),
    ('app','table','company_opportunity_analyses','SELECT',true,1,2),
    ('app','table','eligibility_results','SELECT',true,1,2),
    ('app','table','requirement_results','SELECT',true,1,2),
    ('app','table','evaluation_preparation_results','SELECT',true,1,2),
    ('app','table','analysis_evidence_links','SELECT',true,1,2),
    ('app','table','analysis_jobs','SELECT',true,1,2),
    ('app','table','analysis_job_items','SELECT',true,1,2),
    ('app','table','analysis_invalidations','SELECT',true,1,2),
    ('app','table','current_recommendations','SELECT',true,1,2),
    ('app','table','recommendation_changes','SELECT',true,1,2),
    ('app','table','v_operational_readiness','SELECT',true,1,2),
    ('app','table','v_analysis_identity','SELECT',true,1,2),
    ('app','table','v_current_recommendation_detail','SELECT',true,1,2),
    -- V202611171000_03(원문 추출 모드): 8.1·8.2가 읽는 BE2 010·012·011 + 공고 추출 통합 뷰(소유자 권한 뷰)
    ('app','table','v_be3_eligibility_rule','SELECT',true,1,2),
    ('app','table','v_be3_evaluation_criterion','SELECT',true,1,2),
    ('app','table','v_be3_requirement','SELECT',true,1,2),
    ('app','function','fn_quality_policy','EXECUTE',true,1,2),
    ('app','table','current_recommendations','INSERT',false,1,2),
    ('app','table','current_recommendations','UPDATE',false,1,2),
    ('app','table','current_recommendations','DELETE',false,1,2),
    ('app','table','current_recommendations','TRUNCATE',false,1,2),
    ('app','table','recommendation_changes','INSERT',false,1,2),
    ('app','table','recommendation_changes','UPDATE',false,1,2),
    ('app','table','recommendation_changes','DELETE',false,1,2),
    ('app','table','analysis_llm_ledger','SELECT',false,1,2),
    ('app','table','analysis_llm_ledger','INSERT',false,1,2),
    ('app','table','analysis_llm_ledger','UPDATE',false,1,2),
    ('app','column_any','analysis_llm_ledger','SELECT',false,1,2),
    ('app','function','sp_be3_llm_record_call','EXECUTE',false,1,2),
    ('app','function','sp_be3_llm_register_plan','EXECUTE',false,1,2),
    ('app','function','sp_be3_llm_read_call','EXECUTE',false,1,2),
    ('app','function','sp_be3_llm_read_plan','EXECUTE',false,1,2),
    ('app','function','sp_be3_llm_purge','EXECUTE',false,1,2),
    ('app','function','sp_be3_requeue_expired_analysis_item','EXECUTE',false,1,2),
    ('app','function','sp_be3_release_operator_held_analysis_item','EXECUTE',false,1,2),
    ('app','function','sp_configure_be3_runtime_role','EXECUTE',false,1,2),
    ('app','function','sp_configure_be3_llm_runtime_roles','EXECUTE',false,1,2),
    ('app','function','sp_configure_be3_item_recovery_role','EXECUTE',false,1,2),
    ('app','function','sp_check_be3_llm_runtime_role','EXECUTE',false,1,2),
    ('app','function','fn_be3_check_finalization_inputs','EXECUTE',false,1,2),
    -- V202611171000_03: 최종화 입력 검사의 BE2 채택 본문(이름만 바뀜)·공고 추출 표 가드는 앱이 실행하지 않는다
    ('app','function','fn_be3_check_adopted_finalization_inputs','EXECUTE',false,1,2),
    ('app','function','fn_be3_notice_extraction_guard','EXECUTE',false,1,2),
    ('app','table','notice_llm_extractions','DELETE',false,1,2),
    ('app','table','notice_llm_extractions','TRUNCATE',false,1,2),
    -- ── 앱: 단계 1(조회만) ──
    ('app','table','analysis_filter_results','SELECT',false,1,1),
    ('app','table','analysis_job_dispatches','SELECT',false,1,1),
    ('app','table','analysis_correction_observations','SELECT',false,1,1),
    ('app','table','company_opportunity_analyses','INSERT',false,1,1),
    ('app','table','company_opportunity_analyses','UPDATE',false,1,1),
    ('app','table','analysis_job_items','UPDATE',false,1,1),
    ('app','table','analysis_jobs','UPDATE',false,1,1),
    ('app','function','sp_accept_reanalysis_request','EXECUTE',false,1,1),
    ('app','function','sp_invalidate_analyses','EXECUTE',false,1,1),
    ('app','function','sp_finalize_analysis','EXECUTE',false,1,1),
    -- fn_be3_adopted_output은 V202611121800_03 배포 뒤 생성된다. 배포 전에는 '대상 없음' 1행이 정상이다.
    ('app','function','fn_be3_adopted_output','EXECUTE',false,1,1),
    ('app','function','sp_be3_postpone_analysis_item','EXECUTE',false,1,1),
    ('app','function','sp_be3_hold_analysis_item_for_operator','EXECUTE',false,1,1),
    ('app','function','sp_block_recommendations','EXECUTE',false,1,1),
    ('app','function','sp_be3_observe_correction_draft','EXECUTE',false,1,1),
    ('app','table','notice_llm_extractions','SELECT',false,1,1),
    ('app','table','notice_llm_extractions','INSERT',false,1,1),
    ('app','table','notice_llm_extractions','UPDATE',false,1,1),
    ('app','function','fn_be3_notice_extraction_input','EXECUTE',false,1,1),
    -- ── 앱: 단계 2(접수·워커) ──
    -- V202611171000_03: 워커가 공고 단위 추출을 남기고, LLM 분석 가드(앱 권한 트리거)가 공고 추출 입력을 확인한다
    ('app','table','notice_llm_extractions','SELECT',true,2,2),
    ('app','table','notice_llm_extractions','INSERT',true,2,2),
    ('app','table','notice_llm_extractions','UPDATE',true,2,2),
    ('app','function','fn_be3_notice_extraction_input','EXECUTE',true,2,2),
    ('app','table','analysis_filter_results','SELECT',true,2,2),
    ('app','table','analysis_job_dispatches','SELECT',true,2,2),
    ('app','table','analysis_correction_observations','SELECT',true,2,2),
    ('app','table','company_opportunity_analyses','INSERT',true,2,2),
    ('app','table','company_opportunity_analyses','UPDATE',true,2,2),
    ('app','table','eligibility_results','INSERT',true,2,2),
    ('app','table','eligibility_results','UPDATE',true,2,2),
    ('app','table','requirement_results','INSERT',true,2,2),
    ('app','table','requirement_results','UPDATE',true,2,2),
    ('app','table','evaluation_preparation_results','INSERT',true,2,2),
    ('app','table','evaluation_preparation_results','UPDATE',true,2,2),
    ('app','table','analysis_evidence_links','INSERT',true,2,2),
    ('app','table','analysis_evidence_links','UPDATE',true,2,2),
    ('app','table','analysis_filter_results','INSERT',true,2,2),
    ('app','table','analysis_filter_results','UPDATE',true,2,2),
    ('app','table','analysis_jobs','UPDATE',true,2,2),
    ('app','table','analysis_job_items','UPDATE',true,2,2),
    ('app','table','analysis_jobs','INSERT',false,2,2),
    ('app','table','analysis_job_items','INSERT',false,2,2),
    ('app','table','company_opportunity_analyses','DELETE',false,2,2),
    ('app','table','requirement_results','DELETE',false,2,2),
    ('app','table','analysis_job_dispatches','INSERT',false,2,2),
    ('app','table','analysis_correction_observations','INSERT',false,2,2),
    ('app','function','sp_accept_reanalysis_request','EXECUTE',true,2,2),
    ('app','function','sp_invalidate_analyses','EXECUTE',true,2,2),
    ('app','function','sp_block_recommendations','EXECUTE',true,2,2),
    ('app','function','sp_be3_observe_correction_draft','EXECUTE',true,2,2),
    ('app','function','sp_finalize_analysis','EXECUTE',true,2,2),
    ('app','function','fn_be3_adopted_output','EXECUTE',true,2,2),
    ('app','function','sp_be3_postpone_analysis_item','EXECUTE',true,2,2),
    ('app','function','sp_be3_hold_analysis_item_for_operator','EXECUTE',true,2,2),
    ('app','function','fn_be3_lock_revision_chain','EXECUTE',true,2,2),
    ('app','function','fn_lock_company_opportunity_basis','EXECUTE',true,2,2),
    ('app','function','fn_be3_normalize_application_context','EXECUTE',true,2,2),
    ('app','function','fn_be3_invalidation_targets','EXECUTE',true,2,2),
    ('app','function','fn_be3_is_table_owner','EXECUTE',true,2,2),
    ('app','function','fn_be3_application_context_hash','EXECUTE',true,2,2),
    ('app','function','fn_be3_check_json_api_refs','EXECUTE',true,2,2),
    ('app','function','fn_be3_evidence_matches_invalidation','EXECUTE',true,2,2),
    ('app','function','fn_be3_llm_keys','EXECUTE',true,2,2),
    ('app','function','fn_be3_llm_sources_usable','EXECUTE',true,2,2),
    ('app','function','fn_be3_profile_evidence_usable','EXECUTE',true,2,2),
    ('app','function','fn_check_application_context_json','EXECUTE',true,2,2),
    ('app','function','fn_check_model_output_json','EXECUTE',true,2,2),
    ('app','function','fn_check_quality_decision_json','EXECUTE',true,2,2),
    ('app','function','fn_check_result_summary_json','EXECUTE',true,2,2),
    -- ── 앱이 직접 읽는 BE1·BE2 표(공통 일괄 부여) ──
    ('app','table','opportunity','SELECT',true,1,2),
    ('app','table','opportunity_revision','SELECT',true,1,2),
    ('app','table','processing_run','SELECT',true,1,2),
    ('app','table','eligibility_rule','SELECT',true,1,2),
    ('app','table','evaluation_criterion','SELECT',true,1,2),
    ('app','table','company_profile_revisions','SELECT',true,1,2),
    ('app','table','company_profile_revision_evidence','SELECT',true,1,2),
    ('app','table','company_profile_revision_evidence','UPDATE',false,1,2),
    ('app','table','company_profile_revision_evidence','DELETE',false,1,2),
    -- ── BE2 구조화 기록(159): 지금은 앱 역할로 실행. 표는 조회만, 쓰기는 기록 함수로만, 승인·잠금 함수는 거절 ──
    ('app','table','notice_structuring_call','SELECT',true,1,2),
    ('app','table','notice_structuring_call','INSERT',false,1,2),
    ('app','table','notice_structuring_call','UPDATE',false,1,2),
    ('app','table','notice_structuring_call','DELETE',false,1,2),
    ('app','table','notice_structuring_call','TRUNCATE',false,1,2),
    ('app','table','notice_structuring_retry_approval','SELECT',true,1,2),
    ('app','table','notice_structuring_retry_approval','INSERT',false,1,2),
    ('app','table','notice_structuring_retry_approval','UPDATE',false,1,2),
    ('app','table','notice_structuring_retry_approval','DELETE',false,1,2),
    ('app','table','notice_structuring_retry_approval','TRUNCATE',false,1,2),
    ('app','function','fn_be2_prepare_structuring_call','EXECUTE',true,1,2),
    ('app','function','fn_be2_mark_structuring_call_sending','EXECUTE',true,1,2),
    ('app','function','fn_be2_close_structuring_call_not_sent','EXECUTE',true,1,2),
    ('app','function','fn_be2_record_structuring_call_result','EXECUTE',true,1,2),
    ('app','function','fn_be2_reclaim_structuring_attempt','EXECUTE',true,1,2),
    ('app','function','fn_be2_purge_structuring_call_bodies','EXECUTE',true,1,2),
    ('app','function','fn_be2_approve_structuring_retry','EXECUTE',false,1,2),
    ('app','function','fn_be2_lock_structuring_run','EXECUTE',false,1,2),
    -- V202611112100_02: 대상·보류 조회가 앱 역할로 부르는 판정 함수(PUBLIC 기본 실행 권한)
    ('app','function','fn_be2_structuring_call_paid','EXECUTE',true,1,2),
    ('app','function','fn_be2_structuring_attempt_counted','EXECUTE',true,1,2),
    -- ── 원장 세 역할 공통 ──
    ('worker','column','analysis_llm_ledger.transport_status','SELECT',true,1,2),
    ('recovery','column','analysis_llm_ledger.transport_status','SELECT',true,1,2),
    ('cost','column','analysis_llm_ledger.transport_status','SELECT',true,1,2),
    ('worker','column','analysis_llm_ledger.response_envelope','SELECT',false,1,2),
    ('recovery','column','analysis_llm_ledger.response_envelope','SELECT',false,1,2),
    ('cost','column','analysis_llm_ledger.response_envelope','SELECT',false,1,2),
    ('worker','column','analysis_llm_ledger.request_body','SELECT',false,1,2),
    ('worker','column','analysis_llm_ledger.validated_result_json','SELECT',false,1,2),
    ('worker','column','analysis_llm_ledger.recovery_approval_json','SELECT',false,1,2),
    ('worker','table','analysis_llm_ledger','INSERT',false,1,2),
    ('worker','table','analysis_llm_ledger','UPDATE',false,1,2),
    ('worker','table','analysis_llm_ledger','DELETE',false,1,2),
    ('recovery','table','analysis_llm_ledger','UPDATE',false,1,2),
    ('cost','table','analysis_llm_ledger','UPDATE',false,1,2),
    ('worker','function','sp_be3_llm_record_call','EXECUTE',true,1,2),
    ('recovery','function','sp_be3_llm_record_call','EXECUTE',true,1,2),
    ('cost','function','sp_be3_llm_record_call','EXECUTE',true,1,2),
    -- ── 원장 역할별 함수 ──
    ('worker','function','sp_be3_llm_register_plan','EXECUTE',true,1,2),
    ('recovery','function','sp_be3_llm_register_plan','EXECUTE',false,1,2),
    ('cost','function','sp_be3_llm_register_plan','EXECUTE',false,1,2),
    ('worker','function','sp_be3_llm_read_call','EXECUTE',true,1,2),
    ('recovery','function','sp_be3_llm_read_call','EXECUTE',true,1,2),
    ('cost','function','sp_be3_llm_read_call','EXECUTE',false,1,2),
    ('worker','function','sp_be3_llm_read_plan','EXECUTE',true,1,2),
    ('recovery','function','sp_be3_llm_read_plan','EXECUTE',true,1,2),
    ('cost','function','sp_be3_llm_read_plan','EXECUTE',false,1,2),
    ('worker','function','sp_be3_requeue_expired_analysis_item','EXECUTE',false,1,2),
    ('recovery','function','sp_be3_requeue_expired_analysis_item','EXECUTE',true,1,2),
    ('cost','function','sp_be3_requeue_expired_analysis_item','EXECUTE',false,1,2),
    ('worker','function','sp_be3_llm_purge','EXECUTE',false,1,2),
    ('recovery','function','sp_be3_llm_purge','EXECUTE',false,1,2),
    ('cost','function','sp_be3_llm_purge','EXECUTE',false,1,2),
    ('worker','function','sp_configure_be3_llm_runtime_roles','EXECUTE',false,1,2),
    ('recovery','function','sp_configure_be3_llm_runtime_roles','EXECUTE',false,1,2),
    ('worker','function','sp_finalize_analysis','EXECUTE',false,1,2),
    ('recovery','function','sp_finalize_analysis','EXECUTE',false,1,2),
    ('worker','table','company_opportunity_analyses','UPDATE',false,1,2),
    ('recovery','table','current_recommendations','INSERT',false,1,2)
), named AS (
    SELECT e.*, p.stage, CASE e.who WHEN 'app' THEN p.app WHEN 'worker' THEN p.worker WHEN 'recovery' THEN p.recovery ELSE p.cost END AS role_name
    FROM expected e CROSS JOIN params p WHERE p.stage BETWEEN e.min_stage AND e.max_stage
), resolved AS MATERIALIZED (
    -- 원장 역할 권한은 3단계 설정기가 준다: 단계 1은 앱만, 단계 2는 있는 원장 역할까지(없으면 아래 '역할 없음' 행)
    SELECT n.* FROM named n WHERE n.who = 'app'
       OR (n.stage >= 2 AND EXISTS (SELECT 1 FROM pg_roles r WHERE r.rolname = n.role_name))
), missing_roles AS (
    SELECT DISTINCT n.who, n.role_name FROM named n
    WHERE n.who <> 'app' AND n.stage >= 2 AND NOT EXISTS (SELECT 1 FROM pg_roles r WHERE r.rolname = n.role_name)
), checked AS (
    SELECT r.*,
        CASE r.kind
          WHEN 'table' THEN CASE WHEN to_regclass('public.'||r.object) IS NULL THEN NULL
                            ELSE has_table_privilege(r.role_name, ('public.'||r.object)::regclass, r.privilege) END
          WHEN 'column' THEN has_column_privilege(r.role_name, ('public.'||split_part(r.object,'.',1))::regclass, split_part(r.object,'.',2), r.privilege)
          WHEN 'column_any' THEN has_any_column_privilege(r.role_name, ('public.'||r.object)::regclass, r.privilege)
          WHEN 'function' THEN CASE WHEN r.allowed
                THEN (SELECT bool_and(has_function_privilege(r.role_name, p.oid, 'EXECUTE')) FROM pg_proc p
                      WHERE p.pronamespace='public'::regnamespace AND p.proname=r.object)
                ELSE (SELECT bool_or(has_function_privilege(r.role_name, p.oid, 'EXECUTE')) FROM pg_proc p
                      WHERE p.pronamespace='public'::regnamespace AND p.proname=r.object) END
        END AS actual
    FROM resolved r
)
SELECT who AS 역할, role_name AS 실제_역할, kind AS 종류, object AS 대상, privilege AS 권한,
       CASE WHEN allowed THEN '허용' ELSE '거절' END AS 기대,
       CASE WHEN actual IS NULL THEN '대상 없음' WHEN actual THEN '허용' ELSE '거절' END AS 실제
FROM checked
WHERE actual IS NULL OR actual <> allowed
UNION ALL
SELECT who, role_name, 'role', role_name, 'LOGIN', '있음', '역할 없음' FROM missing_roles
ORDER BY 1, 3, 4, 5;

-- BE3 추천 목록(8.1)이 읽는 v_current_recommendation_detail을 Flyway에 설치한다(11-10).
-- 지금까지 이 뷰는 로컬 전용 스크립트(db/be3/04)에만 있었고, 조회 시험은 가짜 뷰를 만들어 통과했다. Flyway로 만든 DB(운영)에는
-- 뷰가 없어 추천 목록 조회가 권한과 상관없이 실패한다. 정의는 로컬 스크립트와 같다(security_invoker: 읽는 역할의 권한으로 검사).
-- 앱 역할에는 열지 않는다(PUBLIC·sai42_app 회수). 운영 조회 단계 권한은 infra/prod/after-migration-grants.sql이 연다.
-- 런타임 설정기 sp_configure_be3_runtime_role도 이 뷰의 SELECT를 열도록 같은 시그니처로 교체한다(V202611091100_03 정의 + 한 줄).
CREATE VIEW "${flyway:defaultSchema}".v_current_recommendation_detail WITH (security_invoker = true) AS
SELECT cr.company_id,
       cr.data_basis,
       cr.opportunity_id,
       cr.analysis_id,
       cr.publication_status,
       cr.published_at,
       cr.valid_until,
       a.opportunity_revision_id,
       a.company_profile_revision_id,
       a.recommendation_group,
       a.analysis_version,
       a.eligibility_summary,
       a.task_fit_summary,
       a.primary_reason,
       a.decision_basis_at,
       a.application_context_json->>'application_role' AS application_role,
       rd.allowed_for_publication                        AS current_publication_allowed,
       rd.current_transition_seq,
       COALESCE(
         cr.publication_status = 'VISIBLE'
         AND o.record_status = 'ACTIVE'
         AND rd.allowed_for_publication
         AND a.publication_outcome = 'PUBLISHED'
         AND a.current_validity IN ('CURRENT','REVIEW_REQUIRED')
         AND a.data_basis = cr.data_basis
         AND rd.current_transition_seq = cr.published_quality_transition_seq
         AND (cr.valid_until IS NULL OR cr.valid_until > now()),
         false)                                          AS is_exposable,   -- NULL이면 노출하지 않는다
       CASE
         WHEN o.record_status IS DISTINCT FROM 'ACTIVE'                        THEN 'NOTICE_NOT_ACTIVE'
         WHEN cr.publication_status <> 'VISIBLE'                               THEN cr.block_reason
         WHEN a.publication_outcome <> 'PUBLISHED' OR a.current_validity NOT IN ('CURRENT','REVIEW_REQUIRED') THEN 'ANALYSIS_NOT_CURRENT'
         WHEN NOT COALESCE(rd.allowed_for_publication, false)                  THEN 'QUALITY_NOT_ALLOWED'
         WHEN rd.current_transition_seq <> cr.published_quality_transition_seq THEN 'QUALITY_CHANGED_AFTER_PUBLISH'
         WHEN cr.valid_until IS NOT NULL AND cr.valid_until <= now()           THEN 'VALIDITY_EXPIRED'
       END AS not_exposable_reason
FROM   "${flyway:defaultSchema}".current_recommendations cr
JOIN   "${flyway:defaultSchema}".company_opportunity_analyses a ON a.id = cr.analysis_id
JOIN   "${flyway:defaultSchema}".v_operational_readiness rd ON rd.opportunity_revision_id = a.opportunity_revision_id
JOIN   "${flyway:defaultSchema}".opportunity o ON o.id = cr.opportunity_id;

DO $be3_detail_view_acl$
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE %I.v_current_recommendation_detail FROM PUBLIC', '${flyway:defaultSchema}');
    IF EXISTS (SELECT FROM pg_roles WHERE rolname='sai42_app') THEN
        EXECUTE format('REVOKE ALL ON TABLE %I.v_current_recommendation_detail FROM sai42_app', '${flyway:defaultSchema}');
    END IF;
END
$be3_detail_view_acl$;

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
             'sp_finalize_analysis','fn_be3_lock_revision_chain','fn_lock_company_opportunity_basis','fn_quality_policy',
             'fn_be3_normalize_application_context','fn_be3_invalidation_targets') LOOP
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

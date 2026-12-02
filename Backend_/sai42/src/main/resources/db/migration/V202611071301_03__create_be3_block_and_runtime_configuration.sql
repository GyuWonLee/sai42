-- BE3 phase 2-1 / DB-07·DB-08·C02 (2026-11-07): quality-downgrade block function and the runtime role configurator.
-- Definitions only. Nothing is granted to the application role here; an operator runs the configurator as the owner
-- (SELECT sp_configure_be3_runtime_role('sai42_app')) after deployment checks, per the agreed activation order.

-- sp_block_recommendations (C02 4.1, BE2 call from the quality-downgrade transaction, same TX, no REQUIRES_NEW).
-- Validations: (1) 003 exists, (2) current_transition_seq matches (stale -> 55000), (3) a 015 QUALITY_TRANSITION row with
-- that seq exists, (4) fn_quality_policy denies publication (otherwise this is not a downgrade -> 23514), (5) reason text.
-- Blocks every current recommendation of the revision and of its direct application-unit children, both data bases.
-- 101 rows are untouched (block, not invalidation) and nothing is restored here: a later READY produces a new analysis.
-- Lock order (ERD 5.3): 002 -> 003 chain (exclusive) -> companies by id -> (company, opportunity, basis) advisory locks.
CREATE FUNCTION sp_block_recommendations(p_opportunity_revision_id uuid, p_quality_transition_seq bigint, p_reason text)
RETURNS integer LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE rev "${flyway:defaultSchema}".opportunity_revision%ROWTYPE; policy record; target record;
        revisions uuid[]; affected integer;
BEGIN
    IF p_reason IS NULL OR btrim(p_reason)='' THEN RAISE EXCEPTION 'Block reason required' USING ERRCODE='22023'; END IF;
    IF p_opportunity_revision_id IS NULL OR p_quality_transition_seq IS NULL OR p_quality_transition_seq<=0 THEN
        RAISE EXCEPTION 'Revision id and positive transition seq required' USING ERRCODE='22023';
    END IF;
    SELECT * INTO rev FROM "${flyway:defaultSchema}".opportunity_revision WHERE id=p_opportunity_revision_id;
    IF NOT FOUND THEN RAISE EXCEPTION 'Unknown notice revision' USING ERRCODE='23514'; END IF;
    revisions:=ARRAY[p_opportunity_revision_id]||COALESCE((SELECT array_agg(c.id ORDER BY c.id)
        FROM "${flyway:defaultSchema}".opportunity_revision c WHERE c.parent_opportunity_revision_id=p_opportunity_revision_id),'{}'::uuid[]);
    PERFORM "${flyway:defaultSchema}".fn_be3_lock_revision_chain(revisions,true);
    -- Re-read under the lock: the caller recorded the transition in this transaction, so it must be the current one.
    SELECT * INTO rev FROM "${flyway:defaultSchema}".opportunity_revision WHERE id=p_opportunity_revision_id;
    IF rev.current_transition_seq<>p_quality_transition_seq THEN
        RAISE EXCEPTION 'Stale block request: current transition seq is %, got %',rev.current_transition_seq,p_quality_transition_seq
            USING ERRCODE='55000';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".processing_run t
                   WHERE t.opportunity_revision_id=p_opportunity_revision_id AND t.event_type='QUALITY_TRANSITION'
                     AND t.transition_seq=p_quality_transition_seq) THEN
        RAISE EXCEPTION 'No quality transition recorded for seq %',p_quality_transition_seq USING ERRCODE='23514';
    END IF;
    SELECT * INTO policy FROM "${flyway:defaultSchema}".fn_quality_policy(rev.overall_status::text,rev.quality_state_json);
    IF policy.allowed_for_publication THEN
        RAISE EXCEPTION 'Current quality still allows publication; not a downgrade' USING ERRCODE='23514';
    END IF;
    PERFORM c.id FROM "${flyway:defaultSchema}".companies c WHERE c.id IN (
        SELECT cr.company_id FROM "${flyway:defaultSchema}".current_recommendations cr
        JOIN "${flyway:defaultSchema}".company_opportunity_analyses a ON a.id=cr.analysis_id
        WHERE a.opportunity_revision_id=ANY(revisions)) ORDER BY c.id FOR UPDATE;
    FOR target IN SELECT cr.company_id,cr.opportunity_id,cr.data_basis FROM "${flyway:defaultSchema}".current_recommendations cr
        JOIN "${flyway:defaultSchema}".company_opportunity_analyses a ON a.id=cr.analysis_id WHERE a.opportunity_revision_id=ANY(revisions)
        ORDER BY cr.company_id,cr.opportunity_id,cr.data_basis LOOP
        PERFORM "${flyway:defaultSchema}".fn_lock_company_opportunity_basis(target.company_id,target.opportunity_id,target.data_basis::text);
    END LOOP;
    UPDATE "${flyway:defaultSchema}".current_recommendations cr
       SET publication_status='BLOCKED',blocked_at=statement_timestamp(),block_reason=p_reason
      FROM "${flyway:defaultSchema}".company_opportunity_analyses a
     WHERE a.id=cr.analysis_id AND a.opportunity_revision_id=ANY(revisions) AND cr.publication_status<>'BLOCKED';
    GET DIAGNOSTICS affected=ROW_COUNT;
    RETURN affected;
END;
$$;
REVOKE ALL ON FUNCTION sp_block_recommendations(uuid,bigint,text) FROM PUBLIC;

-- Owner-only activation helper (local 10, C02 2.4). No role is created and no credentials are stored.
-- Grants the application role exactly what the BE3 worker/gateway paths need: read on BE3 tables, draft writes on
-- 101 and its result tables, status updates on jobs/items, and EXECUTE on the workflow entry points. The LLM ledger
-- is excluded (separate worker/recovery/cost principals, sp_configure_be3_llm_runtime_roles).
CREATE FUNCTION sp_configure_be3_runtime_role(runtime_role name)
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
        'analysis_job_dispatches','analysis_invalidations','current_recommendations','recommendation_changes'] LOOP
        EXECUTE format('REVOKE ALL ON TABLE %I.%I FROM %I','${flyway:defaultSchema}',table_name,runtime_role);
        EXECUTE format('GRANT SELECT ON TABLE %I.%I TO %I','${flyway:defaultSchema}',table_name,runtime_role);
    END LOOP;
    -- Draft analyses and per-item results are written by the BE3 worker directly (guards enforce ownership rules).
    FOREACH table_name IN ARRAY ARRAY['company_opportunity_analyses','eligibility_results','requirement_results',
        'evaluation_preparation_results','analysis_evidence_links','analysis_filter_results'] LOOP
        EXECUTE format('GRANT INSERT,UPDATE ON TABLE %I.%I TO %I','${flyway:defaultSchema}',table_name,runtime_role);
    END LOOP;
    -- Jobs/items are created only through sp_accept_reanalysis_request; the worker only advances their status.
    FOREACH table_name IN ARRAY ARRAY['analysis_jobs','analysis_job_items'] LOOP
        EXECUTE format('GRANT UPDATE ON TABLE %I.%I TO %I','${flyway:defaultSchema}',table_name,runtime_role);
    END LOOP;
    EXECUTE format('GRANT SELECT ON %I.v_operational_readiness TO %I','${flyway:defaultSchema}',runtime_role);
    -- Workflow entry points, every installed overload. Pointers (113) stay owner-only: finalize/block/invalidate are DEFINER.
    FOR f IN SELECT p.oid::regprocedure AS signature FROM pg_proc p
        WHERE p.pronamespace='${flyway:defaultSchema}'::regnamespace AND p.proname IN
            ('sp_accept_reanalysis_request','sp_invalidate_analyses','sp_block_recommendations',
             'fn_be3_lock_revision_chain','fn_lock_company_opportunity_basis','fn_quality_policy') LOOP
        EXECUTE format('GRANT EXECUTE ON FUNCTION %s TO %I',f.signature,runtime_role);
    END LOOP;
    IF has_table_privilege(runtime_role,'"${flyway:defaultSchema}".current_recommendations','INSERT,UPDATE,DELETE,TRUNCATE')
       OR has_table_privilege(runtime_role,'"${flyway:defaultSchema}".analysis_job_dispatches','INSERT')
       OR has_function_privilege(runtime_role,'"${flyway:defaultSchema}".sp_configure_be3_runtime_role(name)','EXECUTE') THEN
        RAISE EXCEPTION 'Inherited/default ACL defeats the BE3 privilege boundary' USING ERRCODE='42501';
    END IF;
END;
$$;
REVOKE ALL ON FUNCTION sp_configure_be3_runtime_role(name) FROM PUBLIC;

-- Inactive until the operator procedure runs: close both new functions to the application role as phase 1 does.
DO $$
DECLARE f record;
BEGIN
    FOR f IN SELECT p.oid,p.oid::regprocedure AS signature FROM pg_proc p
        WHERE p.pronamespace='${flyway:defaultSchema}'::regnamespace AND p.proname IN ('sp_block_recommendations','sp_configure_be3_runtime_role') LOOP
        EXECUTE format('REVOKE ALL ON FUNCTION %s FROM PUBLIC',f.signature);
        IF EXISTS (SELECT FROM pg_roles WHERE rolname='sai42_app') THEN
            EXECUTE format('REVOKE ALL ON FUNCTION %s FROM sai42_app',f.signature);
            IF has_function_privilege('sai42_app',f.oid,'EXECUTE') THEN
                RAISE EXCEPTION 'Inactive BE3 function executable through role inheritance: %',f.signature USING ERRCODE='42501';
            END IF;
        END IF;
    END LOOP;
END $$;

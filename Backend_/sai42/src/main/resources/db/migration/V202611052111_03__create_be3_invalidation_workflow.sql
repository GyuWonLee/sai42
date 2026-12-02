-- BE3 phase 1 / C02, PostgreSQL 16. Definitions only; application writes and workflows remain disabled.
-- Phase-2 FKs, integrity triggers, publication/block workflows and activation grants are deliberately absent.

CREATE FUNCTION fn_be3_lock_invalidation_id(invalidation uuid) RETURNS void
LANGUAGE sql VOLATILE STRICT SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
    SELECT pg_advisory_xact_lock(hashtextextended('sai42/be3/invalidation/'||invalidation::text,0))
$$;

CREATE FUNCTION fn_be3_invalidation_targets(kind text,target uuid,company uuid)
RETURNS TABLE(analysis_id uuid,company_id uuid,opportunity_id uuid,data_basis text,opportunity_revision_id uuid)
LANGUAGE sql STABLE SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
    SELECT DISTINCT a.id,cr.company_id,cr.opportunity_id,cr.data_basis::text,a.opportunity_revision_id
    FROM "${flyway:defaultSchema}".current_recommendations cr JOIN "${flyway:defaultSchema}".company_opportunity_analyses a ON a.id=cr.analysis_id
    WHERE a.publication_outcome='PUBLISHED' AND a.current_validity IN ('CURRENT','REVIEW_REQUIRED')
      AND ((kind='NOTICE' AND cr.opportunity_id=target) OR
           (kind<>'NOTICE' AND cr.company_id=company AND cr.data_basis='COMPANY_SHARED' AND EXISTS (
                SELECT 1 FROM "${flyway:defaultSchema}".analysis_evidence_links l
                JOIN "${flyway:defaultSchema}".company_profile_revision_evidence pe ON pe.id=l.company_profile_revision_evidence_id
                JOIN "${flyway:defaultSchema}".company_evidence e ON e.id=pe.company_evidence_id
                LEFT JOIN "${flyway:defaultSchema}".user_supplements s ON s.id=e.user_supplement_id
                LEFT JOIN "${flyway:defaultSchema}".company_document_value_reviews vr ON vr.id=s.company_document_value_review_id
                LEFT JOIN "${flyway:defaultSchema}".company_document_extracted_values ev ON ev.id=vr.company_document_extracted_value_id
                LEFT JOIN "${flyway:defaultSchema}".company_document_extraction_runs er ON er.id=ev.company_document_extraction_run_id
                LEFT JOIN "${flyway:defaultSchema}".company_documents d ON d.id=er.company_document_id
                LEFT JOIN "${flyway:defaultSchema}".company_members m ON m.id=target AND kind='COMPANY_MEMBER'
                WHERE l.analysis_id=a.id AND e.company_id=company AND (
                    -- The public target is the stable item_id, not a version row's id.
                    -- Follow evidence from every retained version of that item.
                    (kind='COMPANY_PROFILE_ITEM' AND s.item_id=target) OR
                    (kind='COMPANY_DOCUMENT' AND d.id=target) OR
                    (kind='COMPANY_MEMBER' AND m.company_id=company AND
                        (s.author_user_id=m.user_id OR d.uploaded_by_user_id=m.user_id)))
           )))
$$;

CREATE FUNCTION sp_invalidate_analyses(
    p_invalidation_id uuid,p_reason text,p_target_type text,p_target_id uuid,
    p_company_id uuid,p_producer text,p_occurred_at timestamptz,p_data_basis text DEFAULT NULL)
RETURNS integer LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE previous "${flyway:defaultSchema}".analysis_invalidations%ROWTYPE; revs uuid[]; before_ids uuid[]; after_ids uuid[];
        target record; affected integer;
BEGIN
    PERFORM "${flyway:defaultSchema}".fn_be3_lock_invalidation_id(p_invalidation_id);
    SELECT * INTO previous FROM "${flyway:defaultSchema}".analysis_invalidations WHERE id=p_invalidation_id;
    IF FOUND THEN
        IF (previous.reason,previous.target_type,previous.target_id,previous.company_id,
            previous.requested_by_module,previous.occurred_at,previous.data_basis) IS DISTINCT FROM
           (p_reason,p_target_type,p_target_id,p_company_id,p_producer,p_occurred_at,p_data_basis) THEN
            RAISE EXCEPTION 'Invalidation ID reused with a different request' USING ERRCODE='23514';
        END IF;
        RETURN previous.invalidated_analysis_count;
    END IF;
    SELECT array_agg(analysis_id ORDER BY analysis_id),array_agg(DISTINCT opportunity_revision_id)
    INTO before_ids,revs FROM "${flyway:defaultSchema}".fn_be3_invalidation_targets(p_target_type,p_target_id,p_company_id);
    IF p_target_type='NOTICE' THEN
        -- Include versions with no pointer yet: block a concurrent first publication too.
        SELECT array_agg(id) INTO revs FROM "${flyway:defaultSchema}".opportunity_revision WHERE opportunity_id=p_target_id;
    END IF;
    PERFORM "${flyway:defaultSchema}".fn_be3_lock_revision_chain(revs,p_target_type='NOTICE');
    SELECT array_agg(analysis_id ORDER BY analysis_id) INTO after_ids
    FROM "${flyway:defaultSchema}".fn_be3_invalidation_targets(p_target_type,p_target_id,p_company_id);
    IF NOT (COALESCE(after_ids,ARRAY[]::uuid[]) <@ COALESCE(before_ids,ARRAY[]::uuid[])) THEN
        RAISE EXCEPTION 'Invalidation targets changed before lower locks; retry' USING ERRCODE='40001';
    END IF;
    PERFORM c.id FROM "${flyway:defaultSchema}".companies c WHERE c.id=p_company_id OR c.id IN (
        SELECT company_id FROM "${flyway:defaultSchema}".fn_be3_invalidation_targets(p_target_type,p_target_id,p_company_id))
        ORDER BY c.id FOR UPDATE;
    FOR target IN SELECT DISTINCT company_id,opportunity_id,data_basis
        FROM "${flyway:defaultSchema}".fn_be3_invalidation_targets(p_target_type,p_target_id,p_company_id)
        ORDER BY company_id,opportunity_id,data_basis LOOP
        PERFORM "${flyway:defaultSchema}".fn_lock_company_opportunity_basis(target.company_id,target.opportunity_id,target.data_basis);
    END LOOP;
    PERFORM cr.id FROM "${flyway:defaultSchema}".current_recommendations cr WHERE cr.analysis_id=ANY(before_ids)
        ORDER BY cr.company_id,cr.opportunity_id,cr.data_basis FOR UPDATE;
    PERFORM a.id FROM "${flyway:defaultSchema}".company_opportunity_analyses a WHERE a.id=ANY(before_ids) ORDER BY a.id FOR UPDATE;
    SELECT array_agg(analysis_id ORDER BY analysis_id) INTO after_ids
    FROM "${flyway:defaultSchema}".fn_be3_invalidation_targets(p_target_type,p_target_id,p_company_id);
    IF NOT (COALESCE(after_ids,ARRAY[]::uuid[]) <@ COALESCE(before_ids,ARRAY[]::uuid[])) THEN
        RAISE EXCEPTION 'Invalidation target set grew during locking; retry entire transaction' USING ERRCODE='40001';
    END IF;
    affected:=COALESCE(cardinality(after_ids),0);
    INSERT INTO "${flyway:defaultSchema}".analysis_invalidations
        (id,reason,target_type,target_id,company_id,data_basis,requested_by_module,
         invalidated_analysis_count,occurred_at,processed_at)
    VALUES(p_invalidation_id,p_reason,p_target_type,p_target_id,p_company_id,p_data_basis,p_producer,
           affected,p_occurred_at,statement_timestamp());
    UPDATE "${flyway:defaultSchema}".company_opportunity_analyses SET current_validity='INVALIDATED',invalidation_id=p_invalidation_id,
        invalidation_reason=p_reason,invalidated_at=statement_timestamp() WHERE id=ANY(after_ids);
    UPDATE "${flyway:defaultSchema}".current_recommendations SET publication_status='BLOCKED',blocked_at=statement_timestamp(),block_reason=p_reason
    WHERE analysis_id=ANY(after_ids);
    RETURN affected;
END;
$$;
REVOKE ALL ON FUNCTION sp_invalidate_analyses(uuid,text,text,uuid,uuid,text,timestamptz,text) FROM PUBLIC;

-- No application execution until phase-2 integrity installation and explicit activation.
DO $phase1_function_acl$
DECLARE f record;
BEGIN
    FOR f IN SELECT p.oid,p.oid::regprocedure AS signature FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
        WHERE n.nspname='${flyway:defaultSchema}' AND p.proname=ANY(ARRAY['fn_be3_lock_invalidation_id','fn_be3_invalidation_targets','sp_invalidate_analyses']) LOOP
        EXECUTE format('REVOKE ALL ON FUNCTION %s FROM PUBLIC',f.signature);
        IF EXISTS(SELECT FROM pg_roles WHERE rolname='sai42_app') THEN
            EXECUTE format('REVOKE ALL ON FUNCTION %s FROM sai42_app',f.signature);
            IF has_function_privilege('sai42_app',f.oid,'EXECUTE') THEN
                RAISE EXCEPTION 'Inactive BE3 function executable through role inheritance: %',f.signature USING ERRCODE='42501';
            END IF;
        END IF;
    END LOOP;
END;
$phase1_function_acl$;

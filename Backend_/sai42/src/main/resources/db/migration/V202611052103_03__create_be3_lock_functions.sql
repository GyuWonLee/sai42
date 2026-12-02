-- BE3 phase 1 / C02, PostgreSQL 16. Definitions only; application writes and workflows remain disabled.
-- Phase-2 FKs, integrity triggers, publication/block workflows and activation grants are deliberately absent.
CREATE FUNCTION fn_be3_lock_revision_chain(revisions uuid[], exclusive_lock boolean DEFAULT false)
RETURNS void LANGUAGE plpgsql VOLATILE
SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE ids uuid[];
BEGIN
    WITH RECURSIVE chain AS (
        SELECT id,parent_opportunity_revision_id FROM "${flyway:defaultSchema}".opportunity_revision WHERE id=ANY(revisions)
        UNION
        SELECT p.id,p.parent_opportunity_revision_id FROM "${flyway:defaultSchema}".opportunity_revision p
        JOIN chain c ON c.parent_opportunity_revision_id=p.id
    ) SELECT array_agg(id) INTO ids FROM chain;
    IF exclusive_lock THEN
        PERFORM o.id FROM "${flyway:defaultSchema}".opportunity o WHERE o.id IN (
            SELECT opportunity_id FROM "${flyway:defaultSchema}".opportunity_revision WHERE id=ANY(ids)) ORDER BY o.id FOR UPDATE;
        PERFORM r.id FROM "${flyway:defaultSchema}".opportunity_revision r WHERE r.id=ANY(ids)
            ORDER BY r.opportunity_id,r.revision_no FOR UPDATE;
    ELSE
        PERFORM o.id FROM "${flyway:defaultSchema}".opportunity o WHERE o.id IN (
            SELECT opportunity_id FROM "${flyway:defaultSchema}".opportunity_revision WHERE id=ANY(ids)) ORDER BY o.id FOR SHARE;
        PERFORM r.id FROM "${flyway:defaultSchema}".opportunity_revision r WHERE r.id=ANY(ids)
            ORDER BY r.opportunity_id,r.revision_no FOR SHARE;
    END IF;
END;
$$;
CREATE FUNCTION fn_lock_company_opportunity_basis(company uuid, opportunity uuid, basis text)
RETURNS void LANGUAGE plpgsql VOLATILE STRICT SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
BEGIN
    IF basis NOT IN ('PUBLIC_ONLY','COMPANY_SHARED') THEN
        RAISE EXCEPTION 'Invalid dataBasis' USING ERRCODE='22023';
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended(
        'sai42/be3/company-opportunity-basis/' || company::text || '/' || opportunity::text || '/' || basis, 0));
END;
$$;
CREATE FUNCTION fn_be3_lock_dispatch_id(dispatch uuid) RETURNS void
LANGUAGE sql VOLATILE STRICT SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
    SELECT pg_advisory_xact_lock(hashtextextended('sai42/be3/dispatch/'||dispatch::text,0))
$$;
CREATE FUNCTION fn_be3_lock_job_queue_key(company uuid, basis text, context_hash text, rules text) RETURNS void
LANGUAGE sql VOLATILE STRICT SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
    SELECT pg_advisory_xact_lock(hashtextextended(
        'sai42/be3/job-queue/'||company::text||'/'||basis||'/'||context_hash||'/'||rules,0))
$$;

-- No application execution until phase-2 integrity installation and explicit activation.
DO $phase1_function_acl$
DECLARE f record;
BEGIN
    FOR f IN SELECT p.oid,p.oid::regprocedure AS signature FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
        WHERE n.nspname='${flyway:defaultSchema}' AND p.proname=ANY(ARRAY['fn_be3_lock_revision_chain','fn_lock_company_opportunity_basis','fn_be3_lock_dispatch_id','fn_be3_lock_job_queue_key']) LOOP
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

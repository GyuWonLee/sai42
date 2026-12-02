-- BE3 phase 1 / C02, PostgreSQL 16. Definitions only; application writes and workflows remain disabled.
-- Phase-2 FKs, integrity triggers, publication/block workflows and activation grants are deliberately absent.
CREATE FUNCTION fn_check_quality_decision_json(doc jsonb, require_final boolean DEFAULT false)
RETURNS boolean LANGUAGE plpgsql IMMUTABLE STRICT SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE part jsonb; phase text; analysis_allowed boolean; publication_allowed boolean; reason text;
BEGIN
    IF jsonb_typeof(doc) IS DISTINCT FROM 'object'
       OR NOT(doc ?& ARRAY['schema_version','start'])
       OR doc - ARRAY['schema_version','start','final'] <> '{}'::jsonb
       OR jsonb_typeof(doc->'schema_version') IS DISTINCT FROM 'number'
       OR (doc->'schema_version')::text IS DISTINCT FROM '1'
       OR (require_final AND NOT(doc ? 'final')) THEN RETURN false; END IF;
    FOREACH phase IN ARRAY ARRAY['start','final'] LOOP
        IF NOT(doc ? phase) THEN CONTINUE; END IF;
        part:=doc->phase;
        IF jsonb_typeof(part) IS DISTINCT FROM 'object'
           OR NOT(part ?& ARRAY['policy_version','allowed_for_analysis','allowed_for_publication','reason_code'])
           OR part - ARRAY['policy_version','allowed_for_analysis','allowed_for_publication','reason_code'] <> '{}'::jsonb
           OR jsonb_typeof(part->'allowed_for_analysis') IS DISTINCT FROM 'boolean'
           OR jsonb_typeof(part->'allowed_for_publication') IS DISTINCT FROM 'boolean' THEN RETURN false; END IF;
        analysis_allowed:=(part->>'allowed_for_analysis')::boolean;
        publication_allowed:=(part->>'allowed_for_publication')::boolean;
        IF publication_allowed AND NOT analysis_allowed THEN RETURN false; END IF;
        reason:=part->>'reason_code';
        IF reason='POLICY_MISSING' THEN
            IF part->'policy_version' IS DISTINCT FROM 'null'::jsonb OR analysis_allowed OR publication_allowed THEN RETURN false; END IF;
        ELSE
            IF jsonb_typeof(part->'policy_version') IS DISTINCT FROM 'string' OR btrim(part->>'policy_version')='' THEN RETURN false; END IF;
            IF analysis_allowed AND publication_allowed THEN
                IF part->'reason_code' IS DISTINCT FROM 'null'::jsonb THEN RETURN false; END IF;
            ELSIF jsonb_typeof(part->'reason_code') IS DISTINCT FROM 'string'
               OR reason !~ '^[A-Z][A-Z0-9_]{1,63}$' THEN RETURN false;
            END IF;
        END IF;
    END LOOP;
    RETURN true;
END;
$$;

-- No application execution until phase-2 integrity installation and explicit activation.
DO $phase1_function_acl$
DECLARE f record;
BEGIN
    FOR f IN SELECT p.oid,p.oid::regprocedure AS signature FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
        WHERE n.nspname='${flyway:defaultSchema}' AND p.proname=ANY(ARRAY['fn_check_quality_decision_json']) LOOP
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

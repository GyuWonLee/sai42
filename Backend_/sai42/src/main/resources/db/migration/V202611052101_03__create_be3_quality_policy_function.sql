-- BE3 phase 1 / C02, PostgreSQL 16. Definitions only; application writes and workflows remain disabled.
-- Phase-2 FKs, integrity triggers, publication/block workflows and activation grants are deliberately absent.
CREATE FUNCTION fn_quality_policy(p_overall_status text, p_quality_state_json jsonb)
RETURNS TABLE(allowed_for_analysis boolean, allowed_for_publication boolean, reason_code text, policy_version text)
LANGUAGE plpgsql STABLE SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE policy record; stage jsonb; state text;
BEGIN
    SELECT q.policy_version,q.rules_json INTO policy FROM "${flyway:defaultSchema}".quality_policies q WHERE q.is_current;
    IF NOT FOUND THEN RETURN QUERY SELECT false,false,'POLICY_MISSING'::text,NULL::text; RETURN; END IF;
    IF jsonb_typeof(policy.rules_json->'schemaVersion') IS DISTINCT FROM 'number'
       OR (policy.rules_json->'schemaVersion')::text IS DISTINCT FROM '1'
       OR jsonb_typeof(policy.rules_json->'requiredStages') IS DISTINCT FROM 'array'
       OR jsonb_array_length(policy.rules_json->'requiredStages')=0
       OR jsonb_typeof(policy.rules_json->'allowedStageStates') IS DISTINCT FROM 'array'
       OR jsonb_array_length(policy.rules_json->'allowedStageStates')=0
       OR jsonb_typeof(policy.rules_json->'requiredReview') IS DISTINCT FROM 'string'
       OR jsonb_typeof(policy.rules_json->'requiredOverall') IS DISTINCT FROM 'string'
       OR jsonb_typeof(policy.rules_json->'allowAnalysis') IS DISTINCT FROM 'boolean'
       OR jsonb_typeof(policy.rules_json->'allowPublication') IS DISTINCT FROM 'boolean'
       OR policy.rules_json->'defaultDeny' IS DISTINCT FROM 'true'::jsonb THEN
        RAISE EXCEPTION 'Invalid installed quality policy' USING ERRCODE='55000';
    END IF;
    -- Check all missing stages before checking disallowed values: deterministic reason priority.
    FOR stage IN SELECT value FROM jsonb_array_elements(policy.rules_json->'requiredStages') LOOP
        IF jsonb_typeof(stage)<>'string' THEN RAISE EXCEPTION 'Invalid quality stage policy' USING ERRCODE='55000'; END IF;
        IF jsonb_typeof(p_quality_state_json) IS DISTINCT FROM 'object'
           OR NOT(p_quality_state_json ? (stage#>>'{}')) OR p_quality_state_json->(stage#>>'{}')='null'::jsonb THEN
            RETURN QUERY SELECT false,false,'STAGE_MISSING'::text,policy.policy_version::text; RETURN;
        END IF;
    END LOOP;
    FOR stage IN SELECT value FROM jsonb_array_elements(policy.rules_json->'requiredStages') LOOP
        state:=p_quality_state_json->>(stage#>>'{}');
        IF jsonb_typeof(p_quality_state_json->(stage#>>'{}')) IS DISTINCT FROM 'string'
           OR NOT(policy.rules_json->'allowedStageStates' @> jsonb_build_array(state)) THEN
            RETURN QUERY SELECT false,false,'STAGE_NOT_ALLOWED'::text,policy.policy_version::text; RETURN;
        END IF;
    END LOOP;
    IF jsonb_typeof(p_quality_state_json->'review_status') IS DISTINCT FROM 'string'
       OR p_quality_state_json->>'review_status' IS DISTINCT FROM policy.rules_json->>'requiredReview' THEN
        RETURN QUERY SELECT false,false,'REVIEW_NOT_APPROVED'::text,policy.policy_version::text; RETURN;
    END IF;
    IF p_overall_status IS DISTINCT FROM policy.rules_json->>'requiredOverall' THEN
        RETURN QUERY SELECT false,false,'OVERALL_NOT_READY'::text,policy.policy_version::text; RETURN;
    END IF;
    IF policy.rules_json->'allowAnalysis' IS DISTINCT FROM 'true'::jsonb
       OR policy.rules_json->'allowPublication' IS DISTINCT FROM 'true'::jsonb THEN
        RAISE EXCEPTION 'Policy schema v1 requires both allow flags' USING ERRCODE='55000';
    END IF;
    RETURN QUERY SELECT true,true,NULL::text,policy.policy_version::text;
END;
$$;

-- No application execution until phase-2 integrity installation and explicit activation.
DO $phase1_function_acl$
DECLARE f record;
BEGIN
    FOR f IN SELECT p.oid,p.oid::regprocedure AS signature FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
        WHERE n.nspname='${flyway:defaultSchema}' AND p.proname=ANY(ARRAY['fn_quality_policy']) LOOP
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

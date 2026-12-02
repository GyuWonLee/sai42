-- BE3 phase 1 / C02, PostgreSQL 16. Definitions only; application writes and workflows remain disabled.
-- Phase-2 FKs, integrity triggers, publication/block workflows and activation grants are deliberately absent.
CREATE TABLE quality_policies (
    id uuid NOT NULL PRIMARY KEY,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    policy_version text NOT NULL CHECK (btrim(policy_version) <> ''),
    is_current boolean NOT NULL DEFAULT false,
    rules_json jsonb NOT NULL CHECK (jsonb_typeof(rules_json) = 'object'),
    description text,
    activated_at timestamptz,
    retired_at timestamptz,
    UNIQUE (policy_version),
    CHECK (NOT is_current OR activated_at IS NOT NULL),
    CHECK (retired_at IS NULL OR (activated_at IS NOT NULL AND activated_at <= retired_at))
);

CREATE UNIQUE INDEX uqx_quality_policies_current ON quality_policies ((true)) WHERE is_current;

CREATE FUNCTION fn_be3_quality_policy_immutable() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
BEGIN
    IF TG_OP='DELETE' THEN
        RAISE EXCEPTION 'Quality policy history cannot be deleted' USING ERRCODE='23514';
    END IF;
    IF (to_jsonb(NEW)-ARRAY['is_current','activated_at','retired_at']) IS DISTINCT FROM
       (to_jsonb(OLD)-ARRAY['is_current','activated_at','retired_at']) THEN
        RAISE EXCEPTION 'Quality policy body is immutable; insert a new policy version' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER tg_policy_immutable BEFORE UPDATE OR DELETE ON quality_policies
FOR EACH ROW EXECUTE FUNCTION fn_be3_quality_policy_immutable();

INSERT INTO quality_policies(id,policy_version,is_current,rules_json,description,activated_at)
VALUES (
    'a8f0a506-08e3-4c5f-a133-000000000001',
    'v1',
    true,
    '{
      "schemaVersion": 1,
      "requiredStages": ["collection_status", "extraction_status", "normalization_status"],
      "allowedStageStates": ["SUCCEEDED", "NOT_APPLICABLE"],
      "requiredReview": "APPROVED",
      "requiredOverall": "READY",
      "allowAnalysis": true,
      "allowPublication": true,
      "defaultDeny": true
    }'::jsonb,
    'ERD v1 analysis/publication quality policy; NOT_APPLICABLE requires verified applicability evidence.',
    CURRENT_TIMESTAMP
);

-- Phase 1 is inactive: remove even ALTER DEFAULT PRIVILEGES grants in the creation transaction.
DO $phase1_acl$
DECLARE object_name text; seq record;
BEGIN
    FOREACH object_name IN ARRAY ARRAY['quality_policies'] LOOP
        EXECUTE format('REVOKE ALL ON TABLE %I.%I FROM PUBLIC', '${flyway:defaultSchema}', object_name);
        IF EXISTS (SELECT FROM pg_roles WHERE rolname='sai42_app') THEN
            EXECUTE format('REVOKE ALL ON TABLE %I.%I FROM sai42_app', '${flyway:defaultSchema}', object_name);
            IF has_table_privilege('sai42_app', format('%I.%I','${flyway:defaultSchema}',object_name), 'SELECT')
               OR has_table_privilege('sai42_app', format('%I.%I','${flyway:defaultSchema}',object_name), 'INSERT')
               OR has_table_privilege('sai42_app', format('%I.%I','${flyway:defaultSchema}',object_name), 'UPDATE')
               OR has_table_privilege('sai42_app', format('%I.%I','${flyway:defaultSchema}',object_name), 'DELETE')
               OR has_table_privilege('sai42_app', format('%I.%I','${flyway:defaultSchema}',object_name), 'TRUNCATE') THEN
                RAISE EXCEPTION 'Inactive BE3 object still accessible through role inheritance: %',object_name USING ERRCODE='42501';
            END IF;
        END IF;
    END LOOP;
    FOR seq IN SELECT DISTINCT n.nspname,c.relname,c.oid FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
        JOIN pg_depend d ON d.objid=c.oid AND d.classid='pg_class'::regclass AND d.refclassid='pg_class'::regclass
        JOIN pg_class t ON t.oid=d.refobjid JOIN pg_namespace tn ON tn.oid=t.relnamespace
        WHERE c.relkind='S' AND d.deptype IN ('a','i') AND tn.nspname='${flyway:defaultSchema}'
          AND t.relname=ANY(ARRAY['quality_policies']) LOOP
        EXECUTE format('REVOKE ALL ON SEQUENCE %I.%I FROM PUBLIC',seq.nspname,seq.relname);
        IF EXISTS (SELECT FROM pg_roles WHERE rolname='sai42_app') THEN
            EXECUTE format('REVOKE ALL ON SEQUENCE %I.%I FROM sai42_app',seq.nspname,seq.relname);
            IF has_sequence_privilege('sai42_app',seq.oid,'SELECT') OR has_sequence_privilege('sai42_app',seq.oid,'USAGE') OR has_sequence_privilege('sai42_app',seq.oid,'UPDATE') THEN
                RAISE EXCEPTION 'Inactive BE3 sequence still writable' USING ERRCODE='42501';
            END IF;
        END IF;
    END LOOP;
END;
$phase1_acl$;

-- No application execution until phase-2 integrity installation and explicit activation.
DO $phase1_function_acl$
DECLARE f record;
BEGIN
    FOR f IN SELECT p.oid,p.oid::regprocedure AS signature FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
        WHERE n.nspname='${flyway:defaultSchema}' AND p.proname=ANY(ARRAY['fn_be3_quality_policy_immutable']) LOOP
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

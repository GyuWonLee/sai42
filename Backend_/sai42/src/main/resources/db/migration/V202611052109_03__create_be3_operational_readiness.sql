-- BE3 phase 1 / C02, PostgreSQL 16. Definitions only; application writes and workflows remain disabled.
-- Phase-2 FKs, integrity triggers, publication/block workflows and activation grants are deliberately absent.
CREATE OR REPLACE VIEW v_operational_readiness WITH (security_invoker = true) AS
SELECT r.id                                         AS opportunity_revision_id,
       r.opportunity_id,
       r.quality_state_json->>'collection_status'    AS collection_status,
       r.quality_state_json->>'extraction_status'    AS extraction_status,
       r.quality_state_json->>'normalization_status' AS normalization_status,
       r.quality_state_json->>'review_status'        AS review_status,
       r.overall_status,
       r.current_transition_seq,
       p.allowed_for_analysis,
       p.allowed_for_publication,
       p.reason_code,
       p.policy_version
FROM opportunity_revision r
CROSS JOIN LATERAL fn_quality_policy(r.overall_status, r.quality_state_json) AS p;

-- Revoke default table ACLs on the view in its creation transaction as well.
DO $phase1_view_acl$
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE %I.v_operational_readiness FROM PUBLIC', '${flyway:defaultSchema}');
    IF EXISTS (SELECT FROM pg_roles WHERE rolname='sai42_app') THEN
        EXECUTE format('REVOKE ALL ON TABLE %I.v_operational_readiness FROM sai42_app', '${flyway:defaultSchema}');
        IF has_table_privilege('sai42_app', format('%I.v_operational_readiness','${flyway:defaultSchema}'), 'SELECT')
           OR has_table_privilege('sai42_app', format('%I.v_operational_readiness','${flyway:defaultSchema}'), 'INSERT')
           OR has_table_privilege('sai42_app', format('%I.v_operational_readiness','${flyway:defaultSchema}'), 'UPDATE')
           OR has_table_privilege('sai42_app', format('%I.v_operational_readiness','${flyway:defaultSchema}'), 'DELETE') THEN
            RAISE EXCEPTION 'Inactive BE3 view still accessible through role inheritance' USING ERRCODE='42501';
        END IF;
    END IF;
END;
$phase1_view_acl$;

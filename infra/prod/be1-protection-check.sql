WITH expected(name, append_only) AS (VALUES
('policy_document_versions',false),('user_consent_events',true),
('company_profile_revision_values',true),('company_profile_revision_evidence',true),
('be1_gms_usage_events',true)), objects AS (
SELECT *,to_regclass('public.'||name) AS oid FROM expected)
SELECT name,append_only,oid FROM objects WHERE oid IS NULL OR
NOT has_table_privilege('sai42_app',oid,'SELECT') OR
has_table_privilege('sai42_app',oid,'INSERT') IS DISTINCT FROM append_only OR
(NOT append_only AND has_any_column_privilege('sai42_app',oid,'INSERT')) OR
has_table_privilege('sai42_app',oid,'UPDATE,DELETE,TRUNCATE') OR
has_any_column_privilege('sai42_app',oid,'UPDATE');

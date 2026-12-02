-- 2단계 전용: 역할 속성과 접근 선행 조건만 확인하며, 3단계 원장 권한은 요구하지 않는다.
WITH expected(name) AS (VALUES ('sai42_be3_llm_worker'),('sai42_be3_llm_recovery'),('sai42_be3_llm_cost_approval')),
owners AS (SELECT DISTINCT relowner FROM pg_class WHERE oid IN ('public.analysis_llm_ledger'::regclass,'public.company_opportunity_analyses'::regclass))
SELECT e.name, r.oid IS NULL AS missing,r.rolcanlogin,r.rolsuper,r.rolcreatedb,r.rolcreaterole,r.rolbypassrls,r.rolreplication,
CASE WHEN r.oid IS NOT NULL THEN has_database_privilege(r.oid,current_database(),'CONNECT') END AS can_connect
FROM expected e LEFT JOIN pg_roles r ON r.rolname=e.name
WHERE r.oid IS NULL OR NOT r.rolcanlogin OR r.rolsuper OR r.rolcreatedb OR r.rolcreaterole OR r.rolbypassrls OR r.rolreplication
OR NOT has_database_privilege(r.oid,current_database(),'CONNECT')
OR EXISTS(SELECT 1 FROM pg_namespace n WHERE n.nspname !~ '^pg_' AND n.nspname<>'information_schema' AND has_schema_privilege(r.oid,n.oid,'CREATE'))
OR EXISTS(SELECT 1 FROM owners o WHERE pg_has_role(r.oid,o.relowner,'MEMBER'))
OR EXISTS(SELECT 1 FROM pg_roles other JOIN expected x ON x.name=other.rolname WHERE other.oid<>r.oid AND pg_has_role(r.oid,other.oid,'MEMBER'));

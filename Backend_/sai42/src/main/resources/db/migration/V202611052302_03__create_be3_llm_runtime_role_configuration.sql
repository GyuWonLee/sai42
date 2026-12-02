-- Definition only. No activation, no credentials and no invented provider limits.
-- Separate LOGIN principals are required for worker/recovery/cost approval.
CREATE FUNCTION sp_configure_be3_llm_runtime_roles(worker_role name,recovery_role name,cost_role name,stage_limits jsonb)
RETURNS void LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE owner_name name; principal name; r record; col record; stage_name text; limits jsonb;
BEGIN
 SELECT pg_get_userbyid(relowner) INTO owner_name FROM pg_class WHERE oid='"${flyway:defaultSchema}".analysis_llm_ledger'::regclass;
 IF session_user<>owner_name THEN RAISE EXCEPTION 'Only ledger owner configures runtime roles' USING ERRCODE='42501'; END IF;
 IF worker_role IS NULL OR recovery_role IS NULL OR cost_role IS NULL OR
    worker_role=recovery_role OR worker_role=cost_role OR recovery_role=cost_role THEN
   RAISE EXCEPTION 'Three distinct runtime principals required' USING ERRCODE='22023'; END IF;
 IF "${flyway:defaultSchema}".fn_be3_llm_keys(stage_limits,ARRAY['EXTRACTION','EVIDENCE_SELECTION','CLASSIFICATION','PLAN','SCORING']) IS DISTINCT FROM true THEN
   RAISE EXCEPTION 'Explicit local byte budgets required for every stage' USING ERRCODE='22023'; END IF;
 FOREACH stage_name IN ARRAY ARRAY['EXTRACTION','EVIDENCE_SELECTION','CLASSIFICATION','PLAN','SCORING'] LOOP
   limits:=stage_limits->stage_name;
   IF "${flyway:defaultSchema}".fn_be3_llm_keys(limits,ARRAY['requestMaxBytes','responseMaxBytes']) IS DISTINCT FROM true
      OR jsonb_typeof(limits->'requestMaxBytes') IS DISTINCT FROM 'number'
      OR jsonb_typeof(limits->'responseMaxBytes') IS DISTINCT FROM 'number'
      OR (limits->>'requestMaxBytes') !~ '^[1-9][0-9]*$' OR (limits->>'responseMaxBytes') !~ '^[1-9][0-9]*$'
      OR (limits->>'requestMaxBytes')::numeric>67108864 OR (limits->>'responseMaxBytes')::numeric>67108864 THEN
     RAISE EXCEPTION 'Invalid local byte budget (1..64 MiB)' USING ERRCODE='22023'; END IF;
 END LOOP;
 FOREACH principal IN ARRAY ARRAY[worker_role,recovery_role,cost_role] LOOP
   SELECT * INTO r FROM pg_roles WHERE rolname=principal;
   IF NOT FOUND THEN RAISE EXCEPTION 'Unknown runtime role' USING ERRCODE='22023'; END IF;
   IF r.rolsuper OR r.rolcreaterole OR r.rolcreatedb OR r.rolbypassrls OR NOT r.rolcanlogin
      OR pg_has_role(principal,owner_name,'MEMBER') OR has_schema_privilege(principal,'${flyway:defaultSchema}','CREATE')
      OR principal<>worker_role AND pg_has_role(worker_role,principal,'MEMBER')
      OR principal<>recovery_role AND pg_has_role(recovery_role,principal,'MEMBER')
      OR principal<>cost_role AND pg_has_role(cost_role,principal,'MEMBER') THEN
     RAISE EXCEPTION 'Runtime roles must not inherit privileged/other workflow roles' USING ERRCODE='42501'; END IF;
   EXECUTE format('REVOKE ALL ON TABLE "${flyway:defaultSchema}".analysis_llm_ledger FROM %I',principal);
   -- Remove any old column grants too; table-level REVOKE does not remove them.
   FOR col IN SELECT attname FROM pg_attribute WHERE attrelid='"${flyway:defaultSchema}".analysis_llm_ledger'::regclass AND attnum>0 AND NOT attisdropped LOOP
     EXECUTE format('REVOKE ALL (%I) ON TABLE "${flyway:defaultSchema}".analysis_llm_ledger FROM %I',col.attname,principal);
   END LOOP;
   EXECUTE format('GRANT USAGE ON SCHEMA %I TO %I','${flyway:defaultSchema}',principal);
   EXECUTE format('GRANT SELECT(id,analysis_id,kind,stage,request_id,attempt_no,input_hash,input_checksum,manifest_checksum,plan_id,plan_hash,transport_status,
     validation_status,failure_kind,fencing_seq,lease_expires_at,access_blocked_at,purged_at,created_at,updated_at)
     ON "${flyway:defaultSchema}".analysis_llm_ledger TO %I',principal);
   EXECUTE format('GRANT EXECUTE ON FUNCTION "${flyway:defaultSchema}".sp_be3_llm_record_call(uuid,integer,text,jsonb) TO %I',principal);
   IF has_table_privilege(principal,'"${flyway:defaultSchema}".analysis_llm_ledger','INSERT,UPDATE,DELETE,TRUNCATE')
      OR has_column_privilege(principal,'"${flyway:defaultSchema}".analysis_llm_ledger','request_body','SELECT')
      OR has_column_privilege(principal,'"${flyway:defaultSchema}".analysis_llm_ledger','response_body_bytes','SELECT') THEN
     RAISE EXCEPTION 'Inherited/default ACL defeats ledger privilege boundary' USING ERRCODE='42501'; END IF;
 END LOOP;
 EXECUTE format('GRANT EXECUTE ON FUNCTION "${flyway:defaultSchema}".sp_be3_llm_register_plan(uuid,jsonb,text,jsonb,text) TO %I',worker_role);
 EXECUTE format('GRANT EXECUTE ON FUNCTION "${flyway:defaultSchema}".sp_be3_llm_read_call(uuid) TO %I,%I',worker_role,recovery_role);
 EXECUTE format('GRANT EXECUTE ON FUNCTION "${flyway:defaultSchema}".sp_be3_llm_read_plan(uuid) TO %I,%I',worker_role,recovery_role);
 -- Protected owner-managed configuration, not caller-settable session variables or payload flags.
 EXECUTE format('CREATE OR REPLACE FUNCTION "${flyway:defaultSchema}".fn_be3_llm_role_allowed(action text) RETURNS boolean
   LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS %L',
   format('SELECT session_user=%L OR CASE action WHEN ''WORKER'' THEN session_user=%L
      WHEN ''RECOVERY'' THEN session_user=%L WHEN ''COST_APPROVAL'' THEN session_user=%L ELSE false END',
      owner_name,worker_role,recovery_role,cost_role));
 EXECUTE format('CREATE OR REPLACE FUNCTION "${flyway:defaultSchema}".fn_be3_llm_limits(stage text) RETURNS jsonb
   LANGUAGE sql STABLE SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS %L',format('SELECT %L::jsonb->stage',stage_limits::text));
END $$;
REVOKE ALL ON FUNCTION sp_configure_be3_llm_runtime_roles(name,name,name,jsonb) FROM PUBLIC;

-- Useful after common grants have run again: fail instead of silently broadening access.
CREATE FUNCTION sp_check_be3_llm_runtime_role(runtime_role name) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE c record; f record;
BEGIN
 IF session_user<>pg_get_userbyid((SELECT relowner FROM pg_class WHERE oid='"${flyway:defaultSchema}".analysis_llm_ledger'::regclass)) THEN
   RAISE EXCEPTION 'Only owner verifies runtime ACL' USING ERRCODE='42501'; END IF;
 IF NOT EXISTS(SELECT FROM pg_roles WHERE rolname=runtime_role) THEN RAISE EXCEPTION 'Unknown role'; END IF;
 IF has_schema_privilege(runtime_role,'${flyway:defaultSchema}','CREATE') OR has_table_privilege(runtime_role,'"${flyway:defaultSchema}".analysis_llm_ledger','INSERT,UPDATE,DELETE,TRUNCATE') THEN
   RAISE EXCEPTION 'Unsafe ledger DML/schema privilege' USING ERRCODE='42501'; END IF;
 FOR c IN SELECT attname FROM pg_attribute WHERE attrelid='"${flyway:defaultSchema}".analysis_llm_ledger'::regclass AND attnum>0 AND NOT attisdropped LOOP
   IF has_column_privilege(runtime_role,'"${flyway:defaultSchema}".analysis_llm_ledger',c.attname,'INSERT,UPDATE') OR
      c.attname IN ('request_body_bytes','request_body','response_body_bytes','response_envelope','model_content',
         'validated_result_json','plan_json','plan_canonical_text','manifest_json','manifest_canonical_text','source_refs_json')
      AND has_column_privilege(runtime_role,'"${flyway:defaultSchema}".analysis_llm_ledger',c.attname,'SELECT') THEN
     RAISE EXCEPTION 'Unsafe ledger column privilege: %',c.attname USING ERRCODE='42501'; END IF;
 END LOOP;
 FOR f IN SELECT oid::regprocedure signature,proowner FROM pg_proc WHERE pronamespace='${flyway:defaultSchema}'::regnamespace
   AND proname IN ('sp_be3_llm_purge','sp_configure_be3_llm_runtime_roles','sp_check_be3_llm_runtime_role') LOOP
   IF pg_has_role(runtime_role,pg_get_userbyid(f.proowner),'MEMBER') OR has_function_privilege(runtime_role,f.signature,'EXECUTE') THEN
     RAISE EXCEPTION 'Unsafe private LLM workflow privilege: %',f.signature USING ERRCODE='42501'; END IF;
 END LOOP;
END $$;
REVOKE ALL ON FUNCTION sp_check_be3_llm_runtime_role(name) FROM PUBLIC;
DO $$ DECLARE f record; r record; BEGIN
 FOR f IN SELECT p.oid,p.oid::regprocedure signature,p.proowner,p.proacl FROM pg_proc p
 WHERE pronamespace='${flyway:defaultSchema}'::regnamespace AND proname IN
 ('sp_configure_be3_llm_runtime_roles','sp_check_be3_llm_runtime_role') LOOP
   FOR r IN SELECT DISTINCT pg_get_userbyid(grantee) role_name FROM aclexplode(f.proacl)
       WHERE grantee<>0 AND grantee<>f.proowner LOOP
     EXECUTE format('REVOKE ALL ON FUNCTION %s FROM %I',f.signature,r.role_name);
   END LOOP;
 END LOOP;
END $$;

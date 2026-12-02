-- Test-only snapshot; not an operational Flyway migration.
-- Analysis JSON contract functions (ERD 2026-10-28: "문맥 정규화 v1", "result_summary_json v1", 5장).
-- Draft outside Flyway. Run before 01. No extension is required: sha256() is a PostgreSQL built-in.
-- Context v1 implementation: PARTICIPATING_COMPANY / SINGLE (user-authorized proposal implementation).

-- Validates the NORMALIZED stored form only (three keys, schema_version text exactly 1). Defaults are not applied here.
CREATE OR REPLACE FUNCTION fn_check_application_context_json(doc jsonb) RETURNS boolean
LANGUAGE plpgsql IMMUTABLE STRICT AS $$
BEGIN
 IF jsonb_typeof(doc)<>'object' THEN RETURN false; END IF;
 RETURN COALESCE(doc ?& ARRAY['schema_version','application_role','application_scope']
   AND (doc - ARRAY['schema_version','application_role','application_scope'])='{}'::jsonb
   AND jsonb_typeof(doc->'schema_version')='number' AND (doc->'schema_version')::text='1'
   AND jsonb_typeof(doc->'application_role')='string' AND doc->>'application_role'='PARTICIPATING_COMPANY'
   AND jsonb_typeof(doc->'application_scope')='string'
   AND doc->>'application_scope'='SINGLE',false);
END;
$$;

-- V1 constants are frozen in the function body; no session configuration affects identity.
-- Future context versions must preserve this v1 normalization and its hash vectors.
CREATE OR REPLACE FUNCTION fn_be3_normalize_application_context(doc jsonb) RETURNS jsonb
LANGUAGE plpgsql IMMUTABLE STRICT SET search_path=pg_catalog,public,pg_temp AS $$
DECLARE role_value CONSTANT text := 'PARTICIPATING_COMPANY';
        scope_value CONSTANT text := 'SINGLE';
BEGIN
 IF jsonb_typeof(doc) IS DISTINCT FROM 'object' THEN
   RAISE EXCEPTION 'Application context must be an object' USING ERRCODE='22023';
 END IF;
 IF (doc - ARRAY['schema_version','application_role','application_scope'])<>'{}'::jsonb
    OR (doc ? 'schema_version' AND (jsonb_typeof(doc->'schema_version')<>'number' OR (doc->'schema_version')::text<>'1'))
    OR (doc ? 'application_role' AND (jsonb_typeof(doc->'application_role')<>'string' OR doc->>'application_role'<>role_value))
    OR (doc ? 'application_scope' AND (jsonb_typeof(doc->'application_scope')<>'string' OR doc->>'application_scope'<>scope_value)) THEN
   RAISE EXCEPTION 'Invalid application context v1' USING ERRCODE='22023';
 END IF;
 RETURN jsonb_build_object('schema_version',1,'application_role',role_value,'application_scope',scope_value);
END;
$$;

-- ERD 5장 fn_be3_application_context_hash: SHA-256 of the UTF-8 bytes of the normalized jsonb text.
-- jsonb text based contract (not generic canonical JSON); fixed-vector tests guard DB version changes.
CREATE OR REPLACE FUNCTION fn_be3_application_context_hash(doc jsonb) RETURNS text
LANGUAGE sql IMMUTABLE STRICT SET search_path=pg_catalog,public,pg_temp AS $$
    SELECT encode(sha256(convert_to(public.fn_be3_normalize_application_context(doc)::text,'UTF8')),'hex')
$$;

-- ERD "result_summary_json v1": structure/format only (IMMUTABLE STRICT, no table access).
-- Reference existence, same-analysis ownership, catalogue membership and flags recomputation are sp_finalize_analysis checks.
CREATE OR REPLACE FUNCTION fn_check_result_summary_json(doc jsonb) RETURNS boolean
LANGUAGE plpgsql IMMUTABLE STRICT AS $$
DECLARE list_key text; item jsonb; ref jsonb; sort jsonb; flags jsonb; key text; score jsonb;
BEGIN
 IF jsonb_typeof(doc)<>'object'
    OR NOT (doc ?& ARRAY['schema_version','reasons','company_strengths','required_actions','sorting_basis','flags'])
    OR (doc - ARRAY['schema_version','reasons','company_strengths','required_actions','sorting_basis','flags'])<>'{}'::jsonb
    OR jsonb_typeof(doc->'schema_version')<>'number' OR (doc->'schema_version')::text<>'1' THEN
   RETURN false;
 END IF;
 FOREACH list_key IN ARRAY ARRAY['reasons','company_strengths','required_actions'] LOOP
   IF jsonb_typeof(doc->list_key)<>'array' THEN RETURN false; END IF;
   FOR item IN SELECT value FROM jsonb_array_elements(doc->list_key) LOOP
     IF jsonb_typeof(item)<>'object' OR NOT (item ?& ARRAY['code','text','ref'])
        OR (item - ARRAY['code','text','ref'])<>'{}'::jsonb
        OR jsonb_typeof(item->'code')<>'string' OR (item->>'code') !~ '^[A-Z][A-Z0-9_]{1,63}$'
        OR jsonb_typeof(item->'text')<>'string' OR btrim(item->>'text')='' THEN
       RETURN false;
     END IF;
     ref:=item->'ref';
     IF jsonb_typeof(ref)<>'null' THEN
       IF jsonb_typeof(ref)<>'object' OR NOT (ref ?& ARRAY['type','id']) OR (ref - ARRAY['type','id'])<>'{}'::jsonb
          OR jsonb_typeof(ref->'type')<>'string'
          OR (ref->>'type') NOT IN ('ELIGIBILITY_RESULT','REQUIREMENT_RESULT','EVALUATION_PREPARATION_RESULT')
          OR jsonb_typeof(ref->'id')<>'string'
          OR (ref->>'id') !~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$' THEN
         RETURN false;
       END IF;
     END IF;
   END LOOP;
 END LOOP;
 sort:=doc->'sorting_basis';
 IF jsonb_typeof(sort)<>'object' OR NOT (sort ?& ARRAY['task_fit_score','eligibility_confirmation_ratio','effective_deadline_at'])
    OR (sort - ARRAY['task_fit_score','eligibility_confirmation_ratio','effective_deadline_at'])<>'{}'::jsonb THEN
   RETURN false;
 END IF;
 FOREACH key IN ARRAY ARRAY['task_fit_score','eligibility_confirmation_ratio'] LOOP
   score:=sort->key;
   IF jsonb_typeof(score)<>'null' THEN
     -- 0~1 JSON number already rounded half up to 4 decimals (trailing zeros optional).
     IF jsonb_typeof(score)<>'number' OR (score#>>'{}')::numeric<0 OR (score#>>'{}')::numeric>1
        OR scale((score#>>'{}')::numeric)>4 THEN
       RETURN false;
     END IF;
   END IF;
 END LOOP;
 IF jsonb_typeof(sort->'effective_deadline_at')<>'null' THEN
   -- RFC 3339 with a time zone (Z or ±HH:MM). Format only; no timestamptz cast in an IMMUTABLE function.
   IF jsonb_typeof(sort->'effective_deadline_at')<>'string'
      OR (sort->>'effective_deadline_at') !~* '^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\.[0-9]+)?(Z|[+-][0-9]{2}:[0-9]{2})$' THEN
     RETURN false;
   END IF;
 END IF;
 flags:=doc->'flags';
 IF jsonb_typeof(flags)<>'object' OR NOT (flags ?& ARRAY['needs_company_input','needs_source_review'])
    OR (flags - ARRAY['needs_company_input','needs_source_review'])<>'{}'::jsonb
    OR jsonb_typeof(flags->'needs_company_input')<>'boolean' OR jsonb_typeof(flags->'needs_source_review')<>'boolean' THEN
   RETURN false;
 END IF;
 RETURN true;
END;
$$;

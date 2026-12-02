-- 배포된 Migrate.java에서 도출한 검사이며, 확보하지 못한 BE2 원본 72개 검사와는 구분한다.
WITH objects AS (SELECT name,to_regclass('public.'||name) oid FROM unnest(ARRAY['entity_evidence','notice_document_parse_result','notice_document_parse_body','notice_parse_block','notice_document_current_parse','evidence_span','notice_structuring_call','notice_structuring_retry_approval']) name),
checks AS (
SELECT name||' '||privilege AS check_name, CASE WHEN oid IS NULL THEN NULL ELSE has_table_privilege('sai42_app',oid,privilege) END AS actual, privilege='SELECT' AS want
FROM objects CROSS JOIN unnest(ARRAY['SELECT','INSERT','UPDATE','DELETE','TRUNCATE']) privilege
UNION ALL SELECT name||' column '||privilege,CASE WHEN oid IS NULL THEN NULL ELSE has_any_column_privilege('sai42_app',oid,privilege) END,false
FROM objects CROSS JOIN unnest(ARRAY['INSERT','UPDATE']) privilege
UNION ALL SELECT signature,has_function_privilege('sai42_app',to_regprocedure(signature),'EXECUTE'),true FROM unnest(ARRAY['public.fn_be2_store_entity_evidence(uuid,jsonb)','public.fn_be2_seal_result_set(uuid,text,text)','public.fn_be2_store_parse_result(uuid,jsonb,jsonb,text)','public.fn_be2_apply_parse_selection(uuid,uuid)','public.fn_be2_record_parse_outcome(uuid,uuid,text)','public.fn_be2_set_evidence_availability(uuid,text,text)','public.fn_be2_prepare_structuring_call(uuid,uuid,text,text,text,text,bytea,text,integer,integer)','public.fn_be2_mark_structuring_call_sending(uuid,uuid)','public.fn_be2_close_structuring_call_not_sent(uuid,uuid,text)','public.fn_be2_record_structuring_call_result(uuid,uuid,text,integer,bytea,bigint,boolean,text,text,boolean,text,text,integer,integer)','public.fn_be2_reclaim_structuring_attempt(uuid)','public.fn_be2_purge_structuring_call_bodies(timestamptz)']) signature
UNION ALL SELECT signature,has_function_privilege('sai42_app',to_regprocedure(signature),'EXECUTE'),false FROM unnest(ARRAY['public.fn_be2_approve_structuring_retry(uuid,uuid,text)','public.fn_be2_lock_structuring_run(uuid,uuid)']) signature
UNION ALL SELECT 'document SELECT',has_table_privilege('sai42_app','public.document','SELECT'),true
UNION ALL SELECT 'document INSERT',has_table_privilege('sai42_app','public.document','INSERT'),true
UNION ALL SELECT 'document download_status UPDATE',has_column_privilege('sai42_app','public.document','download_status','UPDATE'),true
UNION ALL SELECT 'document extraction_status UPDATE',has_column_privilege('sai42_app','public.document','extraction_status','UPDATE'),false)
SELECT * FROM checks WHERE actual IS DISTINCT FROM want ORDER BY check_name;

-- BE3 미평가 결과(NOT_SCORED, 2026-11-12, AI 합의 5번)
-- 자격은 충족했지만 모델에 보낼 채점 대상이 없는 분석(공식 항목이 가격만이거나 정성 항목이 모두 평가 불가)은 채점 호출이 없어
-- 결과 저장(검증된 SCORING CALL 필요)에서 실패했다. 점수를 만들어 우회하지 않고, 계획만 가리키는 명시적 미평가 결과로 닫는다.
--   {"schema_version":1,"result_kind":"NOT_SCORED","planRowId":…,"planId":…,"planHash":…,"manifestChecksum":…}
-- 101 형식 검사(fn_check_model_output_json)와 101 가드(fn_be3_llm_analysis_guard)에 분기만 더한다. 나머지 정의는 직전 판 그대로다
-- (fn_check_model_output_json: V202611101600_03, fn_be3_llm_analysis_guard: V202611102330_03).
-- 8.1 추천 목록·점수 조회는 result_kind='LLM_ASSESSMENT'만 읽으므로 미평가 결과는 점수 없이 8.2에만 보인다.
-- 함께 고침: 결과 문서 조립을 SECURITY DEFINER 함수 fn_be3_adopted_output으로 옮기고 앱 런타임 설정기 실행 목록에 더한다
-- (앱 역할은 원장 표를 읽을 수 없는데 결과 저장이 앱 연결로 원장을 직접 읽고 있었다). 운영 공통 권한 목록(infra)에도 이름을 더한다.

CREATE OR REPLACE FUNCTION fn_check_model_output_json(doc jsonb) RETURNS boolean
LANGUAGE plpgsql IMMUTABLE SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
BEGIN
    -- 11-12: NOT_SCORED(채점 대상 없음 미평가 결과)는 자격 전용 결과와 같은 모양이다
    IF doc->>'result_kind' IN ('ELIGIBILITY_ONLY','NOT_SCORED') THEN
        RETURN COALESCE("${flyway:defaultSchema}".fn_be3_llm_keys(doc,ARRAY['schema_version','result_kind','planRowId','planId','planHash','manifestChecksum'])
            AND doc->'schema_version'='1'::jsonb
            AND COALESCE(doc->>'planRowId','') ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
            AND COALESCE(doc->>'planId','') ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
            AND (doc->>'planHash') ~ '^[0-9a-f]{64}$' AND (doc->>'manifestChecksum') ~ '^[0-9a-f]{64}$',false);
    END IF;
    RETURN COALESCE("${flyway:defaultSchema}".fn_be3_llm_keys(doc,ARRAY['schema_version','result_kind','planRowId','planId','planHash',
        'manifestChecksum','scoringCallId','officialScores','bonusScores','inputLimitations'],ARRAY['recommendationSummary'])
        AND doc->'schema_version'='1'::jsonb AND doc->>'result_kind'='LLM_ASSESSMENT'
        AND COALESCE(doc->>'planRowId','') ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        AND COALESCE(doc->>'planId','') ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        AND COALESCE(doc->>'scoringCallId','') ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        AND (doc->>'planHash') ~ '^[0-9a-f]{64}$' AND (doc->>'manifestChecksum') ~ '^[0-9a-f]{64}$'
        AND jsonb_typeof(doc->'officialScores')='array' AND jsonb_typeof(doc->'bonusScores')='array'
        AND jsonb_typeof(doc->'inputLimitations')='array',false);
END;
$$;


CREATE OR REPLACE FUNCTION fn_be3_llm_analysis_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE p "${flyway:defaultSchema}".analysis_llm_ledger%ROWTYPE; c "${flyway:defaultSchema}".analysis_llm_ledger%ROWTYPE;
BEGIN
    IF TG_OP='UPDATE' AND OLD.execution_manifest_checksum IS NOT NULL AND NEW.execution_manifest_checksum IS DISTINCT FROM OLD.execution_manifest_checksum THEN
        RAISE EXCEPTION 'LLM configuration cannot change' USING ERRCODE='23514'; END IF;
    IF TG_OP='UPDATE' AND NEW.adopted_plan_id IS DISTINCT FROM OLD.adopted_plan_id AND NOT "${flyway:defaultSchema}".fn_be3_is_table_owner(TG_RELID) THEN
        RAISE EXCEPTION 'Only finalization adopts plans' USING ERRCODE='42501'; END IF;
    -- 11-10 기업 이탈 정리: 채택 결과 비우기는 101 가드가 정리 무효화 조건을 검사한다. 계획·설정 지문은 그대로여야 한다.
    IF TG_OP='UPDATE' AND NEW.content_purged_at IS NOT NULL AND OLD.content_purged_at IS NULL
       AND "${flyway:defaultSchema}".fn_be3_is_table_owner(TG_RELID)
       AND (NEW.adopted_plan_id,NEW.execution_manifest_checksum) IS NOT DISTINCT FROM (OLD.adopted_plan_id,OLD.execution_manifest_checksum)
       AND NEW.model_output_json IS NULL AND NEW.recommendation_reason IS NULL THEN
        RETURN NEW;
    END IF;
    -- Invalidation must still work after CALL purge; adopted data stays immutable.
    IF TG_OP='UPDATE' AND OLD.analysis_status='SUCCEEDED' THEN
        IF (NEW.adopted_plan_id,NEW.model_output_json,NEW.execution_manifest_checksum,NEW.recommendation_reason) IS DISTINCT FROM
           (OLD.adopted_plan_id,OLD.model_output_json,OLD.execution_manifest_checksum,OLD.recommendation_reason) THEN
            RAISE EXCEPTION 'Adopted result is immutable' USING ERRCODE='23514'; END IF;
        RETURN NEW;
    END IF;
    IF NEW.execution_manifest_checksum IS NOT NULL AND NEW.analysis_status='SUCCEEDED' THEN
        IF NOT "${flyway:defaultSchema}".fn_be3_is_table_owner(TG_RELID) OR "${flyway:defaultSchema}".fn_check_model_output_json(NEW.model_output_json) IS DISTINCT FROM true THEN
            RAISE EXCEPTION 'LLM success requires trusted finalization/output' USING ERRCODE='42501'; END IF;
        IF EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_llm_ledger l WHERE l.analysis_id=NEW.id AND l.kind='PLAN'
            AND l.plan_json#>'{eligibility,reviewRequired}'='true'::jsonb) THEN
            RAISE EXCEPTION 'Unresolved gate review prevents LLM finalization' USING ERRCODE='23514'; END IF;
        SELECT * INTO p FROM "${flyway:defaultSchema}".analysis_llm_ledger WHERE id=(NEW.model_output_json->>'planRowId')::uuid;
        IF NEW.model_output_json->>'result_kind'='ELIGIBILITY_ONLY' THEN
            -- 11-10 자격 전용 결과: 채점 호출 없이 계획의 자격 판정만으로 닫는다. 자격 충족 계획과 이미 채점된 분석에는 쓸 수 없다.
            IF p.kind IS DISTINCT FROM 'PLAN' OR p.analysis_id<>NEW.id
               OR p.plan_id::text<>NEW.model_output_json->>'planId' OR p.plan_hash<>NEW.model_output_json->>'planHash'
               OR p.manifest_checksum<>NEW.execution_manifest_checksum
               OR NEW.model_output_json->>'manifestChecksum' IS DISTINCT FROM NEW.execution_manifest_checksum
               OR p.input_hash<>NEW.input_hash OR p.access_blocked_at IS NOT NULL OR p.purged_at IS NOT NULL
               OR COALESCE(p.plan_json#>>'{eligibility,summary}','') NOT IN ('COMPANY_INFO_REQUIRED','ACTION_REQUIRED','PARTICIPATION_RESTRICTED')
               OR NEW.eligibility_summary IS NOT DISTINCT FROM 'SATISFIED'
               OR EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_llm_ledger s WHERE s.analysis_id=NEW.id AND s.kind='CALL'
                         AND s.stage='SCORING' AND s.validation_status='VALIDATED') THEN
                RAISE EXCEPTION 'Eligibility-only result/plan mismatch' USING ERRCODE='23514'; END IF;
            NEW.adopted_plan_id:=p.id;
            NEW.recommendation_reason:=NULL;
            RETURN NEW;
        END IF;
        IF NEW.model_output_json->>'result_kind'='NOT_SCORED' THEN
            -- 11-12 미평가 결과(AI 합의 5번): 자격은 충족했지만 모델에 보낼 채점 대상이 없어(가격만·정성 전부 평가 불가) 채점 호출을
            -- 하지 않은 분석. 점수 없이 닫는다. 어떤 SCORING 호출이라도 있으면(실패·결과 모름 포함) 이 결과로 덮을 수 없고,
            -- 가산 항목이 있는 계획에도 쓸 수 없다(가산은 늘 모델 채점 대상).
            IF p.kind IS DISTINCT FROM 'PLAN' OR p.analysis_id<>NEW.id
               OR p.plan_id::text<>NEW.model_output_json->>'planId' OR p.plan_hash<>NEW.model_output_json->>'planHash'
               OR p.manifest_checksum<>NEW.execution_manifest_checksum
               OR NEW.model_output_json->>'manifestChecksum' IS DISTINCT FROM NEW.execution_manifest_checksum
               OR p.input_hash<>NEW.input_hash OR p.access_blocked_at IS NOT NULL OR p.purged_at IS NOT NULL
               OR COALESCE(p.plan_json#>>'{eligibility,summary}','') <> 'SATISFIED'
               OR NEW.eligibility_summary IS DISTINCT FROM 'SATISFIED'
               OR COALESCE(jsonb_array_length(p.plan_json->'bonusItems'),0) <> 0
               OR EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_llm_ledger s WHERE s.analysis_id=NEW.id AND s.kind='CALL'
                         AND s.stage='SCORING') THEN
                RAISE EXCEPTION 'Not-scored result/plan mismatch' USING ERRCODE='23514'; END IF;
            NEW.adopted_plan_id:=p.id;
            NEW.recommendation_reason:=NULL;
            RETURN NEW;
        END IF;
        SELECT * INTO c FROM "${flyway:defaultSchema}".analysis_llm_ledger WHERE id=(NEW.model_output_json->>'scoringCallId')::uuid;
        IF p.kind IS DISTINCT FROM 'PLAN' OR c.kind IS DISTINCT FROM 'CALL' OR c.stage<>'SCORING'
           OR p.analysis_id<>NEW.id OR c.analysis_id<>NEW.id OR c.plan_row_id<>p.id
           OR p.plan_id::text<>NEW.model_output_json->>'planId' OR p.plan_hash<>NEW.model_output_json->>'planHash'
           OR p.manifest_checksum<>NEW.execution_manifest_checksum OR c.manifest_checksum<>p.manifest_checksum
           OR NEW.model_output_json->>'manifestChecksum' IS DISTINCT FROM NEW.execution_manifest_checksum
           OR p.input_hash<>NEW.input_hash OR c.validation_status<>'VALIDATED' OR c.access_blocked_at IS NOT NULL
           OR c.purged_at IS NOT NULL OR "${flyway:defaultSchema}".fn_be3_llm_sources_usable(NEW.id,c.source_refs_json) IS DISTINCT FROM true
           OR (c.validated_result_json-ARRAY['scoringRequestId','planHash']) IS DISTINCT FROM
              (NEW.model_output_json-ARRAY['schema_version','result_kind','planRowId','planId','planHash','manifestChecksum','scoringCallId']) THEN
            RAISE EXCEPTION 'LLM adopted result/plan/source mismatch' USING ERRCODE='23514'; END IF;
        NEW.adopted_plan_id:=p.id;
        -- 추천 이유는 채택된 채점 결과에서만 온다. 호출자가 넣은 값은 쓰지 않는다.
        NEW.recommendation_reason:=NEW.model_output_json#>>'{recommendationSummary,text}';
    ELSIF NEW.recommendation_reason IS NOT NULL THEN
        RAISE EXCEPTION 'Recommendation reason comes only from an adopted scoring result' USING ERRCODE='23514';
    ELSIF NEW.adopted_plan_id IS NOT NULL THEN
        RAISE EXCEPTION 'A running analysis has no adopted plan' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;


-- 결과 문서 조립(11-12): 앱 런타임 역할은 원장 표(analysis_llm_ledger)를 읽을 수 없다(설정기가 SELECT를 주지 않음).
-- 그런데 결과 저장(AnalysisResultRepository)이 앱 연결로 원장을 직접 SELECT해 101 model_output_json을 만들고 있어,
-- 운영 앱 계정에서는 권한 오류로 모든 결과 저장이 실패했을 것이다(시험은 모두 소유자 계정이라 드러나지 않음).
-- 문서 조립만 하는 SECURITY DEFINER 함수로 옮긴다. 실행 중(RUNNING) 분석에만 답하고, 원장 행을 바꾸지 않는다.
--   p_kind 'SCORING'          : 검증된 SCORING 호출이 정확히 하나면 채점 결과(LLM_ASSESSMENT).
--                               SCORING 호출이 하나도 없고 p_allow_not_scored면 미평가 결과(NOT_SCORED). 그 밖은 거절.
--   p_kind 'ELIGIBILITY_ONLY' : 자격 전용 결과. 계획이 원장에 없으면(원장 등록 전 분석) 종류만 남긴다(기존 동작).
CREATE OR REPLACE FUNCTION fn_be3_adopted_output(p_analysis uuid,p_plan uuid,p_plan_hash text,p_kind text,p_allow_not_scored boolean)
RETURNS text LANGUAGE plpgsql STABLE SECURITY DEFINER
SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE plan_row "${flyway:defaultSchema}".analysis_llm_ledger%ROWTYPE; docs text[]; scoring_calls integer;
BEGIN
    IF p_kind IS NULL OR p_kind NOT IN ('SCORING','ELIGIBILITY_ONLY') THEN
        RAISE EXCEPTION 'Unknown adopted output kind' USING ERRCODE='22023'; END IF;
    IF NOT EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".company_opportunity_analyses WHERE id=p_analysis AND analysis_status='RUNNING') THEN
        RAISE EXCEPTION 'Only a running analysis builds its adopted output' USING ERRCODE='42501'; END IF;
    SELECT * INTO plan_row FROM "${flyway:defaultSchema}".analysis_llm_ledger
     WHERE analysis_id=p_analysis AND kind='PLAN' AND plan_id=p_plan AND plan_hash=p_plan_hash;
    IF p_kind='ELIGIBILITY_ONLY' THEN
        IF plan_row.id IS NULL THEN RETURN jsonb_build_object('schema_version',1,'result_kind','ELIGIBILITY_ONLY')::text; END IF;
        RETURN jsonb_build_object('schema_version',1,'result_kind','ELIGIBILITY_ONLY','planRowId',plan_row.id::text,'planId',p_plan::text,
            'planHash',p_plan_hash,'manifestChecksum',plan_row.manifest_checksum)::text;
    END IF;
    SELECT array_agg(((c.validated_result_json - 'scoringRequestId' - 'planHash') || jsonb_build_object('schema_version', 1,
            'result_kind', 'LLM_ASSESSMENT', 'planRowId', p.id, 'planId', p.plan_id, 'planHash', p.plan_hash,
            'manifestChecksum', p.manifest_checksum, 'scoringCallId', c.id))::text ORDER BY c.completed_at DESC, c.id)
      INTO docs
      FROM "${flyway:defaultSchema}".analysis_llm_ledger p
      JOIN "${flyway:defaultSchema}".analysis_llm_ledger c ON c.plan_row_id = p.id AND c.kind = 'CALL' AND c.stage = 'SCORING'
           AND c.validation_status = 'VALIDATED' AND c.access_blocked_at IS NULL AND c.purged_at IS NULL
     WHERE p.analysis_id = p_analysis AND p.kind = 'PLAN' AND p.plan_id = p_plan AND p.plan_hash = p_plan_hash;
    IF cardinality(docs) = 1 THEN RETURN docs[1]; END IF;
    IF cardinality(docs) > 1 THEN
        RAISE EXCEPTION 'More than one validated scoring call for the adopted plan' USING ERRCODE='23514'; END IF;
    SELECT count(*) INTO scoring_calls FROM "${flyway:defaultSchema}".analysis_llm_ledger
     WHERE analysis_id=p_analysis AND kind='CALL' AND stage='SCORING';
    IF p_allow_not_scored AND scoring_calls = 0 AND plan_row.id IS NOT NULL THEN
        RETURN jsonb_build_object('schema_version',1,'result_kind','NOT_SCORED','planRowId',plan_row.id::text,'planId',p_plan::text,
            'planHash',p_plan_hash,'manifestChecksum',plan_row.manifest_checksum)::text;
    END IF;
    RAISE EXCEPTION 'No validated scoring call for the adopted plan' USING ERRCODE='P0002';
END;
$$;
REVOKE ALL ON FUNCTION fn_be3_adopted_output(uuid,uuid,text,text,boolean) FROM PUBLIC;

-- 설정기: 위 함수를 앱 런타임 역할 실행 목록에 더한다(나머지는 V202611121010_03 판 그대로).
CREATE OR REPLACE FUNCTION sp_configure_be3_runtime_role(runtime_role name)
RETURNS void LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE principal record; owner_name name; table_name text; f record;
BEGIN
    SELECT pg_get_userbyid(relowner) INTO owner_name FROM pg_class WHERE oid='"${flyway:defaultSchema}".company_opportunity_analyses'::regclass;
    IF session_user<>owner_name THEN RAISE EXCEPTION 'Only the BE3 object owner configures the runtime role' USING ERRCODE='42501'; END IF;
    SELECT * INTO principal FROM pg_roles WHERE rolname=runtime_role;
    IF NOT FOUND THEN RAISE EXCEPTION 'Unknown runtime role' USING ERRCODE='22023'; END IF;
    IF principal.rolsuper OR principal.rolcreaterole OR principal.rolcreatedb OR principal.rolbypassrls
       OR has_schema_privilege(runtime_role,'${flyway:defaultSchema}','CREATE')
       OR pg_has_role(runtime_role,owner_name,'MEMBER') THEN
        RAISE EXCEPTION 'Runtime role must be non-owner, non-privileged and unable to CREATE in the schema' USING ERRCODE='42501';
    END IF;
    EXECUTE format('GRANT USAGE ON SCHEMA %I TO %I','${flyway:defaultSchema}',runtime_role);
    FOREACH table_name IN ARRAY ARRAY['quality_policies','company_opportunity_analyses','eligibility_results','requirement_results',
        'evaluation_preparation_results','analysis_evidence_links','analysis_filter_results','analysis_jobs','analysis_job_items',
        'analysis_job_dispatches','analysis_invalidations','current_recommendations','recommendation_changes',
        'analysis_correction_observations'] LOOP
        EXECUTE format('REVOKE ALL ON TABLE %I.%I FROM %I','${flyway:defaultSchema}',table_name,runtime_role);
        EXECUTE format('GRANT SELECT ON TABLE %I.%I TO %I','${flyway:defaultSchema}',table_name,runtime_role);
    END LOOP;
    FOREACH table_name IN ARRAY ARRAY['company_opportunity_analyses','eligibility_results','requirement_results',
        'evaluation_preparation_results','analysis_evidence_links','analysis_filter_results'] LOOP
        EXECUTE format('GRANT INSERT,UPDATE ON TABLE %I.%I TO %I','${flyway:defaultSchema}',table_name,runtime_role);
    END LOOP;
    FOREACH table_name IN ARRAY ARRAY['analysis_jobs','analysis_job_items'] LOOP
        EXECUTE format('GRANT UPDATE ON TABLE %I.%I TO %I','${flyway:defaultSchema}',table_name,runtime_role);
    END LOOP;
    EXECUTE format('GRANT SELECT ON %I.v_operational_readiness TO %I','${flyway:defaultSchema}',runtime_role);
    EXECUTE format('GRANT SELECT ON %I.v_analysis_identity TO %I','${flyway:defaultSchema}',runtime_role);
    EXECUTE format('GRANT SELECT ON %I.v_current_recommendation_detail TO %I','${flyway:defaultSchema}',runtime_role);
    FOR f IN SELECT p.oid::regprocedure AS signature FROM pg_proc p
        WHERE p.pronamespace='${flyway:defaultSchema}'::regnamespace AND p.proname IN
            ('sp_accept_reanalysis_request','sp_invalidate_analyses','sp_block_recommendations','sp_be3_observe_correction_draft',
             'sp_finalize_analysis','sp_be3_postpone_analysis_item','sp_be3_hold_analysis_item_for_operator','fn_be3_lock_revision_chain','fn_lock_company_opportunity_basis','fn_quality_policy',
             'fn_be3_normalize_application_context','fn_be3_invalidation_targets','fn_be3_is_table_owner',
             'fn_be3_application_context_hash','fn_be3_check_json_api_refs','fn_be3_evidence_matches_invalidation','fn_be3_llm_keys',
             'fn_be3_llm_sources_usable','fn_be3_profile_evidence_usable','fn_check_application_context_json','fn_check_model_output_json',
             'fn_check_quality_decision_json','fn_check_result_summary_json','fn_be3_adopted_output') LOOP
        EXECUTE format('GRANT EXECUTE ON FUNCTION %s TO %I',f.signature,runtime_role);
    END LOOP;
    IF has_table_privilege(runtime_role,'"${flyway:defaultSchema}".current_recommendations','INSERT,UPDATE,DELETE,TRUNCATE')
       OR has_table_privilege(runtime_role,'"${flyway:defaultSchema}".recommendation_changes','INSERT,UPDATE,DELETE,TRUNCATE')
       OR has_table_privilege(runtime_role,'"${flyway:defaultSchema}".analysis_job_dispatches','INSERT')
       OR has_table_privilege(runtime_role,'"${flyway:defaultSchema}".analysis_correction_observations','INSERT,UPDATE,DELETE,TRUNCATE')
       OR has_function_privilege(runtime_role,'"${flyway:defaultSchema}".fn_be3_check_finalization_inputs(uuid)','EXECUTE')
       OR has_function_privilege(runtime_role,'"${flyway:defaultSchema}".sp_configure_be3_runtime_role(name)','EXECUTE') THEN
        RAISE EXCEPTION 'Inherited/default ACL defeats the BE3 privilege boundary' USING ERRCODE='42501';
    END IF;
END;
$$;
REVOKE ALL ON FUNCTION sp_configure_be3_runtime_role(name) FROM PUBLIC;


-- BE3 §11(FE 11-10 결정): 자격 요약이 SATISFIED가 아닌 분석을 공식 채점 없이 게시한다(자격 전용 결과).
-- 지금까지 원장에 등록된 분석(execution_manifest_checksum 있음)은 검증된 SCORING CALL 결과가 있어야만 SUCCEEDED가 될 수 있었다.
-- 자격 전용 결과는 채점 호출이 없으므로 model_output_json 형식과 101 가드에 분기를 더한다.
--   {"schema_version":1,"result_kind":"ELIGIBILITY_ONLY","planRowId":…,"planId":…,"planHash":…,"manifestChecksum":…}
-- 같은 시그니처로 교체하므로 함수 권한(ACL)과 운영 권한 목록은 바뀌지 않는다.
-- 지키는 것: 신뢰된 최종화만 성공 처리, 원문 확인 필요(reviewRequired) 계획은 불가, 계획·manifest·입력 해시 일치,
--           계획의 자격 요약이 SATISFIED면 자격 전용으로 닫을 수 없음(채점을 건너뛰는 우회 차단), 검증된 채점 결과가 있으면 불가.

CREATE OR REPLACE FUNCTION fn_check_model_output_json(doc jsonb) RETURNS boolean
LANGUAGE plpgsql IMMUTABLE SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
BEGIN
    IF doc->>'result_kind'='ELIGIBILITY_ONLY' THEN
        RETURN COALESCE("${flyway:defaultSchema}".fn_be3_llm_keys(doc,ARRAY['schema_version','result_kind','planRowId','planId','planHash','manifestChecksum'])
            AND doc->'schema_version'='1'::jsonb
            AND COALESCE(doc->>'planRowId','') ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
            AND COALESCE(doc->>'planId','') ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
            AND (doc->>'planHash') ~ '^[0-9a-f]{64}$' AND (doc->>'manifestChecksum') ~ '^[0-9a-f]{64}$',false);
    END IF;
    RETURN COALESCE("${flyway:defaultSchema}".fn_be3_llm_keys(doc,ARRAY['schema_version','result_kind','planRowId','planId','planHash',
        'manifestChecksum','scoringCallId','officialScores','bonusScores','inputLimitations'])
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
    -- Invalidation must still work after CALL purge; adopted data stays immutable.
    IF TG_OP='UPDATE' AND OLD.analysis_status='SUCCEEDED' THEN
        IF (NEW.adopted_plan_id,NEW.model_output_json,NEW.execution_manifest_checksum) IS DISTINCT FROM
           (OLD.adopted_plan_id,OLD.model_output_json,OLD.execution_manifest_checksum) THEN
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
    ELSIF NEW.adopted_plan_id IS NOT NULL THEN
        RAISE EXCEPTION 'A running analysis has no adopted plan' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;

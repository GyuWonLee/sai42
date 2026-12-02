-- BE3 §11(FE 11-10 요청 5번): 공고 분석 응답에 추천 이유 한 문장을 준다.
-- 3단계 채점 응답(scoring-response-v2)이 recommendationSummary {text, evidence}를 돌려주고, 검증된 결과만 101에 채택된다.
--   1) 101 company_opportunity_analyses.recommendation_reason 칸 추가(게시용 한 문장, 80자 이하)
--   2) fn_be3_llm_scoring_valid: 채점 결과에 recommendationSummary(선택)를 허용하고 형식·근거를 검사
--   3) fn_check_model_output_json: 101 model_output_json에 같은 키(선택)를 허용
--   4) fn_be3_llm_analysis_guard: 최종화 때 채택된 채점 결과의 문장을 칸에 옮긴다. 다른 경로로는 값을 넣을 수 없다.
-- 함수는 같은 시그니처 교체라 권한(ACL)과 운영 권한 목록은 바뀌지 않는다. 이전 응답(scoring-response-v1)은 그대로 유효하다.

ALTER TABLE company_opportunity_analyses ADD COLUMN recommendation_reason text
    CONSTRAINT ck_be3_101_recommendation_reason CHECK (recommendation_reason IS NULL
        OR (btrim(recommendation_reason) <> '' AND char_length(recommendation_reason) <= 80));

COMMENT ON COLUMN company_opportunity_analyses.recommendation_reason IS
    '추천 이유 한 문장. 채택된 채점 결과(model_output_json.recommendationSummary.text)에서 최종화가 옮긴다.';

CREATE OR REPLACE FUNCTION fn_be3_llm_scoring_valid(plan jsonb,result jsonb) RETURNS boolean
LANGUAGE plpgsql IMMUTABLE SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE item jsonb; expected jsonb; official boolean; array_name text; seen text[]; cap numeric; ref jsonb;
BEGIN
    IF NOT "${flyway:defaultSchema}".fn_be3_llm_keys(result,ARRAY['scoringRequestId','planHash','officialScores','bonusScores','inputLimitations'],ARRAY['recommendationSummary'])
       OR result->>'planHash' IS DISTINCT FROM plan->>'planHash' OR jsonb_typeof(result->'inputLimitations') IS DISTINCT FROM 'array'
       OR COALESCE(result->>'scoringRequestId','') !~ '^[0-9a-f-]{36}$' THEN RETURN false; END IF;
    PERFORM (result->>'scoringRequestId')::uuid;
    IF EXISTS(SELECT FROM jsonb_array_elements(result->'inputLimitations') WHERE
       jsonb_typeof(value)<>'string' OR COALESCE(btrim(value#>>'{}'),'')='') THEN RETURN false; END IF;
    FOREACH array_name IN ARRAY ARRAY['officialScores','bonusScores'] LOOP
        official:=array_name='officialScores'; seen:=ARRAY[]::text[];
        IF jsonb_typeof(result->array_name)<>'array' THEN RETURN false; END IF;
        FOR item IN SELECT value FROM jsonb_array_elements(result->array_name) LOOP
            IF NOT "${flyway:defaultSchema}".fn_be3_llm_keys(item,ARRAY['itemRef','status','score','reason','evidence'])
               OR item->>'itemRef'=ANY(seen) OR COALESCE(btrim(item->>'reason'),'')=''
               OR jsonb_typeof(item->'evidence') IS DISTINCT FROM 'array' THEN RETURN false; END IF;
            seen:=array_append(seen,item->>'itemRef');
            SELECT value INTO expected FROM jsonb_array_elements(plan->CASE WHEN official THEN 'officialItems' ELSE 'bonusItems' END)
             WHERE value->>CASE WHEN official THEN 'criterionId' ELSE 'criterionCode' END=item->>'itemRef'
               AND (NOT official OR value->'evaluable'='true'::jsonb);
            IF expected IS NULL THEN RETURN false; END IF;
            cap:=(expected->>CASE WHEN official THEN 'maxScore' ELSE 'cap' END)::numeric;
            IF item->>'status'='EVALUATED' THEN
                IF jsonb_typeof(item->'score')<>'number' OR (item->>'score')::numeric<0 OR (item->>'score')::numeric>cap
                   OR jsonb_array_length(item->'evidence')=0 OR official AND expected->>'evaluable'<>'true' THEN RETURN false; END IF;
            ELSIF item->>'status'='NOT_EVALUABLE' THEN
                IF item->'score' IS DISTINCT FROM 'null'::jsonb THEN RETURN false; END IF;
            ELSE RETURN false;
            END IF;
            FOR ref IN SELECT value FROM jsonb_array_elements(item->'evidence') LOOP
                IF ref->>'domain'<>'COMPANY' OR NOT (expected->'allowedEvidence') @> jsonb_build_array(ref) THEN RETURN false; END IF;
            END LOOP;
        END LOOP;
        IF cardinality(seen)<>(SELECT count(*) FROM jsonb_array_elements(plan->CASE WHEN official THEN 'officialItems' ELSE 'bonusItems' END)
             WHERE NOT official OR value->'evaluable'='true'::jsonb) THEN RETURN false; END IF;
    END LOOP;
    -- scoring-response-v2: 추천 이유 한 문장. 근거는 1~3개이고 모두 양수 점수를 받은 항목이 인용한 기업 근거여야 한다.
    IF result ? 'recommendationSummary' AND result->'recommendationSummary'<>'null'::jsonb THEN
        item:=result->'recommendationSummary';
        IF NOT "${flyway:defaultSchema}".fn_be3_llm_keys(item,ARRAY['text','evidence'])
           OR jsonb_typeof(item->'text') IS DISTINCT FROM 'string' OR COALESCE(btrim(item->>'text'),'')=''
           OR char_length(item->>'text')>80 OR position(E'\n' IN item->>'text')>0
           OR jsonb_typeof(item->'evidence') IS DISTINCT FROM 'array'
           OR jsonb_array_length(item->'evidence') NOT BETWEEN 1 AND 3 THEN RETURN false; END IF;
        FOR ref IN SELECT value FROM jsonb_array_elements(item->'evidence') LOOP
            IF ref->>'domain' IS DISTINCT FROM 'COMPANY' OR NOT EXISTS(
                SELECT FROM (SELECT value FROM jsonb_array_elements(result->'officialScores')
                             UNION ALL SELECT value FROM jsonb_array_elements(result->'bonusScores')) s
                WHERE s.value->>'status'='EVALUATED' AND (s.value->>'score')::numeric>0
                  AND (s.value->'evidence') @> jsonb_build_array(ref)) THEN RETURN false; END IF;
        END LOOP;
    END IF;
    RETURN true;
EXCEPTION WHEN data_exception THEN RETURN false;
END;
$$;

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

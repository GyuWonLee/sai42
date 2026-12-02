-- User-approved: publish an explicitly unscored adopted-input source-review result and ordinary task fit.
-- Keep original owner, identity, immutable-result, gate-disagreement, revoked-source and scoring guards.
-- Classification gate disagreements are never exempted; legacy extraction modes cannot use this exception.
CREATE OR REPLACE FUNCTION fn_be3_llm_analysis_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE adopted_source_review boolean := false; empty_source_review boolean := false; p "${flyway:defaultSchema}".analysis_llm_ledger%ROWTYPE; c "${flyway:defaultSchema}".analysis_llm_ledger%ROWTYPE;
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
        SELECT * INTO p FROM "${flyway:defaultSchema}".analysis_llm_ledger WHERE id=(NEW.model_output_json->>'planRowId')::uuid;
        -- 기준 0건 예외만 허용한다. 원문 확인 판정과 원장 지문 검사는 유지한다.
        empty_source_review := COALESCE(NEW.model_output_json->>'result_kind'='NOT_SCORED'
            AND (NEW.eligibility_summary='SOURCE_REVIEW_REQUIRED'
                OR (NEW.eligibility_summary='PARTICIPATION_RESTRICTED'
                    AND EXISTS(SELECT FROM analysis_filter_results f WHERE f.analysis_id=NEW.id AND f.application_status='EXCLUDED')))
            AND p.plan_json#>>'{eligibility,summary}'='SOURCE_REVIEW_REQUIRED'
            AND p.plan_json->>'status'='BLOCKED'
            AND p.plan_json->'officialItems'='[]'::jsonb
            AND p.plan_json->'bonusItems'='[]'::jsonb
            AND p.plan_json->'deferredItems'='[]'::jsonb
            AND NOT EXISTS(SELECT FROM jsonb_array_elements_text(NEW.target_item_ids_json) t(id)
                JOIN "${flyway:defaultSchema}".evaluation_criterion ec ON ec.id=t.id::uuid)
            AND NOT EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_llm_ledger s
                WHERE s.analysis_id=NEW.id AND s.kind='CALL' AND s.stage IN ('EXTRACTION','CLASSIFICATION','SCORING')), false);
        IF EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_llm_ledger l WHERE l.analysis_id=NEW.id AND l.kind='PLAN'
            AND l.plan_json#>'{eligibility,reviewRequired}'='true'::jsonb
            AND NOT (empty_source_review AND l.id=p.id)) THEN
            RAISE EXCEPTION 'Unresolved gate review prevents LLM finalization' USING ERRCODE='23514'; END IF;
        IF NEW.model_output_json->>'result_kind'='ELIGIBILITY_ONLY' THEN
            -- Only the new adopted-input mode, a matching VALIDATED classification and method-only CALL.
            -- Server SOURCE_REVIEW_REQUIRED remains unknown. No SCORING attempt may be hidden by this result.
            adopted_source_review := COALESCE(
                p.plan_json#>>'{eligibility,summary}'='SOURCE_REVIEW_REQUIRED'
                AND p.plan_json#>'{eligibility,reviewRequired}'='false'::jsonb
                AND p.manifest_json#>>'{classification,promptVersion}'='classification-v5'
                AND (NEW.eligibility_summary='SOURCE_REVIEW_REQUIRED'
                    OR (NEW.eligibility_summary='PARTICIPATION_RESTRICTED' AND EXISTS(
                        SELECT FROM "${flyway:defaultSchema}".analysis_filter_results f WHERE f.analysis_id=NEW.id AND f.application_status='EXCLUDED')))
                AND NOT EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_llm_ledger s
                    WHERE s.analysis_id=NEW.id AND s.kind='CALL' AND s.stage='SCORING')
                AND NOT EXISTS(SELECT FROM jsonb_array_elements(p.plan_json->'deferredItems') d WHERE d->>'kind'='GATE_REVIEW')
                AND EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_llm_ledger cl
                    WHERE cl.analysis_id=NEW.id AND cl.kind='CALL' AND cl.stage='CLASSIFICATION'
                    AND cl.request_id::text=p.plan_json->>'classificationRequestId'
                    AND cl.manifest_checksum=p.manifest_checksum AND cl.input_hash=p.input_hash
                    AND cl.transport_status='RECEIVED' AND cl.validation_status='VALIDATED' AND cl.response_capture_complete
                    AND cl.access_blocked_at IS NULL AND cl.purged_at IS NULL)
                AND EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_llm_ledger m
                    WHERE m.analysis_id=NEW.id AND m.kind='CALL' AND m.stage='EXTRACTION'
                    AND m.request_id::text=NEW.fixed_input_json#>>'{execution,extractionRequestId}'
                    AND m.manifest_checksum=NEW.fixed_input_json#>>'{execution,manifestChecksum}'
                    AND m.manifest_json#>>'{extraction,promptVersion}'='notice-methods-v1'
                    AND m.manifest_json#>>'{extraction,responseSchemaVersion}'='notice-methods-response-v1'
                    AND m.input_hash=p.input_hash AND m.transport_status='RECEIVED' AND m.validation_status='VALIDATED'
                    AND m.response_capture_complete AND m.access_blocked_at IS NULL AND m.purged_at IS NULL
                    AND jsonb_typeof(m.validated_result_json->'methods')='array'
                    AND jsonb_array_length(m.validated_result_json->'methods')>0
                    AND NOT EXISTS(SELECT FROM jsonb_array_elements(m.validated_result_json->'methods') method
                        WHERE method->>'method' NOT IN ('QUALITATIVE','QUANTITATIVE')))
                AND EXISTS(SELECT FROM "${flyway:defaultSchema}".notice_adoption_pointer ap
                    JOIN "${flyway:defaultSchema}".opportunity_revision n ON n.id=NEW.opportunity_revision_id
                    AND ap.opportunity_revision_id=COALESCE(n.parent_opportunity_revision_id,n.id)
                    WHERE ap.adoption_bundle_id::text=NEW.fixed_input_json#>>'{adoption,bundleId}'
                    AND ap.pointer_seq::text=NEW.fixed_input_json#>>'{adoption,pointerSeq}'), false);
            -- 11-10 자격 전용 결과: 채점 호출 없이 계획의 자격 판정만으로 닫는다. 자격 충족 계획과 이미 채점된 분석에는 쓸 수 없다.
            IF p.kind IS DISTINCT FROM 'PLAN' OR p.analysis_id<>NEW.id
               OR p.plan_id::text<>NEW.model_output_json->>'planId' OR p.plan_hash<>NEW.model_output_json->>'planHash'
               OR p.manifest_checksum<>NEW.execution_manifest_checksum
               OR NEW.model_output_json->>'manifestChecksum' IS DISTINCT FROM NEW.execution_manifest_checksum
               OR p.input_hash<>NEW.input_hash OR p.access_blocked_at IS NOT NULL OR p.purged_at IS NOT NULL
               OR (COALESCE(p.plan_json#>>'{eligibility,summary}','') NOT IN ('COMPANY_INFO_REQUIRED','ACTION_REQUIRED','PARTICIPATION_RESTRICTED') AND NOT adopted_source_review)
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
               OR (NOT empty_source_review AND (COALESCE(p.plan_json#>>'{eligibility,summary}','') <> 'SATISFIED'
                   OR NEW.eligibility_summary IS DISTINCT FROM 'SATISFIED'))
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

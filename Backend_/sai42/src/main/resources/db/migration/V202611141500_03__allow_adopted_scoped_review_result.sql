-- Adopted-input scoped source review (notice-methods-v2): the same scoped NOT_SCORED/eligibility exception as extraction-v6,
-- with conflicts named by adopted rule/criterion ids instead of extraction candidates. Only the version pairs below change.
-- Keep original owner, identity, immutable-result, gate-disagreement, revoked-source and scoring guards.
-- Classification gate disagreements are never exempted; legacy extraction modes cannot use this exception.
CREATE OR REPLACE FUNCTION fn_be3_llm_analysis_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE scoped_source_review boolean := false; adopted_source_review boolean := false; empty_source_review boolean := false; p "${flyway:defaultSchema}".analysis_llm_ledger%ROWTYPE; c "${flyway:defaultSchema}".analysis_llm_ledger%ROWTYPE;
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
            scoped_source_review := COALESCE(
                p.plan_json#>>'{eligibility,summary}' IN ('SATISFIED','SOURCE_REVIEW_REQUIRED','COMPANY_INFO_REQUIRED','ACTION_REQUIRED','PARTICIPATION_RESTRICTED')
                AND p.plan_json#>'{eligibility,reviewRequired}'='false'::jsonb
                AND p.plan_json->>'status'='BLOCKED'
                AND p.plan_json->'officialItems'='[]'::jsonb AND p.plan_json->'bonusItems'='[]'::jsonb
                AND (NEW.eligibility_summary::text=p.plan_json#>>'{eligibility,summary}' OR
                    (NEW.eligibility_summary='PARTICIPATION_RESTRICTED' AND EXISTS(
                        SELECT FROM "${flyway:defaultSchema}".analysis_filter_results f WHERE f.analysis_id=NEW.id AND f.application_status='EXCLUDED')))
                AND NOT EXISTS(SELECT FROM jsonb_array_elements(p.plan_json->'deferredItems') d
                    WHERE d->>'kind' IS NULL OR d->>'reason' IS NULL OR d->>'kind' NOT IN ('OFFICIAL','BONUS') OR d->>'reason' NOT LIKE 'SOURCE_REVIEW_REQUIRED:%')
                AND NOT EXISTS(SELECT FROM jsonb_array_elements_text(NEW.target_item_ids_json) target(id)
                    JOIN "${flyway:defaultSchema}".evaluation_criterion ec ON ec.id=target.id::uuid
                    WHERE ec.official_points IS NOT NULL AND NOT EXISTS(SELECT FROM jsonb_array_elements(p.plan_json->'deferredItems') d
                        WHERE d->>'kind'='OFFICIAL' AND d->>'itemRef'=ec.id::text
                        AND d->>'reason' LIKE 'SOURCE_REVIEW_REQUIRED:%'))
                AND NOT EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_llm_ledger s
                    WHERE s.analysis_id=NEW.id AND s.kind='CALL' AND s.stage='SCORING')
                AND EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_llm_ledger cl
                    WHERE cl.analysis_id=NEW.id AND cl.kind='CALL' AND cl.stage='CLASSIFICATION'
                    AND cl.request_id::text=p.plan_json->>'classificationRequestId'
                    AND cl.manifest_checksum=p.manifest_checksum AND cl.input_hash=p.input_hash
                    AND cl.transport_status='RECEIVED' AND cl.validation_status='VALIDATED' AND cl.response_capture_complete
                    AND cl.access_blocked_at IS NULL AND cl.purged_at IS NULL)
                AND EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_llm_ledger e
                    WHERE e.analysis_id=NEW.id AND e.kind='CALL' AND e.stage='EXTRACTION'
                    AND e.request_id::text=NEW.fixed_input_json#>>'{execution,extractionRequestId}'
                    AND e.manifest_checksum=NEW.fixed_input_json#>>'{execution,manifestChecksum}'
                    AND (e.manifest_json#>>'{extraction,promptVersion}',e.manifest_json#>>'{extraction,responseSchemaVersion}') IN
                        (('extraction-v6','extraction-response-v4-scoped'),('notice-methods-v2','notice-methods-response-v2-scoped'))
                    AND e.input_hash=p.input_hash AND e.transport_status='RECEIVED' AND e.validation_status='VALIDATED'
                    AND e.response_capture_complete AND e.access_blocked_at IS NULL AND e.purged_at IS NULL
                    AND e.validated_result_json->'unresolved'='[]'::jsonb
                    AND jsonb_typeof(e.validated_result_json->'documents')='array'
                    AND jsonb_array_length(e.validated_result_json->'documents')>0
                    AND NOT EXISTS(SELECT FROM jsonb_array_elements(e.validated_result_json->'documents') doc
                        WHERE doc->>'status' IS DISTINCT FROM 'COMPLETE')
                    AND jsonb_typeof(e.validated_result_json#>'{review,issues}')='array'
                    AND jsonb_array_length(e.validated_result_json#>'{review,issues}')>0
                    AND NOT EXISTS(SELECT FROM jsonb_array_elements(e.validated_result_json#>'{review,issues}') issue
                        WHERE issue->>'scope' IS NULL OR issue->>'scope' NOT IN ('ELIGIBILITY','OFFICIAL_SCORING')
                            OR issue->>'reason' IS NULL OR issue->>'reason' NOT IN ('SOURCE_CONFLICT','SOURCE_MISSING','INTERPRETATION_REQUIRED')
                            OR jsonb_typeof(issue->'candidateIds') IS DISTINCT FROM 'array' OR jsonb_array_length(issue->'candidateIds')=0
                            OR jsonb_typeof(issue->'citations') IS DISTINCT FROM 'array' OR jsonb_array_length(issue->'citations')=0))
                AND EXISTS(SELECT FROM "${flyway:defaultSchema}".notice_adoption_pointer ap
                    JOIN "${flyway:defaultSchema}".opportunity_revision n ON n.id=NEW.opportunity_revision_id
                    AND ap.opportunity_revision_id=COALESCE(n.parent_opportunity_revision_id,n.id)
                    WHERE ap.adoption_bundle_id::text=NEW.fixed_input_json#>>'{adoption,bundleId}'
                    AND ap.pointer_seq::text=NEW.fixed_input_json#>>'{adoption,pointerSeq}'),false);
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
                    AND ((m.manifest_json#>>'{extraction,promptVersion}',m.manifest_json#>>'{extraction,responseSchemaVersion}')
                            =('notice-methods-v1','notice-methods-response-v1')
                        -- v2: only a fully read call with no source issue may publish the server-only source review here.
                        OR ((m.manifest_json#>>'{extraction,promptVersion}',m.manifest_json#>>'{extraction,responseSchemaVersion}')
                            =('notice-methods-v2','notice-methods-response-v2-scoped')
                            AND m.validated_result_json->'unresolved'='[]'::jsonb
                            AND jsonb_typeof(m.validated_result_json->'documents')='array'
                            AND jsonb_array_length(m.validated_result_json->'documents')>0
                            AND NOT EXISTS(SELECT FROM jsonb_array_elements(m.validated_result_json->'documents') doc
                                WHERE doc->>'status' IS DISTINCT FROM 'COMPLETE')
                            AND m.validated_result_json#>'{review,issues}'='[]'::jsonb))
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
               OR (NOT empty_source_review AND NOT scoped_source_review AND (COALESCE(p.plan_json#>>'{eligibility,summary}','') <> 'SATISFIED'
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

-- Preserve all existing finalizer checks and AND/OR ordering; extend only the scoped review flag.
CREATE OR REPLACE FUNCTION sp_finalize_analysis(analysis uuid, pointer_id uuid, change_id uuid, event_key text)
RETURNS text LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE a company_opportunity_analyses%ROWTYPE; initial_identity record;
        pr company_profile_revisions%ROWTYPE; rev opportunity_revision%ROWTYPE;
        old_pointer current_recommendations%ROWTYPE; final_seq bigint;
        allowed boolean; outcome text; declared uuid[]; actual uuid[];
        old_id uuid; latest_sequence bigint; previous_version bigint; next_version bigint;
        summary_item jsonb; result_ref jsonb; result_id uuid; result_found boolean;
        deadline_text text; group_statuses text[]; expected_summary text;
        needs_company_input boolean; needs_source_review boolean;
BEGIN
    IF analysis IS NULL OR pointer_id IS NULL OR change_id IS NULL OR event_key IS NULL OR btrim(event_key) = '' THEN
        RAISE EXCEPTION 'Finalization arguments are required' USING ERRCODE = '22023';
    END IF;
    -- 하위 잠금 없이 식별자를 읽은 뒤 ERD 5.3 순서로 잠근다(공고 체인 → 기업 → 기업·공고·basis → 113 → 101).
    SELECT x.opportunity_revision_id,x.company_profile_revision_id,p.company_id,r.opportunity_id,x.data_basis
    INTO STRICT initial_identity FROM company_opportunity_analyses x
    JOIN company_profile_revisions p ON p.id=x.company_profile_revision_id
    JOIN opportunity_revision r ON r.id=x.opportunity_revision_id WHERE x.id=analysis;
    PERFORM fn_be3_lock_revision_chain(ARRAY[initial_identity.opportunity_revision_id],false);
    PERFORM 1 FROM companies WHERE id=initial_identity.company_id FOR UPDATE;
    PERFORM fn_lock_company_opportunity_basis(initial_identity.company_id,initial_identity.opportunity_id,initial_identity.data_basis);
    SELECT * INTO old_pointer FROM current_recommendations
    WHERE company_id=initial_identity.company_id AND opportunity_id=initial_identity.opportunity_id
      AND data_basis=initial_identity.data_basis FOR UPDATE;
    old_id:=old_pointer.analysis_id;
    PERFORM id FROM company_opportunity_analyses WHERE id IN (analysis,old_id) ORDER BY id FOR UPDATE;
    SELECT * INTO STRICT a FROM company_opportunity_analyses WHERE id=analysis;
    IF (a.opportunity_revision_id,a.company_profile_revision_id,a.data_basis) IS DISTINCT FROM
       (initial_identity.opportunity_revision_id,initial_identity.company_profile_revision_id,initial_identity.data_basis) THEN
        RAISE EXCEPTION 'Analysis identity changed during lock acquisition' USING ERRCODE='40001';
    END IF;
    IF a.analysis_status='SUCCEEDED' THEN
        IF EXISTS (SELECT 1 FROM recommendation_changes WHERE new_analysis_id=a.id AND publication_event_key=event_key)
           AND old_id=a.id AND a.publication_outcome='PUBLISHED' THEN RETURN 'PUBLISHED'; END IF;
        RAISE EXCEPTION 'Analysis already finalized; never re-expose it' USING ERRCODE='23514';
    END IF;
    IF a.analysis_status<>'RUNNING' THEN RAISE EXCEPTION 'Analysis must be RUNNING' USING ERRCODE='23514'; END IF;
    -- 공통 상위 잠금이 BE2 취소와 이 검사를 직렬화한다. 취소된 공고를 되살리지 않는다.
    IF NOT EXISTS (SELECT 1 FROM opportunity WHERE id=initial_identity.opportunity_id AND record_status='ACTIVE') THEN
        RAISE EXCEPTION 'Notice is not ACTIVE; analysis cannot be finalized' USING ERRCODE='23514';
    END IF;
    SELECT * INTO STRICT pr FROM company_profile_revisions WHERE id=a.company_profile_revision_id;
    SELECT * INTO STRICT rev FROM opportunity_revision WHERE id=a.opportunity_revision_id;
    IF pr.profile_status<>'FINALIZED' OR rev.revision_status<>'FINALIZED' OR pr.data_basis<>a.data_basis THEN
        RAISE EXCEPTION 'Analysis sources must be finalized and scope-consistent' USING ERRCODE='23514';
    END IF;
    SELECT transition_seq INTO final_seq FROM processing_run
    WHERE id=a.final_quality_transition_id AND opportunity_revision_id=rev.id AND event_type='QUALITY_TRANSITION';
    IF final_seq IS DISTINCT FROM rev.current_transition_seq THEN
        RAISE EXCEPTION 'Refresh final quality decision before finalization' USING ERRCODE='23514';
    END IF;
    -- 채택 포인터·묶음·해시와 대표 011 집합(같은 잠금 아래).
    PERFORM fn_be3_check_finalization_inputs(a.id);

    -- 대상은 UUID 문자열 배열이다. 다른 표현은 건너뛰지 않고 거절한다.
    IF jsonb_typeof(a.target_item_ids_json) IS DISTINCT FROM 'array'
       OR EXISTS (SELECT 1 FROM jsonb_array_elements(a.target_item_ids_json) v WHERE jsonb_typeof(v)<>'string') THEN
        RAISE EXCEPTION 'target_item_ids_json requires UUID strings; agree contract before using another representation' USING ERRCODE='22023';
    END IF;
    SELECT COALESCE(array_agg(value::uuid ORDER BY value::uuid),ARRAY[]::uuid[])
    INTO declared FROM jsonb_array_elements_text(a.target_item_ids_json);
    -- V202611121600_03: 참가 제한(과업 적합도 의도적 미실행)은 103이 0행이다. 위 입력 검사(fn_be3_check_finalization_inputs)가
    -- 그 모양(101 적합도 UNDETERMINED·과업 0·비교 0)을 이미 확인했으므로, 고정 대상 가운데 과업(011)은 결과 없이 둔다. 자격·평가 대상은 그대로 대조한다
    IF a.eligibility_summary='PARTICIPATION_RESTRICTED' AND NOT EXISTS (SELECT 1 FROM requirement_results WHERE analysis_id=a.id) THEN
        SELECT COALESCE(array_agg(x ORDER BY x),ARRAY[]::uuid[]) INTO declared FROM unnest(declared) x
        WHERE NOT EXISTS (SELECT 1 FROM requirement q WHERE q.id=x);
    END IF;
    SELECT COALESCE(array_agg(id ORDER BY id),ARRAY[]::uuid[]) INTO actual FROM (
        SELECT eligibility_rule_id id FROM eligibility_results WHERE analysis_id=a.id
        UNION ALL SELECT requirement_id FROM requirement_results WHERE analysis_id=a.id
        UNION ALL SELECT evaluation_criterion_id FROM evaluation_preparation_results WHERE analysis_id=a.id) t;
    IF actual IS DISTINCT FROM declared THEN
        RAISE EXCEPTION 'Every fixed target requires exactly one result; no missing/extra targets' USING ERRCODE='23514';
    END IF;
    IF EXISTS (SELECT 1 FROM eligibility_results r JOIN eligibility_rule e ON e.id=r.eligibility_rule_id
               WHERE r.analysis_id=a.id AND e.opportunity_revision_id NOT IN (rev.id,coalesce(rev.parent_opportunity_revision_id,rev.id))) OR
       EXISTS (SELECT 1 FROM eligibility_results r WHERE r.analysis_id=a.id
               AND NOT EXISTS (SELECT 1 FROM eligibility_rule e WHERE e.id=r.eligibility_rule_id)) OR
       EXISTS (SELECT 1 FROM evaluation_preparation_results r WHERE r.analysis_id=a.id AND NOT EXISTS (
               SELECT 1 FROM evaluation_criterion c WHERE c.id=r.evaluation_criterion_id
                 AND c.opportunity_revision_id IN (rev.id,coalesce(rev.parent_opportunity_revision_id,rev.id)))) THEN
        RAISE EXCEPTION 'Eligibility or evaluation target is outside the analysed notice' USING ERRCODE='23514';
    END IF;
    IF EXISTS (SELECT 1 FROM eligibility_results r WHERE r.analysis_id=a.id AND r.judgment_status='SATISFIED'
        AND NOT r.is_not_applicable AND NOT EXISTS (SELECT 1 FROM analysis_evidence_links e WHERE e.eligibility_result_id=r.id AND e.evidence_role='SUPPORTING')) OR
       EXISTS (SELECT 1 FROM requirement_results r WHERE r.analysis_id=a.id AND r.relevance_status IN ('DIRECT','PARTIAL','INDIRECT')
        AND NOT EXISTS (SELECT 1 FROM analysis_evidence_links e WHERE e.requirement_result_id=r.id AND e.evidence_role='SUPPORTING')) OR
       EXISTS (SELECT 1 FROM evaluation_preparation_results r WHERE r.analysis_id=a.id AND r.preparation_status='READY'
        AND NOT EXISTS (SELECT 1 FROM analysis_evidence_links e WHERE e.evaluation_preparation_result_id=r.id AND e.evidence_role='SUPPORTING')) THEN
        RAISE EXCEPTION 'Positive result requires supporting evidence' USING ERRCODE='23514';
    END IF;
    IF EXISTS (SELECT 1 FROM analysis_evidence_links l WHERE l.analysis_id=a.id
        AND fn_be3_profile_evidence_usable(l.company_profile_revision_evidence_id,pr.company_id,pr.id,a.data_basis) IS DISTINCT FROM true) THEN
        RAISE EXCEPTION 'Analysis evidence is unavailable or outside permitted scope' USING ERRCODE='23514';
    END IF;
    IF fn_check_result_summary_json(a.result_summary_json) IS DISTINCT FROM true THEN
        RAISE EXCEPTION 'Invalid result summary structure' USING ERRCODE='23514';
    END IF;
    -- 대표 자격: 선언된 자격 대상 중 최상위 필수 규칙별로 먼저 조합하고 규칙 사이는 AND(기능명세 3.2). 해당 없음은 제외.
    SELECT array_agg(j ORDER BY r.rule_order,r.id),bool_or(j='COMPANY_INFO_REQUIRED'),bool_or(j='SOURCE_REVIEW_REQUIRED')
    INTO group_statuses,needs_company_input,needs_source_review
    FROM (SELECT id,rule_order FROM eligibility_rule
          WHERE id=ANY(declared) AND parent_rule_id IS NULL AND is_mandatory) r
    CROSS JOIN LATERAL fn_be3_rule_judgment(a.id,r.id) j WHERE j IS NOT NULL;
    IF group_statuses IS NULL THEN
        IF a.result_summary_json#>'{sorting_basis,eligibility_confirmation_ratio}' IS DISTINCT FROM 'null'::jsonb THEN
            RAISE EXCEPTION 'Zero applicable groups require a null confirmation ratio' USING ERRCODE='23514';
        END IF;
        -- 자격 0조건의 세 증명(검토 완료·누락 없음·적용 확인) 계약 전에는 원문 확인 필요로 둔다.
        expected_summary:='SOURCE_REVIEW_REQUIRED';
    ELSE
        expected_summary:=fn_be3_combine_judgments(group_statuses,'AND');
    END IF;
    IF EXISTS (SELECT 1 FROM analysis_filter_results f WHERE f.analysis_id=a.id AND f.application_status='EXCLUDED') THEN
        expected_summary:='PARTICIPATION_RESTRICTED';
        IF a.recommendation_group IS DISTINCT FROM 'EXCLUDED_ELIGIBILITY' THEN
            RAISE EXCEPTION 'Excluded filter requires EXCLUDED_ELIGIBILITY' USING ERRCODE='23514';
        END IF;
    END IF;
    IF expected_summary IS DISTINCT FROM a.eligibility_summary THEN
        RAISE EXCEPTION 'Representative eligibility % differs from recomposition %',a.eligibility_summary,expected_summary
            USING ERRCODE='23514';
    END IF;
    IF a.task_fit_summary='UNDETERMINED' AND
       a.result_summary_json#>'{sorting_basis,task_fit_score}' IS DISTINCT FROM 'null'::jsonb THEN
        RAISE EXCEPTION 'Undetermined task fit requires a null sorting score' USING ERRCODE='23514';
    END IF;
    IF a.recommendation_group IN ('PRIORITY_REVIEW','FIT_REVIEW') AND
       a.result_summary_json#>'{sorting_basis,eligibility_confirmation_ratio}' IS DISTINCT FROM 'null'::jsonb THEN
        RAISE EXCEPTION 'Priority and fit review groups require a null confirmation ratio' USING ERRCODE='23514';
    END IF;
    needs_company_input:=COALESCE(needs_company_input,false);
    needs_source_review:=COALESCE(needs_source_review,false) OR expected_summary='SOURCE_REVIEW_REQUIRED';
    -- New scoped contract only: a resolved OR/AND summary must not hide remaining source uncertainty.
    needs_source_review:=needs_source_review OR EXISTS(
        SELECT FROM analysis_llm_ledger e WHERE e.analysis_id=a.id AND e.kind='CALL' AND e.stage='EXTRACTION'
        AND e.request_id::text=a.fixed_input_json#>>'{execution,extractionRequestId}'
        AND e.manifest_checksum=a.fixed_input_json#>>'{execution,manifestChecksum}'
        AND (e.manifest_json#>>'{extraction,promptVersion}',e.manifest_json#>>'{extraction,responseSchemaVersion}') IN
            (('extraction-v6','extraction-response-v4-scoped'),('notice-methods-v2','notice-methods-response-v2-scoped'))
        AND e.transport_status='RECEIVED' AND e.validation_status='VALIDATED' AND e.response_capture_complete
        AND e.access_blocked_at IS NULL AND e.purged_at IS NULL
        AND jsonb_typeof(e.validated_result_json#>'{review,issues}')='array'
        AND jsonb_array_length(e.validated_result_json#>'{review,issues}')>0);

    IF a.result_summary_json#>'{flags,needs_company_input}' IS DISTINCT FROM to_jsonb(needs_company_input) OR
       a.result_summary_json#>'{flags,needs_source_review}' IS DISTINCT FROM to_jsonb(needs_source_review) THEN
        RAISE EXCEPTION 'Summary flags differ from recomputation' USING ERRCODE='23514';
    END IF;
    FOR summary_item IN
        SELECT value FROM jsonb_array_elements(a.result_summary_json->'reasons')
        UNION ALL SELECT value FROM jsonb_array_elements(a.result_summary_json->'company_strengths')
        UNION ALL SELECT value FROM jsonb_array_elements(a.result_summary_json->'required_actions')
    LOOP
        result_ref:=summary_item->'ref';
        IF result_ref IS NULL OR result_ref='null'::jsonb THEN
            -- API 3.15 고정 문구 6종의 발생 증명은 BE2 선택·검수 스냅숏 계약 뒤에 받는다. 문구만으로 허용하지 않는다.
            RAISE EXCEPTION 'Generic summary occurrence proof validation is not configured' USING ERRCODE='55000';
        END IF;
        result_id:=(result_ref->>'id')::uuid;
        result_found:=false;
        CASE result_ref->>'type'
            WHEN 'ELIGIBILITY_RESULT' THEN
                SELECT EXISTS(SELECT 1 FROM eligibility_results WHERE id=result_id AND analysis_id=a.id) INTO result_found;
            WHEN 'REQUIREMENT_RESULT' THEN
                SELECT EXISTS(SELECT 1 FROM requirement_results WHERE id=result_id AND analysis_id=a.id) INTO result_found;
            WHEN 'EVALUATION_PREPARATION_RESULT' THEN
                SELECT EXISTS(SELECT 1 FROM evaluation_preparation_results WHERE id=result_id AND analysis_id=a.id) INTO result_found;
            ELSE result_found:=false;
        END CASE;
        IF NOT result_found THEN
            RAISE EXCEPTION 'Summary reference does not belong to this analysis' USING ERRCODE='23514';
        END IF;
    END LOOP;
    deadline_text:=a.result_summary_json#>>'{sorting_basis,effective_deadline_at}';
    IF deadline_text IS NOT NULL THEN
        BEGIN
            PERFORM deadline_text::timestamptz;
        EXCEPTION WHEN invalid_datetime_format OR datetime_field_overflow OR invalid_time_zone_displacement_value THEN
            RAISE EXCEPTION 'Summary deadline is not a valid timestamp' USING ERRCODE='23514';
        END;
    END IF;
    SELECT p.allowed_for_publication INTO allowed FROM fn_quality_policy(rev.overall_status::text,rev.quality_state_json) p;
    outcome:='PUBLISHED';
    IF allowed IS DISTINCT FROM true THEN outcome:='QUALITY_NOT_ALLOWED'; END IF;
    IF EXISTS (SELECT 1 FROM opportunity_revision r WHERE r.opportunity_id=rev.opportunity_id
               AND r.revision_status='FINALIZED' AND r.revision_no>rev.revision_no) OR
       EXISTS (SELECT 1 FROM company_profile_revisions p WHERE p.company_id=pr.company_id
               AND p.data_basis=pr.data_basis AND p.profile_status='FINALIZED' AND p.revision_no>pr.revision_no) THEN
        outcome:='SUPERSEDED';
    END IF;
    IF a.analysis_job_item_id IS NOT NULL THEN
        SELECT max(i.request_sequence) INTO latest_sequence FROM analysis_job_items i
        JOIN analysis_jobs j ON j.id=i.analysis_job_id
        JOIN analysis_jobs own_job ON own_job.id=a.analysis_job_id
        WHERE i.company_id=pr.company_id AND i.opportunity_id=rev.opportunity_id AND i.data_basis=a.data_basis
          AND j.application_context_hash=own_job.application_context_hash AND j.rules_version=own_job.rules_version
          AND j.application_context_json=own_job.application_context_json;
        IF latest_sequence>a.request_sequence THEN outcome:='SUPERSEDED'; END IF;
    END IF;
    -- PUBLIC_ONLY 게시 직전 기업 잠금 안에서 활성 관리자 후보를 다시 확인한다.
    IF a.data_basis='PUBLIC_ONLY' AND NOT fn_be3_has_active_admin_candidate(pr.company_id) THEN
        outcome:='QUALITY_NOT_ALLOWED';
    END IF;
    IF outcome='PUBLISHED' THEN
        IF old_id IS NULL THEN
            next_version:=1;
        ELSE
            SELECT analysis_version INTO previous_version FROM company_opportunity_analyses WHERE id=old_id;
            IF previous_version IS NULL OR previous_version<1 OR previous_version=9223372036854775807 THEN
                RAISE EXCEPTION 'Invalid or exhausted previous publication number' USING ERRCODE='23514';
            END IF;
            next_version:=previous_version+1;
        END IF;
    END IF;
    IF outcome='PUBLISHED' AND old_id IS NOT NULL AND old_id<>a.id THEN
        UPDATE company_opportunity_analyses SET publication_outcome='SUPERSEDED' WHERE id=old_id;
    END IF;
    UPDATE company_opportunity_analyses SET analysis_status='SUCCEEDED',publication_outcome=outcome,analysis_version=next_version,
        current_validity=CASE WHEN outcome='PUBLISHED' THEN 'CURRENT' ELSE 'NO_RESULT' END,
        completed_at=COALESCE(completed_at,statement_timestamp()),finalized_at=statement_timestamp() WHERE id=a.id;
    IF a.analysis_job_item_id IS NOT NULL THEN
        UPDATE analysis_job_items SET item_status='SUCCEEDED',completed_at=statement_timestamp()
        WHERE id=a.analysis_job_item_id;
    END IF;
    IF outcome<>'PUBLISHED' THEN RETURN outcome; END IF;
    INSERT INTO current_recommendations
        (id,company_id,opportunity_id,data_basis,analysis_id,publication_status,published_at,
         published_request_sequence,published_quality_transition_seq,valid_until)
    VALUES (pointer_id,pr.company_id,rev.opportunity_id,a.data_basis,a.id,'VISIBLE',statement_timestamp(),
            a.request_sequence,final_seq,a.valid_until)
    ON CONFLICT (company_id,opportunity_id,data_basis) DO UPDATE SET
        analysis_id=EXCLUDED.analysis_id,publication_status='VISIBLE',published_at=EXCLUDED.published_at,
        published_request_sequence=EXCLUDED.published_request_sequence,
        published_quality_transition_seq=EXCLUDED.published_quality_transition_seq,
        valid_until=EXCLUDED.valid_until,blocked_at=NULL,block_reason=NULL;
    INSERT INTO recommendation_changes
        (id,new_analysis_id,previous_analysis_id,change_type,change_reason,changed_at,publication_event_key,company_id,opportunity_id,data_basis)
    VALUES (change_id,a.id,old_id,CASE WHEN old_id IS NULL THEN 'INITIAL' ELSE 'REPLACE' END,
            'Analysis finalized',statement_timestamp(),event_key,pr.company_id,rev.opportunity_id,a.data_basis);
    RETURN outcome;
END;
$$;

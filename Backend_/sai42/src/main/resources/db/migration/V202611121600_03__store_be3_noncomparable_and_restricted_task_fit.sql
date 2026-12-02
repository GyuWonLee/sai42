-- BE3 과업 적합도 저장 규칙(AI 수용안 11-11 → BE3 확정, 협의 2번). 워커 개방 전 필수(체크리스트 §4·§11).
-- 번호: backend 최신 V202611121500_01(BE1 !415) 뒤(처음 1300_03, !415가 1500_01로 병합되어 다시 옮김).
-- 1) 정상 비교 불가 과업(9.6 nonComparableReason = NOTICE_TEXT_AMBIGUOUS·COMPANY_INFORMATION_INSUFFICIENT)을 103에 저장한다.
--    comparable=false, relevance_status=NULL, non_comparable_reason=사유. 0점(NO_EVIDENCE)으로 저장하지 않는다.
--    EXTRACTION_FAILED·미실행·누락/중복·허용 밖 근거는 지금처럼 성공 103 없이 보류한다(9.6 검증기가 거절).
--    기존 행은 comparable=true(기본값)로 그대로다.
-- 2) 참가 제한(PARTICIPATION_RESTRICTED) 분석은 과업 적합도를 의도적으로 실행하지 않는다: 9.6 미호출·103 0행·101 적합도 UNDETERMINED·과업 0·비교 0.
--    최종화 입력 검사(fn_be3_check_finalization_inputs)가 이 모양만 과업 집합 검사에서 뺀다. 본문은 V202611082100_03과 같고 이 분기만 더했다.
--    추천 그룹은 과업 적합도와 무관하게 자격 제외로 고정이고 추천 목록(8.1)에도 나오지 않는다.

ALTER TABLE requirement_results ALTER COLUMN relevance_status DROP NOT NULL;
ALTER TABLE requirement_results ADD COLUMN comparable boolean NOT NULL DEFAULT true;
ALTER TABLE requirement_results ADD COLUMN non_comparable_reason text NULL;
ALTER TABLE requirement_results ADD CONSTRAINT ck_requirement_results_comparability CHECK (
    (comparable AND relevance_status IS NOT NULL AND non_comparable_reason IS NULL)
    -- MR !425 리뷰 P2: IN 목록은 사유가 NULL이면 결과가 NULL이라 CHECK를 통과한다. 사유가 반드시 있도록 IS NOT NULL을 함께 건다
    OR (NOT comparable AND relevance_status IS NULL AND non_comparable_reason IS NOT NULL
        AND non_comparable_reason IN ('NOTICE_TEXT_AMBIGUOUS', 'COMPANY_INFORMATION_INSUFFICIENT')));

CREATE OR REPLACE FUNCTION fn_be3_check_finalization_inputs(analysis uuid)
RETURNS void LANGUAGE plpgsql
SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE
    fixed jsonb; parent_revision uuid; bundle uuid; pointer_seq bigint; bundle_hash text;
    area_status text; area_reason text; proof text; area_selection text;
    review_id uuid; selection_id uuid; expected uuid[]; actual uuid[]; a record;
BEGIN
    SELECT a0.fixed_input_json->'adoption' AS adoption, coalesce(r.parent_opportunity_revision_id, r.id) AS parent_id,
           a0.task_fit_summary, a0.task_fit_total_count, a0.task_fit_comparable_count, a0.primary_reason, a0.eligibility_summary
    INTO STRICT a
    FROM company_opportunity_analyses a0 JOIN opportunity_revision r ON r.id = a0.opportunity_revision_id
    WHERE a0.id = analysis;
    fixed := a.adoption;
    parent_revision := a.parent_id;
    IF jsonb_typeof(fixed) IS DISTINCT FROM 'object' OR jsonb_typeof(fixed->'bundleId') IS DISTINCT FROM 'string'
       OR jsonb_typeof(fixed->'pointerSeq') IS DISTINCT FROM 'number' OR jsonb_typeof(fixed->'contentHash') IS DISTINCT FROM 'string'
       OR jsonb_typeof(fixed#>'{tasksArea,status}') IS DISTINCT FROM 'string'
       OR (fixed->>'bundleId') !~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
       OR (fixed->>'pointerSeq') !~ '^[1-9][0-9]{0,17}$' THEN
        RAISE EXCEPTION 'ADOPTION_INPUT_MISSING' USING ERRCODE = '23514';
    END IF;
    bundle := (fixed->>'bundleId')::uuid;
    pointer_seq := (fixed->>'pointerSeq')::bigint;
    bundle_hash := fixed->>'contentHash';
    area_status := fixed#>>'{tasksArea,status}';
    area_reason := fixed#>>'{tasksArea,reason}';
    proof := fixed#>>'{tasksArea,proofRef}';
    area_selection := fixed#>>'{tasksArea,taskSelectionId}';

    -- BE2 채택 전환과 직렬화한다. 이 TX가 끝날 때까지 포인터를 앞당길 수 없다.
    PERFORM 1 FROM notice_adoption_pointer WHERE opportunity_revision_id = parent_revision FOR SHARE;
    IF fn_be2_check_current_adoption(parent_revision, pointer_seq, bundle, bundle_hash) IS DISTINCT FROM 'MATCHES' THEN
        RAISE EXCEPTION 'ADOPTION_NOT_CURRENT' USING ERRCODE = '23514';
    END IF;
    SELECT b.review_snapshot_id, b.task_selection_id INTO STRICT review_id, selection_id
    FROM notice_adoption_bundle b WHERE b.id = bundle AND b.opportunity_revision_id = parent_revision;

    IF area_status = 'EMPTY_CONFIRMED' THEN
        IF proof IS DISTINCT FROM review_id::text THEN
            RAISE EXCEPTION 'EMPTY_PROOF_MISMATCH' USING ERRCODE = '23514';
        END IF;
        IF EXISTS (SELECT FROM requirement_results WHERE analysis_id = analysis) THEN
            RAISE EXCEPTION 'TASK_SET_MISMATCH' USING ERRCODE = '23514';
        END IF;
        IF a.task_fit_summary IS DISTINCT FROM 'UNDETERMINED' OR coalesce(a.task_fit_total_count, 0) <> 0
           OR coalesce(a.task_fit_comparable_count, 0) <> 0 OR a.primary_reason IS DISTINCT FROM 'NO_CORE_TASKS' THEN
            RAISE EXCEPTION 'EMPTY_TASK_RESULT_MISMATCH' USING ERRCODE = '23514';
        END IF;
        IF area_reason = 'NO_CORE_TASKS_CONFIRMED' THEN
            -- ⓐ 묶음의 S3이고 그 S3가 묶음 S2를 가리킨다
            IF area_selection IS NULL OR selection_id IS NULL OR area_selection IS DISTINCT FROM selection_id::text
               OR NOT EXISTS (SELECT FROM notice_core_task_selection s WHERE s.id = selection_id AND s.review_snapshot_id = review_id
                                 AND s.unresolved_count = 0)            -- ⓑ
               OR EXISTS (SELECT FROM notice_core_task_selection_item i
                          WHERE i.task_selection_id = selection_id AND i.core_task_key IS NOT NULL)  -- ⓒ
               OR EXISTS (SELECT FROM requirement q                      -- ⓓ
                          JOIN notice_review_area_adoption adopted ON adopted.result_set_id = q.result_set_id
                               AND adopted.review_snapshot_id = review_id AND adopted.area = 'TASK'
                          WHERE q.requirement_type IN ('TASK', 'DELIVERABLE') AND NOT EXISTS (
                              SELECT FROM notice_core_task_selection_item i
                              WHERE i.task_selection_id = selection_id AND i.requirement_id = q.id
                                AND i.disposition = 'EXCLUDED' AND btrim(coalesce(i.reason, '')) <> '')) THEN
                RAISE EXCEPTION 'EMPTY_PROOF_MISMATCH' USING ERRCODE = '23514';
            END IF;
        ELSIF area_reason IS NULL OR area_reason = 'NONE_FOUND' THEN
            IF area_selection IS NOT NULL OR EXISTS (
                SELECT FROM requirement q
                JOIN notice_review_area_adoption adopted ON adopted.result_set_id = q.result_set_id
                     AND adopted.review_snapshot_id = review_id AND adopted.area = 'TASK'
                WHERE q.requirement_type IN ('TASK', 'DELIVERABLE')) THEN
                RAISE EXCEPTION 'EMPTY_PROOF_MISMATCH' USING ERRCODE = '23514';
            END IF;
        ELSE
            RAISE EXCEPTION 'TASK_AREA_NOT_READY' USING ERRCODE = '23514';
        END IF;
        RETURN;
    ELSIF area_status IS DISTINCT FROM 'READY_DATA' THEN
        RAISE EXCEPTION 'TASK_AREA_NOT_READY' USING ERRCODE = '23514';
    END IF;

    IF a.primary_reason = 'NO_CORE_TASKS' THEN
        RAISE EXCEPTION 'EMPTY_TASK_RESULT_MISMATCH' USING ERRCODE = '23514';
    END IF;
    IF selection_id IS NULL THEN
        RAISE EXCEPTION 'TASK_SET_MISMATCH' USING ERRCODE = '23514';
    END IF;
    -- 참가 제한(11-11 AI 수용안·BE3 확정): 과업 적합도 의도적 미실행. 9.6을 부르지 않아 103이 0행이고 101은 적합도 UNDETERMINED·과업 0·비교 0이다.
    -- 이 모양일 때만 과업 집합 검사를 건너뛴다(103이 일부만 있으면 아래 검사가 그대로 거절한다).
    IF a.eligibility_summary = 'PARTICIPATION_RESTRICTED' AND NOT EXISTS (SELECT FROM requirement_results WHERE analysis_id = analysis) THEN
        IF a.task_fit_summary IS DISTINCT FROM 'UNDETERMINED' OR coalesce(a.task_fit_total_count, 0) <> 0
           OR coalesce(a.task_fit_comparable_count, 0) <> 0 THEN
            RAISE EXCEPTION 'RESTRICTED_TASK_RESULT_MISMATCH' USING ERRCODE = '23514';
        END IF;
        RETURN;
    END IF;
    IF EXISTS (
        SELECT FROM requirement_results rr
        LEFT JOIN requirement q ON q.id = rr.requirement_id
        WHERE rr.analysis_id = analysis AND NOT EXISTS (
            SELECT FROM notice_review_area_adoption adopted
            WHERE adopted.review_snapshot_id = review_id AND adopted.area = 'TASK' AND adopted.result_set_id = q.result_set_id)
    ) THEN
        RAISE EXCEPTION 'RESULT_SET_MISMATCH' USING ERRCODE = '23514';
    END IF;
    SELECT coalesce(array_agg(i.requirement_id ORDER BY i.requirement_id), ARRAY[]::uuid[]) INTO expected
    FROM notice_core_task_selection_item i WHERE i.task_selection_id = selection_id AND i.core_task_key IS NOT NULL;
    SELECT coalesce(array_agg(rr.requirement_id ORDER BY rr.requirement_id), ARRAY[]::uuid[]) INTO actual
    FROM requirement_results rr WHERE rr.analysis_id = analysis;
    IF cardinality(expected) = 0 OR expected IS DISTINCT FROM actual THEN
        RAISE EXCEPTION 'TASK_SET_MISMATCH' USING ERRCODE = '23514';
    END IF;
END;
$$;

DO $$
DECLARE f record;
BEGIN
    FOR f IN SELECT p.oid,p.oid::regprocedure AS signature FROM pg_proc p
        WHERE p.pronamespace='${flyway:defaultSchema}'::regnamespace AND p.proname='fn_be3_check_finalization_inputs' LOOP
        EXECUTE format('REVOKE ALL ON FUNCTION %s FROM PUBLIC',f.signature);
        IF EXISTS (SELECT FROM pg_roles WHERE rolname='sai42_app') THEN
            EXECUTE format('REVOKE ALL ON FUNCTION %s FROM sai42_app',f.signature);
            IF has_function_privilege('sai42_app',f.oid,'EXECUTE') THEN
                RAISE EXCEPTION 'Inactive BE3 function executable through role inheritance: %',f.signature USING ERRCODE='42501';
            END IF;
        END IF;
    END LOOP;
END $$;

-- 3) 최종화(sp_finalize_analysis)의 "고정 대상마다 결과 하나" 검사: 참가 제한 미실행 모양이면 과업(011) 대상은 결과 없이 둔다.
--    본문은 V202611081000_03과 같고 이 분기만 더했다. 같은 시그니처로 교체하므로 함수 권한(ACL)과 운영 권한 목록은 바뀌지 않는다.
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

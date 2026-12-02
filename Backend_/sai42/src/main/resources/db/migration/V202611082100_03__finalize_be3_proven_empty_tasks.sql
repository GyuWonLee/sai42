-- 증명된 빈 과업(EMPTY_CONFIRMED) 최종화 경로(BE2 11-08 합의, 체크리스트 §4).
--
-- 합의: 9.6 호출 생략·103 0행, 101은 과업 0·비교 가능 0·적합도 UNDETERMINED·primary_reason NO_CORE_TASKS.
-- 결과는 113에 기록해 분석 상세·무효화·차단·대체가 기존대로 동작하게 하고, 추천 목록 조회에서만 뺀다(BE3 11-08 결정).
-- 최종화는 잠금 아래 BE2 포트와 같은 조건을 다시 확인한다(V202611081000_03의 fn_be3_check_finalization_inputs를 바꾼다).
--   공통: tasksArea.proofRef = 채택 묶음의 S2, 103 0행, 101 과업 칸·사유가 위와 같음.
--   NONE_FOUND(사유 없음 포함): TASK로 채택한 R에 011(TASK·DELIVERABLE)이 하나도 없음, taskSelectionId 없음.
--   NO_CORE_TASKS_CONFIRMED: ⓐ taskSelectionId = 묶음 S3이고 S3가 묶음 S2를 가리킴 ⓑ S3 unresolved_count = 0
--     ⓒ S3 채택(core_task_key 있음) 0행 ⓓ TASK로 채택한 R의 011(TASK·DELIVERABLE) 전부가 S3에 EXCLUDED + 사유로 있음.
--   CORE_TASKS_NOT_SELECTED·NOT_READY는 보류(TASK_AREA_NOT_READY).
-- READY_DATA는 기존 검사 그대로이며 NO_CORE_TASKS 사유를 쓸 수 없다.
-- 101 fixed_input_json.adoption.tasksArea에 reason·taskSelectionId를 더한다(입력 고정이 BE2 포트 값을 그대로 옮긴다).

CREATE OR REPLACE FUNCTION fn_be3_check_finalization_inputs(analysis uuid)
RETURNS void LANGUAGE plpgsql
SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE
    fixed jsonb; parent_revision uuid; bundle uuid; pointer_seq bigint; bundle_hash text;
    area_status text; area_reason text; proof text; area_selection text;
    review_id uuid; selection_id uuid; expected uuid[]; actual uuid[]; a record;
BEGIN
    SELECT a0.fixed_input_json->'adoption' AS adoption, coalesce(r.parent_opportunity_revision_id, r.id) AS parent_id,
           a0.task_fit_summary, a0.task_fit_total_count, a0.task_fit_comparable_count, a0.primary_reason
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

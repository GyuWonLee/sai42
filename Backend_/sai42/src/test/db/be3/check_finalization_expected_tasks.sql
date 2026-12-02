-- 2차-2 초안 검증. 실제 최종화는 잠금 아래 고정 채택 묶음과 103에서 이 값을 읽는다.
-- 운영 Flyway 편입 및 103↔011 복합 FK는 별도 계약이다. 106 제출 서류는 이 검사의 대상이 아니다.
CREATE FUNCTION pg_temp.check_expected_tasks(
    fixed_bundle uuid, current_bundle uuid, expected uuid[], actual uuid[],
    area_status text, proof_ref uuid
) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF fixed_bundle IS NULL OR fixed_bundle IS DISTINCT FROM current_bundle THEN
        RAISE EXCEPTION 'ADOPTION_MISMATCH' USING ERRCODE = '23514';
    END IF;
    IF area_status = 'EMPTY_CONFIRMED' THEN
        IF proof_ref IS NULL OR cardinality(expected) IS DISTINCT FROM 0
            OR cardinality(actual) IS DISTINCT FROM 0 THEN
            RAISE EXCEPTION 'EMPTY_PROOF_MISMATCH' USING ERRCODE = '23514';
        END IF;
        RETURN;
    END IF;
    IF area_status IS DISTINCT FROM 'READY_DATA' OR coalesce(cardinality(expected), 0) = 0
        OR actual IS NULL OR array_position(expected, NULL) IS NOT NULL
        OR array_position(actual, NULL) IS NOT NULL
        OR cardinality(expected) <> (SELECT count(DISTINCT id) FROM unnest(expected) AS x(id))
        OR cardinality(actual) <> (SELECT count(DISTINCT id) FROM unnest(actual) AS x(id))
        OR NOT (expected @> actual AND actual @> expected) THEN
        RAISE EXCEPTION 'TASK_SET_MISMATCH' USING ERRCODE = '23514';
    END IF;
END $$;

-- The finalizer supplies the current bundle read under its locks. Read TASK result sets from S2 and representatives from S3.
CREATE FUNCTION pg_temp.check_stored_task_results(
    target_analysis uuid, fixed_bundle uuid, current_bundle uuid, area_status text, proof_ref uuid
) RETURNS void LANGUAGE plpgsql AS $$
DECLARE
    review_id uuid;
    selection_id uuid;
    expected uuid[];
    actual uuid[];
BEGIN
    SELECT b.review_snapshot_id, b.task_selection_id INTO review_id, selection_id
    FROM company_opportunity_analyses a
    JOIN opportunity_revision r ON r.id = a.opportunity_revision_id
    JOIN notice_adoption_bundle b ON b.id = current_bundle
        AND b.opportunity_revision_id = coalesce(r.parent_opportunity_revision_id, r.id)
    WHERE a.id = target_analysis;
    IF NOT FOUND OR fixed_bundle IS DISTINCT FROM current_bundle THEN
        RAISE EXCEPTION 'ADOPTION_MISMATCH' USING ERRCODE = '23514';
    END IF;
    IF area_status = 'EMPTY_CONFIRMED' AND proof_ref IS DISTINCT FROM review_id THEN
        RAISE EXCEPTION 'EMPTY_PROOF_MISMATCH' USING ERRCODE = '23514';
    END IF;
    IF EXISTS (
        SELECT FROM requirement_results r
        LEFT JOIN requirement q ON q.id = r.requirement_id
        WHERE r.analysis_id = target_analysis AND NOT EXISTS (
            SELECT FROM notice_review_area_adoption adopted
            WHERE adopted.review_snapshot_id = review_id AND adopted.area = 'TASK'
                AND adopted.result_set_id = q.result_set_id
        )
    ) THEN
        RAISE EXCEPTION 'RESULT_SET_MISMATCH' USING ERRCODE = '23514';
    END IF;
    SELECT ARRAY(SELECT i.requirement_id FROM notice_core_task_selection_item i
        WHERE i.task_selection_id = selection_id AND i.core_task_key IS NOT NULL)
        INTO expected;
    SELECT ARRAY(SELECT r.requirement_id FROM requirement_results r WHERE r.analysis_id = target_analysis)
        INTO actual;
    PERFORM pg_temp.check_expected_tasks(fixed_bundle, current_bundle, expected, actual, area_status, proof_ref);
END $$;

-- These inputs must be read again by the eventual finalization routine under its locks.
CREATE FUNCTION pg_temp.check_publication_snapshot(
    fixed_transition uuid, current_transition uuid, publication_allowed boolean,
    fixed_pointer_seq bigint, current_pointer_seq bigint, sources_usable boolean
) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF fixed_transition IS NULL OR fixed_transition IS DISTINCT FROM current_transition
        OR publication_allowed IS DISTINCT FROM true THEN
        RAISE EXCEPTION 'QUALITY_NOT_CURRENT' USING ERRCODE = '23514';
    END IF;
    IF fixed_pointer_seq IS NULL OR fixed_pointer_seq < 1 OR fixed_pointer_seq IS DISTINCT FROM current_pointer_seq THEN
        RAISE EXCEPTION 'ADOPTION_NOT_CURRENT' USING ERRCODE = '23514';
    END IF;
    IF sources_usable IS DISTINCT FROM true THEN
        RAISE EXCEPTION 'EVIDENCE_NOT_USABLE' USING ERRCODE = '23514';
    END IF;
END $$;

-- Draft only. The eventual finalizer owns claim validation, source locking and the atomic publication writes.
CREATE FUNCTION pg_temp.check_locked_publication_inputs(
    target_analysis uuid, fixed_transition uuid, fixed_bundle uuid, fixed_pointer_seq bigint,
    fixed_bundle_hash text, area_status text, proof_ref uuid
) RETURNS void LANGUAGE plpgsql AS $$
DECLARE
    revision_id uuid;
    parent_revision_id uuid;
    current_transition uuid;
    publication_allowed boolean;
BEGIN
    SELECT a.opportunity_revision_id INTO STRICT revision_id
    FROM company_opportunity_analyses a WHERE a.id = target_analysis;
    PERFORM fn_be3_lock_revision_chain(ARRAY[revision_id], false);

    SELECT coalesce(r.parent_opportunity_revision_id, r.id), t.id, policy.allowed_for_publication
    INTO STRICT parent_revision_id, current_transition, publication_allowed
    FROM opportunity_revision r
    LEFT JOIN processing_run t ON t.opportunity_revision_id = r.id AND t.transition_seq = r.current_transition_seq
        AND t.event_type = 'QUALITY_TRANSITION'
    CROSS JOIN LATERAL fn_quality_policy(r.overall_status::text, r.quality_state_json) policy
    WHERE r.id = revision_id;
    IF fixed_transition IS NULL OR current_transition IS DISTINCT FROM fixed_transition
        OR publication_allowed IS DISTINCT FROM true THEN
        RAISE EXCEPTION 'QUALITY_NOT_CURRENT' USING ERRCODE = '23514';
    END IF;
    IF fn_be2_check_current_adoption(parent_revision_id, fixed_pointer_seq, fixed_bundle, fixed_bundle_hash)
        IS DISTINCT FROM 'MATCHES' THEN
        RAISE EXCEPTION 'ADOPTION_NOT_CURRENT' USING ERRCODE = '23514';
    END IF;
    PERFORM pg_temp.check_stored_task_results(target_analysis, fixed_bundle, fixed_bundle, area_status, proof_ref);
END $$;

DO $$
DECLARE
    bundle uuid := gen_random_uuid();
    transition uuid := gen_random_uuid();
    task_a uuid := gen_random_uuid();
    task_b uuid := gen_random_uuid();
    expected uuid[] := ARRAY[task_a, task_b];
    wrong uuid[];
BEGIN
    PERFORM pg_temp.check_publication_snapshot(transition, transition, true, 1, 1, true);
    BEGIN
        PERFORM pg_temp.check_publication_snapshot(transition, transition, false, 1, 1, true);
        RAISE EXCEPTION 'Expected quality downgrade rejection';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    BEGIN
        PERFORM pg_temp.check_publication_snapshot(transition, gen_random_uuid(), true, 1, 1, true);
        RAISE EXCEPTION 'Expected stale quality transition rejection';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    BEGIN
        PERFORM pg_temp.check_publication_snapshot(transition, transition, true, 1, 2, true);
        RAISE EXCEPTION 'Expected newer adoption generation rejection';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    BEGIN
        PERFORM pg_temp.check_publication_snapshot(transition, transition, true, 1, 1, false);
        RAISE EXCEPTION 'Expected withdrawn evidence rejection';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    BEGIN
        PERFORM pg_temp.check_publication_snapshot(transition, transition, true, 1, 1, NULL);
        RAISE EXCEPTION 'Expected unavailable evidence lookup rejection';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    PERFORM pg_temp.check_expected_tasks(bundle, bundle, expected, ARRAY[task_b, task_a], 'READY_DATA', NULL);
    PERFORM pg_temp.check_expected_tasks(bundle, bundle, ARRAY[]::uuid[], ARRAY[]::uuid[], 'EMPTY_CONFIRMED', gen_random_uuid());
    FOREACH wrong SLICE 1 IN ARRAY ARRAY[ARRAY[task_a, task_a], ARRAY[task_a, gen_random_uuid()]] LOOP
        BEGIN
            PERFORM pg_temp.check_expected_tasks(bundle, bundle, expected, wrong, 'READY_DATA', NULL);
            RAISE EXCEPTION 'Expected duplicate or unexpected 011 rejection';
        EXCEPTION WHEN check_violation THEN NULL;
        END;
    END LOOP;
    BEGIN
        PERFORM pg_temp.check_expected_tasks(bundle, bundle, expected, ARRAY[task_a], 'READY_DATA', NULL);
        RAISE EXCEPTION 'Expected missing 011 rejection';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    BEGIN
        PERFORM pg_temp.check_expected_tasks(bundle, gen_random_uuid(), expected, expected, 'READY_DATA', NULL);
        RAISE EXCEPTION 'Expected stale bundle rejection';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    BEGIN
        PERFORM pg_temp.check_expected_tasks(bundle, bundle, ARRAY[]::uuid[], ARRAY[]::uuid[], 'EMPTY_CONFIRMED', NULL);
        RAISE EXCEPTION 'Expected missing proof rejection';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    BEGIN
        PERFORM pg_temp.check_expected_tasks(bundle, bundle, ARRAY[]::uuid[], ARRAY[]::uuid[], 'NOT_READY', gen_random_uuid());
        RAISE EXCEPTION 'Expected an unready area to remain unready even if a proof ID was supplied';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
END $$;

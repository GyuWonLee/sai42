-- BE3 분석 최종화(sp_finalize_analysis)를 운영 Flyway에 편입한다(체크리스트 §4).
--
-- 별도 최종화 TX에서 잠금 아래 다시 확인한 뒤에만 101을 SUCCEEDED로 닫고 113·114를 쓴다.
--   1. 품질: 101 final_quality_transition_id가 현재 015 전이와 같아야 한다. 정책상 게시 불가면 QUALITY_NOT_ALLOWED로 닫는다.
--   2. 채택: 101 fixed_input_json.adoption(입력 고정 때의 BE2 포트 값)이 부모 공고의 현재 채택 포인터·묶음·해시와 같아야 한다.
--   3. 과업: 103은 그 묶음 S3 대표 011(core_task_key 있음)과 정확히 같은 집합이고, 모두 S2가 TASK로 채택한 R의 행이다.
--      EMPTY_CONFIRMED(증명된 빈 과업)는 처리 경로·게시 정책 합의 전까지 거절한다(TASKS_EMPTY_POLICY_PENDING).
--   4. 근거: 연결 근거는 모두 현재 사용 가능하고 범위 안이어야 한다(fn_be3_profile_evidence_usable).
--   5. 대상: target_item_ids_json의 대상마다 결과가 정확히 하나이고 선언 밖 결과가 없어야 한다.
--      자격·평가 대상은 분석 버전 또는 부모 공고 버전의 행이어야 한다. 채택 R 대조는 자격 판정기 계약 뒤에 추가한다.
--
-- 101 fixed_input_json.adoption은 BE3 내부 저장 형식이다(입력 고정 TX가 BE2 포트 FixedInput에서 그대로 옮긴다):
--   {"bundleId": uuid, "pointerSeq": 1 이상, "contentHash": 문자열, "tasksArea": {"status": READY_DATA|EMPTY_CONFIRMED|NOT_READY,
--    "proofRef": uuid|null}}
-- 이 키가 없거나 형식이 다르면 게시하지 않는다(ADOPTION_INPUT_MISSING).
--
-- 로컬 초안(db/be3/07)과 달라진 점: 과업 기대 집합을 분석 버전의 011 전체가 아니라 채택 묶음 S3 대표로 바꿨고,
-- 대표 자격 재조합은 선언된 자격 대상 중 최상위 필수 규칙으로 한다.
-- 앱 역할에는 닫고 런타임 설정기(sp_configure_be3_runtime_role)로만 연다.

CREATE FUNCTION fn_be3_check_finalization_inputs(analysis uuid)
RETURNS void LANGUAGE plpgsql
SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE
    fixed jsonb; parent_revision uuid; bundle uuid; pointer_seq bigint; bundle_hash text;
    area_status text; review_id uuid; selection_id uuid; expected uuid[]; actual uuid[];
BEGIN
    SELECT a.fixed_input_json->'adoption', coalesce(r.parent_opportunity_revision_id, r.id)
    INTO STRICT fixed, parent_revision
    FROM company_opportunity_analyses a JOIN opportunity_revision r ON r.id = a.opportunity_revision_id
    WHERE a.id = analysis;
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

    -- BE2 채택 전환과 직렬화한다. 이 TX가 끝날 때까지 포인터를 앞당길 수 없다.
    PERFORM 1 FROM notice_adoption_pointer WHERE opportunity_revision_id = parent_revision FOR SHARE;
    IF fn_be2_check_current_adoption(parent_revision, pointer_seq, bundle, bundle_hash) IS DISTINCT FROM 'MATCHES' THEN
        RAISE EXCEPTION 'ADOPTION_NOT_CURRENT' USING ERRCODE = '23514';
    END IF;

    IF area_status = 'EMPTY_CONFIRMED' THEN
        RAISE EXCEPTION 'TASKS_EMPTY_POLICY_PENDING' USING ERRCODE = '23514';
    ELSIF area_status IS DISTINCT FROM 'READY_DATA' THEN
        RAISE EXCEPTION 'TASK_AREA_NOT_READY' USING ERRCODE = '23514';
    END IF;

    SELECT b.review_snapshot_id, b.task_selection_id INTO STRICT review_id, selection_id
    FROM notice_adoption_bundle b WHERE b.id = bundle AND b.opportunity_revision_id = parent_revision;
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

CREATE FUNCTION sp_finalize_analysis(analysis uuid, pointer_id uuid, change_id uuid, event_key text)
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

-- 런타임 설정기: V202611072400_03 정의에 sp_finalize_analysis 실행 권한만 더한다.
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
    FOR f IN SELECT p.oid::regprocedure AS signature FROM pg_proc p
        WHERE p.pronamespace='${flyway:defaultSchema}'::regnamespace AND p.proname IN
            ('sp_accept_reanalysis_request','sp_invalidate_analyses','sp_block_recommendations','sp_be3_observe_correction_draft',
             'sp_finalize_analysis','fn_be3_lock_revision_chain','fn_lock_company_opportunity_basis','fn_quality_policy') LOOP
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

-- 운영 활성화 전까지 앱 역할에 닫는다(기본 ACL이 연 권한 포함).
DO $$
DECLARE f record;
BEGIN
    FOR f IN SELECT p.oid,p.oid::regprocedure AS signature FROM pg_proc p
        WHERE p.pronamespace='${flyway:defaultSchema}'::regnamespace
          AND p.proname IN ('sp_finalize_analysis','fn_be3_check_finalization_inputs','sp_configure_be3_runtime_role') LOOP
        EXECUTE format('REVOKE ALL ON FUNCTION %s FROM PUBLIC',f.signature);
        IF EXISTS (SELECT FROM pg_roles WHERE rolname='sai42_app') THEN
            EXECUTE format('REVOKE ALL ON FUNCTION %s FROM sai42_app',f.signature);
            IF has_function_privilege('sai42_app',f.oid,'EXECUTE') THEN
                RAISE EXCEPTION 'Inactive BE3 function executable through role inheritance: %',f.signature USING ERRCODE='42501';
            END IF;
        END IF;
    END LOOP;
END $$;

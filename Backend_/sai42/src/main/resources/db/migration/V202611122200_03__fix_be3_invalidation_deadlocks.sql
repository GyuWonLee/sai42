-- BE3 무효화 교착 2건 수정(2026-11-12, 실제 PG16 경합 시험 Be3InvalidationEntryRaceTest에서 재현)
-- ① 공고 취소 무효화 × 기업 정리 무효화(40P01): 기업 정리의 내용 비우기가 같은 TX에서 이미 무효화로 고친 분석 행을 다시 고치면
--    PostgreSQL이 외래키를 다시 확인하며 opportunity_revision에 FOR KEY SHARE를 건다. 공고 무효화는 fn_be3_lock_revision_chain(…, true)로
--    공고·판을 FOR UPDATE로 잡은 채 기업 행을 기다려 순환이 생겼다. 배타 잠금을 FOR NO KEY UPDATE로 바꾼다
--    (최종화의 FOR SHARE와는 계속 충돌해 공고 대상 직렬화는 그대로다).
-- ② 같은 정리 대기 ID로 들어온 BE1 두 경로(첫 관리자 확정: 기업 → ID, 정리 작업: ID → 기업) 교착: 기업 범위 대상은 기업 행을 먼저 잠근다.
-- 두 함수의 나머지 정의는 직전 판 그대로다(fn_be3_lock_revision_chain: V202611052103_03, sp_invalidate_analyses: V202611102330_03).

CREATE OR REPLACE FUNCTION fn_be3_lock_revision_chain(revisions uuid[], exclusive_lock boolean DEFAULT false)
RETURNS void LANGUAGE plpgsql VOLATILE
SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE ids uuid[];
BEGIN
    WITH RECURSIVE chain AS (
        SELECT id,parent_opportunity_revision_id FROM "${flyway:defaultSchema}".opportunity_revision WHERE id=ANY(revisions)
        UNION
        SELECT p.id,p.parent_opportunity_revision_id FROM "${flyway:defaultSchema}".opportunity_revision p
        JOIN chain c ON c.parent_opportunity_revision_id=p.id
    ) SELECT array_agg(id) INTO ids FROM chain;
    -- 11-12: 배타 잠금은 FOR NO KEY UPDATE. 최종화의 FOR SHARE와는 그대로 충돌하고, 같은 TX의 행 재수정이 거는
    -- 외래키 확인 잠금(FOR KEY SHARE)은 막지 않는다(기업 정리 무효화와의 교착 방지).
    IF exclusive_lock THEN
        PERFORM o.id FROM "${flyway:defaultSchema}".opportunity o WHERE o.id IN (
            SELECT opportunity_id FROM "${flyway:defaultSchema}".opportunity_revision WHERE id=ANY(ids)) ORDER BY o.id FOR NO KEY UPDATE;
        PERFORM r.id FROM "${flyway:defaultSchema}".opportunity_revision r WHERE r.id=ANY(ids)
            ORDER BY r.opportunity_id,r.revision_no FOR NO KEY UPDATE;
    ELSE
        PERFORM o.id FROM "${flyway:defaultSchema}".opportunity o WHERE o.id IN (
            SELECT opportunity_id FROM "${flyway:defaultSchema}".opportunity_revision WHERE id=ANY(ids)) ORDER BY o.id FOR SHARE;
        PERFORM r.id FROM "${flyway:defaultSchema}".opportunity_revision r WHERE r.id=ANY(ids)
            ORDER BY r.opportunity_id,r.revision_no FOR SHARE;
    END IF;
END;
$$;

CREATE OR REPLACE FUNCTION sp_invalidate_analyses(
    p_invalidation_id uuid,p_reason text,p_target_type text,p_target_id text,
    p_company_id uuid,p_producer text,p_occurred_at timestamptz,p_data_basis text DEFAULT NULL)
RETURNS integer LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE previous "${flyway:defaultSchema}".analysis_invalidations%ROWTYPE; revs uuid[]; before_ids uuid[]; after_ids uuid[];
        target record; affected integer; profile_cutoff bigint;
BEGIN
    IF p_target_type='COMPANY' AND (p_reason IS DISTINCT FROM 'COMPANY_ABANDONED'
        OR p_company_id IS NULL OR p_target_id IS DISTINCT FROM p_company_id::text
        OR p_data_basis IS DISTINCT FROM 'COMPANY_SHARED' OR p_producer IS DISTINCT FROM 'BE1') THEN
        RAISE EXCEPTION 'Invalid company abandonment scope' USING ERRCODE='23514';
    END IF;
    -- 11-12: 기업 범위 대상은 무효화 ID 잠금보다 기업 행을 먼저 잠근다. BE1 첫 관리자 확정은 기업 행을 잠근 뒤 이 함수를 부르고
    -- 정리 작업은 바로 부르므로, 같은 정리 대기 ID로 두 경로가 겹치면 (기업 → ID)와 (ID → 기업)이 교차해 교착했다.
    -- 공고 대상은 지금 순서(ID → 공고·판 → 기업)를 유지한다.
    IF p_target_type<>'NOTICE' AND p_company_id IS NOT NULL THEN
        PERFORM c.id FROM "${flyway:defaultSchema}".companies c WHERE c.id=p_company_id FOR UPDATE;
    END IF;
    PERFORM "${flyway:defaultSchema}".fn_be3_lock_invalidation_id(p_invalidation_id);
    SELECT * INTO previous FROM "${flyway:defaultSchema}".analysis_invalidations WHERE id=p_invalidation_id;
    IF FOUND THEN
        IF (previous.reason,previous.target_type,previous.target_id,previous.company_id,
            previous.requested_by_module,previous.occurred_at,previous.data_basis) IS DISTINCT FROM
           (p_reason,p_target_type,p_target_id,p_company_id,p_producer,p_occurred_at,p_data_basis) THEN
            RAISE EXCEPTION 'Invalidation ID reused with a different request' USING ERRCODE='23514';
        END IF;
        RETURN previous.invalidated_analysis_count;
    END IF;
    SELECT array_agg(analysis_id ORDER BY analysis_id),array_agg(DISTINCT opportunity_revision_id)
    INTO before_ids,revs FROM "${flyway:defaultSchema}".fn_be3_invalidation_lock_targets(p_target_type,p_target_id,p_company_id);
    -- 11-10(BE1 합의): 공고·판 잠금은 공고 대상 무효화만 잡는다. 회사 범위 대상(COMPANY·COMPANY_DOCUMENT·COMPANY_PROFILE_ITEM·
    -- COMPANY_COLLECTED_ITEM·COMPANY_MEMBER)이 바꾸는 행은 모두 그 기업의 것이고, 같은 기업에 쓰는 최종화·공고 정정 무효화도
    -- 기업 행 FOR UPDATE를 잡아 기업 행 하나로 직렬화된다. BE1 최초 관리자 확정은 기업 행을 먼저 잠근 뒤 이 함수를 부르므로,
    -- 여기서 공고를 잠그면 BE2 공고 정정(공고 FOR UPDATE → 기업)과 교착할 수 있다. 기업 잠금 뒤 대상 재확인은 그대로 둔다.
    IF p_target_type='NOTICE' THEN
        -- Include versions with no pointer yet: block a concurrent first publication too.
        SELECT array_agg(id) INTO revs FROM "${flyway:defaultSchema}".opportunity_revision WHERE opportunity_id=p_target_id::uuid;
        PERFORM "${flyway:defaultSchema}".fn_be3_lock_revision_chain(revs,true);
        SELECT array_agg(analysis_id ORDER BY analysis_id) INTO after_ids
        FROM "${flyway:defaultSchema}".fn_be3_invalidation_lock_targets(p_target_type,p_target_id,p_company_id);
        IF NOT (COALESCE(after_ids,ARRAY[]::uuid[]) <@ COALESCE(before_ids,ARRAY[]::uuid[])) THEN
            RAISE EXCEPTION 'Invalidation targets changed before lower locks; retry' USING ERRCODE='40001';
        END IF;
    END IF;
    PERFORM c.id FROM "${flyway:defaultSchema}".companies c WHERE c.id=p_company_id OR c.id IN (
        SELECT company_id FROM "${flyway:defaultSchema}".fn_be3_invalidation_lock_targets(p_target_type,p_target_id,p_company_id))
        ORDER BY c.id FOR UPDATE;
    FOR target IN SELECT DISTINCT company_id,opportunity_id,data_basis
        FROM "${flyway:defaultSchema}".fn_be3_invalidation_lock_targets(p_target_type,p_target_id,p_company_id)
        ORDER BY company_id,opportunity_id,data_basis LOOP
        PERFORM "${flyway:defaultSchema}".fn_lock_company_opportunity_basis(target.company_id,target.opportunity_id,target.data_basis);
    END LOOP;
    PERFORM cr.id FROM "${flyway:defaultSchema}".current_recommendations cr WHERE cr.analysis_id=ANY(before_ids)
        ORDER BY cr.company_id,cr.opportunity_id,cr.data_basis FOR UPDATE;
    PERFORM a.id FROM "${flyway:defaultSchema}".company_opportunity_analyses a WHERE a.id=ANY(before_ids) ORDER BY a.id FOR UPDATE;
    SELECT array_agg(analysis_id ORDER BY analysis_id) INTO after_ids
    FROM "${flyway:defaultSchema}".fn_be3_invalidation_lock_targets(p_target_type,p_target_id,p_company_id);
    IF NOT (COALESCE(after_ids,ARRAY[]::uuid[]) <@ COALESCE(before_ids,ARRAY[]::uuid[])) THEN
        RAISE EXCEPTION 'Invalidation target set grew during locking; retry entire transaction' USING ERRCODE='40001';
    END IF;
    SELECT array_agg(analysis_id ORDER BY analysis_id) INTO after_ids
    FROM "${flyway:defaultSchema}".fn_be3_invalidation_targets(p_target_type,p_target_id,p_company_id);
    affected:=COALESCE(cardinality(after_ids),0);
    IF p_target_type='COMPANY' THEN
        SELECT COALESCE(max(revision_no),0) INTO profile_cutoff FROM "${flyway:defaultSchema}".company_profile_revisions
            WHERE company_id=p_company_id AND data_basis='COMPANY_SHARED';
    END IF;
    INSERT INTO "${flyway:defaultSchema}".analysis_invalidations
        (id,reason,target_type,target_id,company_id,data_basis,requested_by_module,
         invalidated_analysis_count,occurred_at,processed_at,abandoned_profile_revision_no)
    VALUES(p_invalidation_id,p_reason,p_target_type,p_target_id,p_company_id,p_data_basis,p_producer,
           affected,p_occurred_at,statement_timestamp(),profile_cutoff);
    UPDATE "${flyway:defaultSchema}".company_opportunity_analyses SET current_validity='INVALIDATED',invalidation_id=p_invalidation_id,
        invalidation_reason=p_reason,invalidated_at=statement_timestamp() WHERE id=ANY(after_ids);
    UPDATE "${flyway:defaultSchema}".current_recommendations SET publication_status='BLOCKED',blocked_at=statement_timestamp(),block_reason=p_reason
    WHERE analysis_id=ANY(after_ids);
    IF to_regprocedure('"${flyway:defaultSchema}".sp_be3_llm_purge(uuid,text,uuid,text,text,timestamp with time zone)') IS NOT NULL THEN
        PERFORM "${flyway:defaultSchema}".sp_be3_llm_purge(p_invalidation_id,p_reason,p_company_id,p_target_type,p_target_id,p_occurred_at);
    END IF;
    IF p_target_type='COMPANY' THEN
        -- Claim and cancellation both lock the parent job before touching its items.
        FOR target IN SELECT j.id FROM "${flyway:defaultSchema}".analysis_jobs j WHERE EXISTS (
            SELECT 1 FROM "${flyway:defaultSchema}".analysis_job_items i WHERE i.analysis_job_id=j.id
                AND i.company_id=p_company_id AND i.item_status IN ('QUEUED','PROCESSING'))
            ORDER BY j.id FOR UPDATE LOOP
            UPDATE "${flyway:defaultSchema}".analysis_jobs SET job_status='PROCESSING',
                started_at=COALESCE(started_at,statement_timestamp())
                WHERE id=target.id AND job_status='QUEUED';
            UPDATE "${flyway:defaultSchema}".analysis_job_items SET item_status='CANCELLED',error_code='COMPANY_ABANDONED',
                completed_at=GREATEST(clock_timestamp(),started_at),next_retry_at=NULL,updated_at=clock_timestamp()
                WHERE analysis_job_id=target.id AND company_id=p_company_id
                    AND item_status IN ('QUEUED','PROCESSING');
            -- Refresh counts even before the phase-2 job-count trigger is installed.
            UPDATE "${flyway:defaultSchema}".analysis_jobs j SET completed_notice_count=counts.ended,
                job_status=CASE WHEN counts.ended=counts.total THEN
                    CASE WHEN counts.failed>0 THEN 'FAILED' WHEN counts.total=counts.cancelled THEN 'CANCELLED' ELSE 'SUCCEEDED' END
                    ELSE j.job_status::text END,
                completed_at=CASE WHEN counts.ended=counts.total THEN clock_timestamp() ELSE j.completed_at END,
                error_code=CASE WHEN counts.ended=counts.total AND counts.failed>0 THEN 'ANALYSIS_ITEM_FAILED' ELSE j.error_code END
            FROM (SELECT count(*) AS total,count(*) FILTER (WHERE item_status IN ('SUCCEEDED','FAILED','CANCELLED')) AS ended,
                count(*) FILTER (WHERE item_status='CANCELLED') AS cancelled,count(*) FILTER (WHERE item_status='FAILED') AS failed
                FROM "${flyway:defaultSchema}".analysis_job_items WHERE analysis_job_id=target.id) counts
            WHERE j.id=target.id AND j.job_status='PROCESSING';
        END LOOP;
    END IF;
    IF p_target_type='COMPANY' THEN
        -- 11-10(BE1 217 #2): 정리된 기업의 분석 결과에서 회사·회원 내용을 비운다. 기업 공유·공개 기준 모두, 상태와 관계없이.
        -- 행·ID·상태·유효성·버전·해시는 남긴다. 가드는 이 트랜잭션 표시와 위 무효화 기록이 함께 있을 때만 비우기를 허용한다.
        PERFORM set_config('sai42.be3_abandonment_purge',p_invalidation_id::text,true);
        UPDATE "${flyway:defaultSchema}".eligibility_results r SET reason_text='CONTENT_PURGED',company_value_json=NULL
            FROM "${flyway:defaultSchema}".company_opportunity_analyses a JOIN "${flyway:defaultSchema}".company_profile_revisions p ON p.id=a.company_profile_revision_id
            WHERE r.analysis_id=a.id AND p.company_id=p_company_id AND a.content_purged_at IS NULL;
        UPDATE "${flyway:defaultSchema}".requirement_results r SET reason_text='CONTENT_PURGED',missing_information_json='[]'::jsonb
            FROM "${flyway:defaultSchema}".company_opportunity_analyses a JOIN "${flyway:defaultSchema}".company_profile_revisions p ON p.id=a.company_profile_revision_id
            WHERE r.analysis_id=a.id AND p.company_id=p_company_id AND a.content_purged_at IS NULL;
        UPDATE "${flyway:defaultSchema}".evaluation_preparation_results r SET reason_text='CONTENT_PURGED',missing_information_json='[]'::jsonb
            FROM "${flyway:defaultSchema}".company_opportunity_analyses a JOIN "${flyway:defaultSchema}".company_profile_revisions p ON p.id=a.company_profile_revision_id
            WHERE r.analysis_id=a.id AND p.company_id=p_company_id AND a.content_purged_at IS NULL;
        UPDATE "${flyway:defaultSchema}".analysis_evidence_links r SET reason_text='CONTENT_PURGED',citation_json=NULL
            FROM "${flyway:defaultSchema}".company_opportunity_analyses a JOIN "${flyway:defaultSchema}".company_profile_revisions p ON p.id=a.company_profile_revision_id
            WHERE r.analysis_id=a.id AND p.company_id=p_company_id AND a.content_purged_at IS NULL;
        UPDATE "${flyway:defaultSchema}".analysis_filter_results r SET reason_text='CONTENT_PURGED'
            FROM "${flyway:defaultSchema}".company_opportunity_analyses a JOIN "${flyway:defaultSchema}".company_profile_revisions p ON p.id=a.company_profile_revision_id
            WHERE r.analysis_id=a.id AND p.company_id=p_company_id AND a.content_purged_at IS NULL;
        UPDATE "${flyway:defaultSchema}".company_opportunity_analyses a SET fixed_input_json='{}'::jsonb,model_output_json=NULL,
                result_summary_json=NULL,primary_reason=NULL,recommendation_reason=NULL,content_purged_at=statement_timestamp()
            FROM "${flyway:defaultSchema}".company_profile_revisions p
            WHERE p.id=a.company_profile_revision_id AND p.company_id=p_company_id AND a.content_purged_at IS NULL;
        UPDATE "${flyway:defaultSchema}".recommendation_changes SET diff_json=NULL,change_reason='CONTENT_PURGED'
            WHERE company_id=p_company_id AND (diff_json IS NOT NULL OR change_reason<>'CONTENT_PURGED');
        UPDATE "${flyway:defaultSchema}".analysis_job_dispatches SET request_payload_json=jsonb_build_object('contentPurgedPayloadSha256',
                encode(sha256(convert_to(request_payload_json::text,'UTF8')),'hex'))
            WHERE company_id=p_company_id AND NOT (request_payload_json ? 'contentPurgedPayloadSha256');
        PERFORM set_config('sai42.be3_abandonment_purge','',true);
    END IF;
    RETURN affected;
END;
$$;

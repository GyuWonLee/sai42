-- BE3 11-10(BE1 217 합의): 회사 범위 무효화는 공고·판 잠금을 잡지 않는다.
-- 지금까지 sp_invalidate_analyses는 대상 종류와 관계없이 분석이 가리키는 공고·판을 FOR SHARE로 잠갔다. BE1 최초 관리자 확정
-- (beforeFirstAdmin: 운영자 승인·자동 확인 가입)은 기업 행을 먼저 잠근 뒤 COMPANY·COMPANY_DOCUMENT·COMPANY_PROFILE_ITEM 무효화를
-- 불러 "기업 → 공고" 순서가 되고, BE2 공고 정정(공고 FOR UPDATE → 기업)과 교착(40P01)할 수 있었다.
-- 공고 대상(NOTICE)만 지금처럼 공고·판을 FOR UPDATE로 잠근다. 그 밖의 순서(기업 → 기준 advisory → 현재 추천 → 분석 → 원장)와
-- 기업 잠금 뒤 대상 재확인은 그대로다. 같은 시그니처로 교체하므로 권한(ACL)과 운영 권한 목록은 바뀌지 않는다.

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
                AND i.company_id=p_company_id AND i.data_basis='COMPANY_SHARED' AND i.item_status IN ('QUEUED','PROCESSING'))
            ORDER BY j.id FOR UPDATE LOOP
            UPDATE "${flyway:defaultSchema}".analysis_jobs SET job_status='PROCESSING',
                started_at=COALESCE(started_at,statement_timestamp())
                WHERE id=target.id AND job_status='QUEUED';
            UPDATE "${flyway:defaultSchema}".analysis_job_items SET item_status='CANCELLED',error_code='COMPANY_ABANDONED',
                completed_at=GREATEST(clock_timestamp(),started_at),next_retry_at=NULL,updated_at=clock_timestamp()
                WHERE analysis_job_id=target.id AND company_id=p_company_id AND data_basis='COMPANY_SHARED'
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
    RETURN affected;
END;
$$;

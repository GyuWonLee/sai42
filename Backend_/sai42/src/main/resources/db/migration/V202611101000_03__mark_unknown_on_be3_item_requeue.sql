-- BE3 §1·§2 재시작 복구 보강(11-10): 만료된 송신 중 원장(DISPATCHING·SENT)을 재큐잉 함수가 그 자리에서 MARK_UNKNOWN으로 정리한다.
-- 이전(V202611091300_03)에는 HELD_EXPIRED_CALL로 돌려주고 원장 정리를 복구 실행자에게 맡겼으나, 그 단계가 없어 같은 항목이 계속 보류됐다.
-- 원장 전이는 sp_be3_llm_record_call(MARK_UNKNOWN)을 그대로 부르므로 원장 쪽 검사(만료 점유만, RECOVERY 주체만)가 똑같이 적용된다.
-- 정리 뒤에는 비용 승인 전 UNKNOWN이라 HELD_UNKNOWN_CALL을 돌려준다. 자동 유료 재호출은 여전히 없다.

CREATE OR REPLACE FUNCTION sp_be3_requeue_expired_analysis_item(p_item uuid,p_expected_attempt integer,
    p_max_attempts integer DEFAULT 3,p_backoff_seconds integer DEFAULT 60,p_legacy_grace_seconds integer DEFAULT 300)
RETURNS text LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE job_id uuid; item "${flyway:defaultSchema}".analysis_job_items%ROWTYPE; call record; marked integer:=0;
BEGIN
    IF "${flyway:defaultSchema}".fn_be3_llm_role_allowed('RECOVERY') IS DISTINCT FROM true THEN
        RAISE EXCEPTION 'Analysis item recovery requires the recovery principal' USING ERRCODE='42501'; END IF;
    IF p_item IS NULL OR p_expected_attempt IS NULL OR p_max_attempts NOT BETWEEN 1 AND 10
       OR p_backoff_seconds NOT BETWEEN 0 AND 3600 OR p_legacy_grace_seconds NOT BETWEEN 60 AND 86400 THEN
        RAISE EXCEPTION 'Invalid recovery arguments' USING ERRCODE='22023'; END IF;
    -- 잠금 순서는 점유와 같다: 작업 → 항목
    SELECT analysis_job_id INTO job_id FROM "${flyway:defaultSchema}".analysis_job_items WHERE id=p_item;
    IF NOT FOUND THEN RETURN 'NOT_FOUND'; END IF;
    PERFORM 1 FROM "${flyway:defaultSchema}".analysis_jobs WHERE id=job_id FOR UPDATE;
    SELECT * INTO STRICT item FROM "${flyway:defaultSchema}".analysis_job_items WHERE id=p_item FOR UPDATE;
    IF item.item_status<>'PROCESSING' OR item.attempt_count<>p_expected_attempt THEN RETURN 'STALE'; END IF;
    IF COALESCE(item.lease_expires_at,item.updated_at+make_interval(secs=>p_legacy_grace_seconds))>clock_timestamp() THEN
        RETURN 'LEASE_ACTIVE'; END IF;
    IF EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".analysis_llm_ledger l
               JOIN "${flyway:defaultSchema}".company_opportunity_analyses a ON a.id=l.analysis_id
               WHERE a.analysis_job_item_id=p_item AND l.kind='CALL'
                 AND l.transport_status IN ('CLAIMED','DISPATCHING','SENT') AND l.lease_expires_at>clock_timestamp()) THEN
        RETURN 'HELD_ACTIVE_CALL'; END IF;
    -- 11-10: 만료된 송신 중 원장은 여기서 MARK_UNKNOWN으로 정리한다(원장 명령 그대로, 결과 불명 → 비용 승인 대기)
    FOR call IN SELECT l.request_id,l.attempt_no FROM "${flyway:defaultSchema}".analysis_llm_ledger l
            JOIN "${flyway:defaultSchema}".company_opportunity_analyses a ON a.id=l.analysis_id
            WHERE a.analysis_job_item_id=p_item AND l.kind='CALL' AND l.transport_status IN ('DISPATCHING','SENT')
            ORDER BY l.request_id,l.attempt_no LOOP
        PERFORM "${flyway:defaultSchema}".sp_be3_llm_record_call(call.request_id,call.attempt_no,'MARK_UNKNOWN','{}'::jsonb);
        marked:=marked+1;
    END LOOP;
    IF marked>0 THEN RETURN 'HELD_UNKNOWN_CALL'; END IF;
    IF EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".analysis_llm_ledger l
               JOIN "${flyway:defaultSchema}".company_opportunity_analyses a ON a.id=l.analysis_id
               WHERE a.analysis_job_item_id=p_item AND l.kind='CALL'
                 AND l.transport_status IN ('UNKNOWN','RECEIVED_NOT_STORED') AND l.recovery_approval_json IS NULL) THEN
        RETURN 'HELD_UNKNOWN_CALL'; END IF;
    IF item.attempt_count>=p_max_attempts THEN
        UPDATE "${flyway:defaultSchema}".analysis_job_items SET item_status='FAILED',
            completed_at=GREATEST(clock_timestamp(),started_at),error_code='RECOVERY_EXHAUSTED',
            error_message='Expired claims exceeded the requeue limit',next_retry_at=NULL
          WHERE id=p_item;
        UPDATE "${flyway:defaultSchema}".company_opportunity_analyses SET analysis_status='FAILED',error_code='RECOVERY_EXHAUSTED',
            error_message='Expired claims exceeded the requeue limit',
            completed_at=GREATEST(clock_timestamp(),COALESCE(started_at,clock_timestamp()))
          WHERE analysis_job_item_id=p_item AND analysis_status IN ('PENDING','RUNNING');
        RETURN 'EXHAUSTED';
    END IF;
    -- 101 초안(RUNNING)은 그대로 둔다: 다음 점유가 같은 고정 값으로 이어 쓰고, 원장의 검증 완료 결과를 재사용한다.
    UPDATE "${flyway:defaultSchema}".analysis_job_items SET item_status='QUEUED',
        next_retry_at=clock_timestamp()+make_interval(secs=>p_backoff_seconds)
      WHERE id=p_item;
    RETURN 'REQUEUED';
END;
$$;
REVOKE ALL ON FUNCTION sp_be3_requeue_expired_analysis_item(uuid,integer,integer,integer,integer) FROM PUBLIC;

-- BE3 9.6 후처리 대기 재시도(11-11, AI·인프라 2차 회신 4번 + 가드 수정).
-- 1) analysis_job_items.postprocess_retry_count: 후처리 대기로 다시 대기열에 올린 횟수. 항목 점유 세대(attempt_count)와 분리한다.
--    점유 만료 재큐잉(sp_be3_requeue_expired_analysis_item)은 이 값을 바꾸지 않으므로 "추가 재시도 6회"가 줄지 않는다.
-- 2) sp_be3_postpone_analysis_item: 처리 중인 항목을 닫지 않고 지연 뒤 다시 대기열에 올리는 소유자 함수.
--    항목 가드(fn_be3_item_guard)는 PROCESSING → QUEUED를 표 소유자에게만 허용하므로 앱 역할의 직접 UPDATE는 거절된다.
--    함수는 아래를 모두 확인한 뒤에만 올린다(아니면 아무것도 바꾸지 않고 사유를 돌려준다):
--      - 호출자가 지금 점유 세대·토큰의 주인이고, 기대한 재시도 횟수가 그대로다(STALE)
--      - 그 항목의 분석에 응답을 모두 보관했고 검증 전인 9.6(TASK_MATCH) 원장 호출이 있다(NOT_PENDING). 임의 항목 재큐잉에 쓸 수 없다
--    101 초안(RUNNING)은 그대로 둔다(다음 점유가 같은 고정 값으로 이어 쓰고 원장 보관 결과를 재사용).
-- 3) 앱 런타임 역할 설정기(sp_configure_be3_runtime_role)가 이 함수의 실행 권한을 함께 연다. 본문은 V202611102210_03과 같고 함수 목록만 다르다.
-- 4) 같은 설정기가 fn_be3_is_table_owner 실행 권한도 연다. 항목 가드는 모든 UPDATE에서 이 함수를 참조하는데(식 초기화 때 실행 권한 검사),
--    지금까지 설정기가 열지 않아 앱 런타임 역할은 항목을 점유·연장·종료할 수 없었다(시험이 소유자 계정으로 돌아 드러나지 않음).
--    함수는 "현재 사용자가 그 표의 소유자인가"만 답하는 읽기 전용 판정이라 앱에 열어도 경계가 넓어지지 않는다.
-- 번호: BE3 V202611111900_03 뒤, BE2 !400 V202611112100_02 앞(MR !397 리뷰: 검토 중 backend에 1800_04가 들어와 다시 옮김, !397을 !400보다 먼저 병합).

ALTER TABLE analysis_job_items ADD COLUMN postprocess_retry_count integer NOT NULL DEFAULT 0;
ALTER TABLE analysis_job_items ADD CONSTRAINT ck_aji_postprocess_retry_count CHECK (postprocess_retry_count >= 0);

CREATE FUNCTION sp_be3_postpone_analysis_item(p_item uuid, p_expected_attempt integer, p_claim_token uuid, p_expected_retries integer,
    p_delay_seconds integer, p_code text, p_message text)
RETURNS text LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE job_id uuid; item "${flyway:defaultSchema}".analysis_job_items%ROWTYPE;
BEGIN
    IF p_item IS NULL OR p_expected_attempt IS NULL OR p_expected_retries IS NULL OR p_delay_seconds IS NULL
       OR p_delay_seconds NOT BETWEEN 1 AND 86400 OR COALESCE(btrim(p_code),'')='' THEN
        RAISE EXCEPTION 'Invalid postpone arguments' USING ERRCODE='22023'; END IF;
    SELECT analysis_job_id INTO job_id FROM "${flyway:defaultSchema}".analysis_job_items WHERE id=p_item;
    IF NOT FOUND THEN RETURN 'NOT_FOUND'; END IF;
    -- 잠금 순서는 재큐잉 함수와 같다(작업 → 항목)
    PERFORM 1 FROM "${flyway:defaultSchema}".analysis_jobs WHERE id=job_id FOR UPDATE;
    SELECT * INTO STRICT item FROM "${flyway:defaultSchema}".analysis_job_items WHERE id=p_item FOR UPDATE;
    IF item.item_status<>'PROCESSING' OR item.attempt_count<>p_expected_attempt OR item.claim_token IS DISTINCT FROM p_claim_token
       OR item.postprocess_retry_count<>p_expected_retries THEN RETURN 'STALE'; END IF;
    IF NOT EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".analysis_llm_ledger l
                   JOIN "${flyway:defaultSchema}".company_opportunity_analyses a ON a.id=l.analysis_id
                   WHERE a.analysis_job_item_id=p_item AND a.analysis_status='RUNNING' AND l.kind='CALL' AND l.stage='TASK_MATCH'
                     AND l.transport_status='RECEIVED' AND l.validation_status='NOT_VALIDATED' AND l.response_capture_complete
                     AND l.purged_at IS NULL AND l.access_blocked_at IS NULL) THEN
        RETURN 'NOT_PENDING'; END IF;
    UPDATE "${flyway:defaultSchema}".analysis_job_items SET item_status='QUEUED',
        next_retry_at=clock_timestamp()+make_interval(secs=>p_delay_seconds),
        error_code=p_code,error_message=p_message,postprocess_retry_count=postprocess_retry_count+1
      WHERE id=p_item;
    RETURN 'POSTPONED';
END;
$$;
REVOKE ALL ON FUNCTION sp_be3_postpone_analysis_item(uuid,integer,uuid,integer,integer,text,text) FROM PUBLIC;

-- 4) 만료 점유 재큐잉(sp_be3_requeue_expired_analysis_item)의 한도는 점유 만료 횟수만 센다(MR !397 리뷰 P2).
--    지금까지는 attempt_count(점유 세대)로 셌는데, 후처리 대기 재시도도 다시 점유하며 세대를 올리므로 세대 3 이상에서 워커가 한 번만
--    죽어도 기본 한도 3에 걸려 RECOVERY_EXHAUSTED가 됐다. attempt_count - postprocess_retry_count로 비교한다. 본문은 V202611101000_03과 같고 이 비교만 다르다.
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
    -- MR !397 리뷰 P2: 후처리 대기 재시도로 생긴 점유 세대는 만료 복구 한도에 넣지 않는다(점유 만료 횟수만 센다)
    IF item.attempt_count-item.postprocess_retry_count>=p_max_attempts THEN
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
    EXECUTE format('GRANT SELECT ON %I.v_analysis_identity TO %I','${flyway:defaultSchema}',runtime_role);
    EXECUTE format('GRANT SELECT ON %I.v_current_recommendation_detail TO %I','${flyway:defaultSchema}',runtime_role);
    FOR f IN SELECT p.oid::regprocedure AS signature FROM pg_proc p
        WHERE p.pronamespace='${flyway:defaultSchema}'::regnamespace AND p.proname IN
            ('sp_accept_reanalysis_request','sp_invalidate_analyses','sp_block_recommendations','sp_be3_observe_correction_draft',
             'sp_finalize_analysis','sp_be3_postpone_analysis_item','fn_be3_lock_revision_chain','fn_lock_company_opportunity_basis','fn_quality_policy',
             'fn_be3_normalize_application_context','fn_be3_invalidation_targets','fn_be3_is_table_owner') LOOP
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

-- 비활성 BE3 객체 원칙(DB-01): 기본 권한으로 앱에 열린 실행 권한을 닫는다. 운영 권한 스크립트 목록에도 같은 이름을 둔다.
-- 앱 런타임 역할에는 위 설정기가 개방 단계에서 연다.
DO $$
DECLARE f record;
BEGIN
    FOR f IN SELECT p.oid,p.oid::regprocedure::text AS signature FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
        WHERE n.nspname='${flyway:defaultSchema}' AND p.proname='sp_be3_postpone_analysis_item' LOOP
        EXECUTE format('REVOKE ALL ON FUNCTION %s FROM PUBLIC',f.signature);
        IF EXISTS(SELECT FROM pg_roles WHERE rolname='sai42_app') THEN
            EXECUTE format('REVOKE ALL ON FUNCTION %s FROM sai42_app',f.signature);
            IF has_function_privilege('sai42_app',f.oid,'EXECUTE') THEN
                RAISE EXCEPTION 'Inactive BE3 function executable through role inheritance: %',f.signature USING ERRCODE='42501';
            END IF;
        END IF;
    END LOOP;
END $$;

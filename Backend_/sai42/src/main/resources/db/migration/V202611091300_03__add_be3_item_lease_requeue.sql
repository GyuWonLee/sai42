-- BE3 §2 재시작 복구(2026-11-09 초안 "원장 바이트 상한·재시작 복구 계약" 2.1·2.3): 111 분석 항목 점유 토큰·lease와 만료 재큐잉.
-- 점유 세대는 기존처럼 attempt_count다(재큐잉은 attempt를 유지하고 다음 점유가 올린다). claim_token은 heartbeat와 추가 fencing용이며,
-- 이 마이그레이션 이전 경로(토큰 없는 PROCESSING)는 그대로 허용한다. PROCESSING→QUEUED는 소유자 함수(재큐잉)만 할 수 있다.
-- 유료 호출 불명(UNKNOWN·RECEIVED_NOT_STORED, 승인 전)·송신 중 원장이 있으면 재큐잉하지 않는다(자동 유료 재호출 없음).

ALTER TABLE analysis_job_items
    ADD COLUMN claim_token uuid,
    ADD COLUMN lease_expires_at timestamptz,
    ADD CONSTRAINT ck_aji_claim_lease CHECK (
        (num_nonnulls(claim_token,lease_expires_at) IN (0,2)) AND (item_status='PROCESSING' OR claim_token IS NULL));

CREATE INDEX ix_aji_lease ON analysis_job_items (lease_expires_at) WHERE item_status='PROCESSING';

CREATE OR REPLACE FUNCTION fn_be3_item_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE job "${flyway:defaultSchema}".analysis_jobs%ROWTYPE;
BEGIN
    IF TG_OP='DELETE' THEN RAISE EXCEPTION 'Job items are retained' USING ERRCODE='23514'; END IF;
    SELECT * INTO STRICT job FROM "${flyway:defaultSchema}".analysis_jobs WHERE id=NEW.analysis_job_id FOR UPDATE;
    IF job.data_basis<>NEW.data_basis OR (job.company_id IS NOT NULL AND job.company_id<>NEW.company_id) OR
       NOT EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".opportunity WHERE id=NEW.opportunity_id AND unit_type='APPLICATION_UNIT') THEN
        RAISE EXCEPTION 'Job item company/basis/application unit mismatch' USING ERRCODE='23514';
    END IF;
    IF TG_OP='INSERT' THEN
        IF job.job_status<>'QUEUED' OR NEW.item_status<>'QUEUED' THEN
            RAISE EXCEPTION 'Add QUEUED items only to QUEUED jobs' USING ERRCODE='23514';
        END IF;
    ELSE
        IF (NEW.id,NEW.analysis_job_id,NEW.company_id,NEW.opportunity_id,NEW.data_basis) IS DISTINCT FROM
           (OLD.id,OLD.analysis_job_id,OLD.company_id,OLD.opportunity_id,OLD.data_basis) THEN
            RAISE EXCEPTION 'Job item identity is immutable' USING ERRCODE='23514';
        END IF;
        IF (NEW.request_sequence,NEW.target_notice_version_no,NEW.target_profile_version) IS DISTINCT FROM
           (OLD.request_sequence,OLD.target_notice_version_no,OLD.target_profile_version) THEN
            IF NOT fn_be3_is_table_owner(TG_RELID) OR job.job_status<>'QUEUED' OR
               OLD.item_status<>'QUEUED' OR NEW.item_status<>'QUEUED' OR NEW.request_sequence<=OLD.request_sequence OR
               (OLD.target_notice_version_no IS NOT NULL AND
                (NEW.target_notice_version_no IS NULL OR NEW.target_notice_version_no<OLD.target_notice_version_no)) OR
               (OLD.target_profile_version IS NOT NULL AND
                (NEW.target_profile_version IS NULL OR NEW.target_profile_version<OLD.target_profile_version)) OR
               EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".company_opportunity_analyses WHERE analysis_job_item_id=OLD.id) THEN
                RAISE EXCEPTION 'Only trusted acceptance may advance an unstarted queued snapshot and sequence' USING ERRCODE='23514';
            END IF;
        END IF;
        IF NEW.item_status IS DISTINCT FROM OLD.item_status AND NOT (
            (OLD.item_status='QUEUED' AND NEW.item_status='PROCESSING') OR
            (OLD.item_status='QUEUED' AND NEW.item_status='CANCELLED' AND NEW.error_code='COMPANY_ABANDONED'
                AND NEW.data_basis='COMPANY_SHARED' AND "${flyway:defaultSchema}".fn_be3_is_table_owner(TG_RELID)) OR
            (OLD.item_status='PROCESSING' AND NEW.item_status IN ('SUCCEEDED','FAILED','CANCELLED')) OR
            -- 11-09 재시작 복구: 만료 점유 재큐잉은 소유자 함수(sp_be3_requeue_expired_analysis_item)만, 세대(attempt)는 유지
            (OLD.item_status='PROCESSING' AND NEW.item_status='QUEUED' AND NEW.attempt_count=OLD.attempt_count
                AND "${flyway:defaultSchema}".fn_be3_is_table_owner(TG_RELID))) THEN
            RAISE EXCEPTION 'Invalid item status transition' USING ERRCODE='23514';
        END IF;
        IF NEW.item_status IS DISTINCT FROM OLD.item_status AND job.job_status<>'PROCESSING' THEN
            RAISE EXCEPTION 'Process parent job before its items' USING ERRCODE='23514';
        END IF;
        -- 점유 토큰: PROCESSING 동안 바꿀 수 없고, 만료된 lease는 되살릴 수 없으며(구세대 워커 차단), 줄일 수도 없다.
        IF OLD.item_status='PROCESSING' AND NEW.item_status='PROCESSING' THEN
            IF NEW.claim_token IS DISTINCT FROM OLD.claim_token THEN
                RAISE EXCEPTION 'Item claim token is immutable while processing' USING ERRCODE='23514'; END IF;
            IF NEW.lease_expires_at IS DISTINCT FROM OLD.lease_expires_at AND (OLD.lease_expires_at IS NULL
               OR OLD.lease_expires_at<=clock_timestamp() OR NEW.lease_expires_at<OLD.lease_expires_at) THEN
                RAISE EXCEPTION 'Expired item lease cannot be extended' USING ERRCODE='23514'; END IF;
        END IF;
    END IF;
    IF NEW.item_status<>'PROCESSING' THEN NEW.claim_token:=NULL; NEW.lease_expires_at:=NULL; END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION sp_be3_requeue_expired_analysis_item(p_item uuid,p_expected_attempt integer,
    p_max_attempts integer DEFAULT 3,p_backoff_seconds integer DEFAULT 60,p_legacy_grace_seconds integer DEFAULT 300)
RETURNS text LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE job_id uuid; item "${flyway:defaultSchema}".analysis_job_items%ROWTYPE;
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
    -- 만료된 송신 중 원장은 먼저 MARK_UNKNOWN으로 정리돼야 한다(복구 실행자가 원장 명령으로 처리)
    IF EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".analysis_llm_ledger l
               JOIN "${flyway:defaultSchema}".company_opportunity_analyses a ON a.id=l.analysis_id
               WHERE a.analysis_job_item_id=p_item AND l.kind='CALL' AND l.transport_status IN ('DISPATCHING','SENT')) THEN
        RETURN 'HELD_EXPIRED_CALL'; END IF;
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

-- 복구 실행자 연결 역할에 재큐잉 실행 권한만 준다. 실제 실행은 함수 안에서 원장 설정기의 RECOVERY 주체인지 다시 확인한다.
CREATE FUNCTION sp_configure_be3_item_recovery_role(recovery_role name) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE r record;
BEGIN
    IF session_user<>pg_get_userbyid((SELECT relowner FROM pg_class WHERE oid='"${flyway:defaultSchema}".analysis_job_items'::regclass)) THEN
        RAISE EXCEPTION 'Only the owner configures item recovery' USING ERRCODE='42501'; END IF;
    SELECT * INTO r FROM pg_roles WHERE rolname=recovery_role;
    IF NOT FOUND OR r.rolsuper OR r.rolcreaterole OR r.rolcreatedb OR r.rolbypassrls OR NOT r.rolcanlogin THEN
        RAISE EXCEPTION 'Recovery role must be an unprivileged LOGIN role' USING ERRCODE='42501'; END IF;
    EXECUTE format('GRANT USAGE ON SCHEMA %I TO %I','${flyway:defaultSchema}',recovery_role);
    EXECUTE format('GRANT SELECT(id,analysis_job_id,item_status,attempt_count,lease_expires_at,updated_at) ON "${flyway:defaultSchema}".analysis_job_items TO %I',recovery_role);
    EXECUTE format('GRANT EXECUTE ON FUNCTION "${flyway:defaultSchema}".sp_be3_requeue_expired_analysis_item(uuid,integer,integer,integer,integer) TO %I',recovery_role);
END;
$$;
REVOKE ALL ON FUNCTION sp_configure_be3_item_recovery_role(name) FROM PUBLIC;

-- 비활성 BE3 객체 원칙(DB-01): 기본 권한으로 앱에 열린 실행 권한을 닫는다. 운영 권한 스크립트 목록에도 같은 이름을 둔다.
DO $$
DECLARE f record;
BEGIN
    FOR f IN SELECT p.oid,p.oid::regprocedure::text AS signature FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
        WHERE n.nspname='${flyway:defaultSchema}'
          AND p.proname=ANY(ARRAY['sp_be3_requeue_expired_analysis_item','sp_configure_be3_item_recovery_role']) LOOP
        EXECUTE format('REVOKE ALL ON FUNCTION %s FROM PUBLIC',f.signature);
        IF EXISTS(SELECT FROM pg_roles WHERE rolname='sai42_app') THEN
            EXECUTE format('REVOKE ALL ON FUNCTION %s FROM sai42_app',f.signature);
            IF has_function_privilege('sai42_app',f.oid,'EXECUTE') THEN
                RAISE EXCEPTION 'Inactive BE3 function executable through role inheritance: %',f.signature USING ERRCODE='42501';
            END IF;
        END IF;
    END LOOP;
END $$;

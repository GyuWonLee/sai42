-- Explicit one-use operator recovery after the ordinary three-attempt ceiling.
-- Ordinary retry approval never raises the ceiling. No old runs are edited/excluded.
ALTER TABLE notice_structuring_retry_approval
 ADD COLUMN recovery_attempt_ceiling integer NULL,
 ADD COLUMN recovery_expires_at timestamptz NULL,
 ADD CONSTRAINT ck_nsra_recovery CHECK (
   (recovery_attempt_ceiling IS NULL AND recovery_expires_at IS NULL)
   OR (recovery_attempt_ceiling = 4 AND recovery_expires_at IS NOT NULL));
CREATE UNIQUE INDEX uqx_nsra_one_recovery ON notice_structuring_retry_approval(opportunity_revision_id)
 WHERE recovery_attempt_ceiling IS NOT NULL;

CREATE OR REPLACE FUNCTION fn_be2_guard_structuring_retry_approval() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'retry approval cannot be deleted' USING ERRCODE='23514';
    END IF;
    IF NOT fn_be2_is_table_owner(TG_RELID) THEN
        RAISE EXCEPTION '% 쓰기는 fn_be2_approve_structuring_retry로만 할 수 있습니다', TG_TABLE_NAME USING ERRCODE='42501';
    END IF;
    IF TG_OP = 'UPDATE' AND (
       (NEW.id,NEW.opportunity_revision_id,NEW.approved_by,NEW.reason,NEW.approved_at,
        NEW.recovery_attempt_ceiling,NEW.recovery_expires_at)
       IS DISTINCT FROM
       (OLD.id,OLD.opportunity_revision_id,OLD.approved_by,OLD.reason,OLD.approved_at,
        OLD.recovery_attempt_ceiling,OLD.recovery_expires_at)
       OR OLD.consumed_by_run IS NOT NULL) THEN
        RAISE EXCEPTION 'retry approval is immutable except one-time consumption' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END $$;

-- Owner-only, no PUBLIC/app EXECUTE grant. Caller identifies an active operator;
-- locks match the attempt guard so concurrent requests cannot receive extra slots.
CREATE FUNCTION fn_be2_approve_structuring_recovery(p_revision uuid, p_operator uuid, p_reason text)
RETURNS uuid LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE v_id uuid := gen_random_uuid(); v_count integer; v_error text;
BEGIN
    PERFORM pg_advisory_xact_lock(hashtextextended('be2-structuring-attempt:' || p_revision::text,0));
    IF NOT EXISTS (SELECT 1 FROM users WHERE id=p_operator AND service_role='OPERATOR' AND account_status='ACTIVE') THEN
        RAISE EXCEPTION 'active operator required' USING ERRCODE='42501';
    END IF;
    IF p_reason IS NULL OR length(btrim(p_reason)) < 20 THEN
        RAISE EXCEPTION 'document the fix and bounded execution' USING ERRCODE='22023';
    END IF;
    SELECT count(*) INTO v_count FROM processing_run a WHERE a.opportunity_revision_id=p_revision
      AND a.event_type='PROCESSING' AND a.run_type='NOTICE_STRUCTURING' AND a.document_id IS NULL
      AND fn_be2_structuring_attempt_counted(a.id,a.run_status,a.error_code);
    SELECT error_code INTO v_error FROM processing_run WHERE opportunity_revision_id=p_revision
      AND event_type='PROCESSING' AND run_type='NOTICE_STRUCTURING' AND document_id IS NULL
      ORDER BY attempt_no DESC LIMIT 1;
    IF v_count <> 3 OR coalesce(v_error,'') NOT LIKE 'AREA_NOT_ADOPTED:%'
       OR EXISTS (SELECT 1 FROM processing_run WHERE opportunity_revision_id=p_revision
                  AND run_type='NOTICE_STRUCTURING' AND run_status IN ('QUEUED','PROCESSING'))
       OR EXISTS (SELECT 1 FROM notice_adoption_pointer WHERE opportunity_revision_id=p_revision) THEN
        RAISE EXCEPTION 'recovery requires three counted attempts and an unadopted area failure' USING ERRCODE='23514';
    END IF;
    INSERT INTO notice_structuring_retry_approval(id,opportunity_revision_id,approved_by,reason,approved_at,
                                                 recovery_attempt_ceiling,recovery_expires_at)
    VALUES(v_id,p_revision,p_operator,p_reason,clock_timestamp(),4,clock_timestamp()+interval '2 hours');
    RETURN v_id;
END $$;
REVOKE ALL ON FUNCTION fn_be2_approve_structuring_recovery(uuid,uuid,text) FROM PUBLIC;

CREATE OR REPLACE FUNCTION fn_be2_guard_structuring_attempt() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_attempts integer;
    v_paid     boolean;
    v_approval uuid;
BEGIN
    -- 같은 버전의 시도 시작을 줄 세운다(동시 실행기가 같은 판단으로 함께 통과하지 못하게)
    PERFORM pg_advisory_xact_lock(hashtextextended('be2-structuring-attempt:' || NEW.opportunity_revision_id::text, 0));
    SELECT count(*) INTO v_attempts FROM processing_run a
     WHERE a.opportunity_revision_id = NEW.opportunity_revision_id AND a.event_type = 'PROCESSING'
       AND a.run_type = 'NOTICE_STRUCTURING' AND a.document_id IS NULL
       AND fn_be2_structuring_attempt_counted(a.id, a.run_status, a.error_code);
    SELECT id INTO v_approval FROM notice_structuring_retry_approval
     WHERE opportunity_revision_id = NEW.opportunity_revision_id AND consumed_by_run IS NULL
       AND recovery_attempt_ceiling = 4 AND recovery_expires_at > clock_timestamp() FOR UPDATE;
    IF v_attempts >= 3 AND NOT (v_attempts = 3 AND v_approval IS NOT NULL) THEN
        RAISE EXCEPTION '공고 버전당 구조화 시도는 3회까지입니다(%)', NEW.opportunity_revision_id USING ERRCODE = '23514';
    END IF;
    SELECT EXISTS (SELECT 1 FROM notice_structuring_call c
                   WHERE c.opportunity_revision_id = NEW.opportunity_revision_id AND c.call_kind = 'MODEL'
                     AND fn_be2_structuring_call_paid(c.call_status, c.error_code)) INTO v_paid;
    IF v_paid OR v_approval IS NOT NULL THEN
        -- 새 행의 칸 값이 아니라 운영자 승인 함수가 남긴 쓰지 않은 승인만 인정하고, 이 시도에 묶어 다시 쓰지 못하게 한다
        SELECT id INTO v_approval FROM notice_structuring_retry_approval
         WHERE opportunity_revision_id = NEW.opportunity_revision_id AND consumed_by_run IS NULL
           AND (recovery_expires_at IS NULL OR recovery_expires_at > clock_timestamp()) FOR UPDATE;
        IF v_approval IS NULL THEN
            RAISE EXCEPTION '유료 모델 호출이 나간(또는 나갔는지 모르는) 버전은 운영자 승인 없이 새 구조화 시도를 만들 수 없습니다(%)',
                NEW.opportunity_revision_id USING ERRCODE = '23514';
        END IF;
        UPDATE notice_structuring_retry_approval SET consumed_by_run = NEW.id, consumed_at = clock_timestamp()
         WHERE id = v_approval;
    END IF;
    RETURN NEW;
END $$;

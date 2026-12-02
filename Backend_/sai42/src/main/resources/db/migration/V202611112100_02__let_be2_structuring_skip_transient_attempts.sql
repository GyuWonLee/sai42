-- BE2 191 — 공고 내용과 무관한 일시 장애는 시도 3회 한도에 세지 않고, 보내지 않은 게 확실한 GMS 실패는 운영자 승인을 면제한다
-- (BE3 은찬님 11-11 회신, 질문 3건 중 1·2)
--
-- 1. 시도 한도(공고 버전당 3회)에서 빼는 시도: 유료 MODEL 호출 기록이 하나도 없고, 아래 사유로 FAILED가 된 시도.
--    - AI_POSTPROCESS_UNAVAILABLE:*  AI 후처리(무료)가 다시 불러도 답하지 않음(실행기가 그 바퀴를 멈추고 10분 쉰다)
--    - ATTEMPT_ORPHANED              임대를 얻기 전에 끊긴 시도
--    - UNEXPECTED_ERROR              진행 중 호출 없이 닫힌 예상 못한 예외
--    4xx(AI_POSTPROCESS_ERROR)·후처리 거절·검증 실패는 같은 입력이면 다시 나는 실패라 계속 센다(반복은 10분 멈춤이 막는다).
-- 2. "유료 호출 나감"에서 빼는 MODEL 호출: FAILED이면서 사유가 CONNECTION_FAILED(송신 전 연결 실패 확실) 또는 HTTP_429(거절).
--    159에는 FAILED와 사유를 그대로 남긴다. 응답 시간 초과·연결 끊김(UNKNOWN)은 보냈을 수 있으니 지금처럼 승인을 요구한다.
--    429는 승인만 면제하고 시도 횟수에는 센다. BE1 기업 문서 GMS 예산(!389)이 연결 실패·429를 "과금 안 됨"으로 보는 것과 기준을 맞춘다.
-- 두 판정은 아래 함수 하나씩에 두고, DB 시도 보호·재시도 승인 함수·앱의 대상 조회·보류 조회가 모두 이 함수를 쓴다(기준이 갈리지 않게).

-- 유료 호출이 나간(또는 나갔는지 모르는) MODEL 호출 상태인지
CREATE FUNCTION fn_be2_structuring_call_paid(p_status text, p_error_code text) RETURNS boolean
LANGUAGE sql IMMUTABLE SET search_path = pg_catalog AS $$
    SELECT p_status IN ('SENDING', 'UNKNOWN', 'RESPONDED')
        OR (p_status = 'FAILED' AND coalesce(p_error_code, '') NOT IN ('CONNECTION_FAILED', 'HTTP_429'))
$$;

-- 이 시도를 버전당 시도 한도에 세는지(실행 중인 시도는 센다)
CREATE FUNCTION fn_be2_structuring_attempt_counted(p_run uuid, p_run_status text, p_error_code text) RETURNS boolean
LANGUAGE sql STABLE SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
    SELECT NOT (p_run_status = 'FAILED'
                AND (p_error_code LIKE 'AI_POSTPROCESS_UNAVAILABLE%' OR p_error_code IN ('ATTEMPT_ORPHANED', 'UNEXPECTED_ERROR'))
                AND NOT EXISTS (SELECT 1 FROM notice_structuring_call c WHERE c.processing_run_id = p_run AND c.call_kind = 'MODEL'))
$$;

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
    IF v_attempts >= 3 THEN
        RAISE EXCEPTION '공고 버전당 구조화 시도는 3회까지입니다(%)', NEW.opportunity_revision_id USING ERRCODE = '23514';
    END IF;
    SELECT EXISTS (SELECT 1 FROM notice_structuring_call c
                   WHERE c.opportunity_revision_id = NEW.opportunity_revision_id AND c.call_kind = 'MODEL'
                     AND fn_be2_structuring_call_paid(c.call_status, c.error_code)) INTO v_paid;
    IF v_paid THEN
        -- 새 행의 칸 값이 아니라 운영자 승인 함수가 남긴 쓰지 않은 승인만 인정하고, 이 시도에 묶어 다시 쓰지 못하게 한다
        SELECT id INTO v_approval FROM notice_structuring_retry_approval
         WHERE opportunity_revision_id = NEW.opportunity_revision_id AND consumed_by_run IS NULL FOR UPDATE;
        IF v_approval IS NULL THEN
            RAISE EXCEPTION '유료 모델 호출이 나간(또는 나갔는지 모르는) 버전은 운영자 승인 없이 새 구조화 시도를 만들 수 없습니다(%)',
                NEW.opportunity_revision_id USING ERRCODE = '23514';
        END IF;
        UPDATE notice_structuring_retry_approval SET consumed_by_run = NEW.id, consumed_at = clock_timestamp()
         WHERE id = v_approval;
    END IF;
    RETURN NEW;
END $$;

CREATE OR REPLACE FUNCTION fn_be2_approve_structuring_retry(p_revision uuid, p_operator uuid, p_reason text) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_id uuid := gen_random_uuid();
BEGIN
    IF NOT EXISTS (SELECT 1 FROM users WHERE id = p_operator AND service_role = 'OPERATOR' AND account_status = 'ACTIVE') THEN
        RAISE EXCEPTION '활성 운영자만 구조화 재시도를 승인할 수 있습니다' USING ERRCODE = '42501';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM notice_structuring_call
                   WHERE opportunity_revision_id = p_revision AND call_kind = 'MODEL'
                     AND fn_be2_structuring_call_paid(call_status, error_code)) THEN
        RAISE EXCEPTION '유료 호출이 나간 적 없는 버전은 승인이 필요 없습니다' USING ERRCODE = '22023';
    END IF;
    INSERT INTO notice_structuring_retry_approval (id, opportunity_revision_id, approved_by, reason, approved_at)
    VALUES (v_id, p_revision, p_operator, p_reason, clock_timestamp());
    RETURN v_id;
END $$;
-- 승인 함수는 V202611111600_02대로 소유자 전용(CREATE OR REPLACE는 권한을 바꾸지 않는다)

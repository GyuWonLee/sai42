-- BE2 191 — 구조화 호출 기록(ERD 159 notice_structuring_call) + 구조화 시도 시작 보호
--
-- 설계: BE2_191_구조화호출기록_테이블설계 2판(11-10), BE3 은찬님 11-10 회신(확인 3건), AI 건우님 v2 계약(SHA 3종).
-- - 시도는 기존 015 processing_run의 PROCESSING·NOTICE_STRUCTURING 행. 이 표는 시도 안에서 밖으로 나간 호출 하나하나(AI 후처리·GMS 모델)의 기록이다.
-- - 쓰기는 아래 SECURITY DEFINER 함수로만 한다. 보호 트리거가 "현재 사용자가 표 소유자인가"로 직접 쓰기를 막으므로, 배포 공통 GRANT가
--   앱 역할에 DML을 다시 열어도 직접 쓰기는 실패한다(기록용 BE2 역할이 준비되기 전 기간 포함). 행 삭제는 금지.
-- - 상태: PREPARED(요청 확정·커밋) → SENDING(송신 직전 커밋) → RESPONDED·FAILED·UNKNOWN. 보내기 전에 닫으면 NOT_SENT.
--   SENDING에 멈춘 행(프로세스 종료 등)은 회수 함수가 UNKNOWN으로 닫고 자동 재송신하지 않는다.
-- - SHA는 셋을 따로 둔다: ai_request_sha256(AI canonical), ai_wire_request_sha256(AI wire), request_sha256(BE가 실제 보낸 바이트).
--   MODEL은 실제 송신 바이트 SHA가 AI wire SHA와 같아야 준비할 수 있다. 수신 바이트 SHA(response_sha256)도 남긴다.
-- - 상한(은찬님 11-10): 요청 바이트는 호출마다 request_max_bytes(MODEL 최대 1 MiB, 넘으면 보내지 않음), 응답은 response_max_bytes
--   (기본 16 MiB)까지만 보관하고 실제 받은 바이트 수(response_bytes_observed)·전부 받았는지(response_complete)를 남긴다. 잘린 응답은 RESPONDED가 될 수 없다.
--   시도당 MODEL 4행, 공고 버전당 시도 3회(UNKNOWN·NOT_SENT 시도 포함, 요청 해시가 아니라 버전 단위로 셈).
-- - 새 시도 자동 시작 조건(은찬님 11-10 1번): 그 버전의 이전 시도에서 MODEL이 한 번이라도 SENDING·UNKNOWN·RESPONDED·FAILED가 됐으면
--   (유료 호출이 나갔거나 나갔는지 모름) 운영자 승인 없이 새 시도를 만들 수 없다. 승인은 함수 전용 표 notice_structuring_retry_approval에만
--   있고, 승인 함수가 DB에서 활성 운영자(users.service_role OPERATOR)인지 확인한다. 새 시도 행의 칸 값(actor·reason)으로는 통과하지 못한다
--   (은찬님 !368 리뷰 P1). 승인 한 건은 새 시도 하나에만 쓰인다. DB 트리거가 막아 동시 실행기 둘이 같은 판단을 해도 통과하지 못한다.
-- - 번호: BE1 !371 V202611110900_01 뒤(11-11 은솔님 요청, 2330_02 → 2335_02 → 0910_02). AI !350은 이 번호 뒤로 옮긴다.

CREATE DOMAIN d_notice_structuring_call_kind AS text
    CHECK (VALUE IN ('AI_POSTPROCESS', 'MODEL'));
CREATE DOMAIN d_notice_structuring_call_status AS text
    CHECK (VALUE IN ('PREPARED', 'NOT_SENT', 'SENDING', 'RESPONDED', 'FAILED', 'UNKNOWN'));

CREATE TABLE notice_structuring_call (
    id                      uuid                             NOT NULL,
    created_at              timestamptz                      NOT NULL DEFAULT CURRENT_TIMESTAMP,
    opportunity_revision_id uuid                             NOT NULL,
    processing_run_id       uuid                             NOT NULL,
    call_seq                integer                          NOT NULL CHECK (call_seq > 0),
    call_kind               d_notice_structuring_call_kind   NOT NULL,
    stage_name              text                             NULL CHECK (stage_name IS NULL OR btrim(stage_name) <> ''),
    call_status             d_notice_structuring_call_status NOT NULL,
    ai_request_sha256       text                             NULL CHECK (ai_request_sha256 ~ '^[0-9a-f]{64}$'),
    ai_wire_request_sha256  text                             NULL CHECK (ai_wire_request_sha256 ~ '^[0-9a-f]{64}$'),
    request_sha256          text                             NOT NULL CHECK (request_sha256 ~ '^[0-9a-f]{64}$'),
    request_body            bytea                            NULL,
    request_max_bytes       integer                          NOT NULL CHECK (request_max_bytes > 0),
    response_max_bytes      integer                          NOT NULL CHECK (response_max_bytes > 0),
    response_body           bytea                            NULL,
    response_sha256         text                             NULL CHECK (response_sha256 ~ '^[0-9a-f]{64}$'),
    response_bytes_observed bigint                           NULL CHECK (response_bytes_observed >= 0),
    response_complete       boolean                          NULL,
    response_phase          text                             NULL,
    http_status             integer                          NULL CHECK (http_status BETWEEN 100 AND 599),
    error_code              text                             NULL CHECK (error_code IS NULL OR btrim(error_code) <> ''),
    retryable               boolean                          NULL,
    provider_request_id     text                             NULL,
    model_name              text                             NULL,
    input_tokens            integer                          NULL CHECK (input_tokens >= 0),
    output_tokens           integer                          NULL CHECK (output_tokens >= 0),
    prepared_at             timestamptz                      NOT NULL,
    sent_at                 timestamptz                      NULL,
    responded_at            timestamptz                      NULL,
    body_purged_at          timestamptz                      NULL,
    CONSTRAINT pk_notice_structuring_call PRIMARY KEY (id),
    CONSTRAINT uq_notice_structuring_call_seq UNIQUE (processing_run_id, call_seq),
    CONSTRAINT fk_notice_structuring_call_run FOREIGN KEY (processing_run_id, opportunity_revision_id)
        REFERENCES processing_run (id, opportunity_revision_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT ck_notice_structuring_call_model_stage CHECK ((call_kind = 'MODEL') = (stage_name IS NOT NULL)),
    -- MODEL은 AI SHA 둘과 송신 바이트가 필수(정리 뒤에는 바이트만 비움). 실제 송신 SHA = AI wire SHA
    CONSTRAINT ck_notice_structuring_call_model_sha CHECK (call_kind <> 'MODEL'
        OR (ai_request_sha256 IS NOT NULL AND ai_wire_request_sha256 IS NOT NULL AND request_sha256 = ai_wire_request_sha256
            AND (request_body IS NOT NULL OR body_purged_at IS NOT NULL))),
    CONSTRAINT ck_notice_structuring_call_model_request_cap CHECK (call_kind <> 'MODEL' OR request_max_bytes <= 1048576),
    CONSTRAINT ck_notice_structuring_call_request_size CHECK (request_body IS NULL OR octet_length(request_body) <= request_max_bytes),
    CONSTRAINT ck_notice_structuring_call_response_size CHECK (response_body IS NULL
        OR octet_length(response_body) <= response_max_bytes),
    CONSTRAINT ck_notice_structuring_call_sent CHECK ((call_status IN ('PREPARED', 'NOT_SENT')) = (sent_at IS NULL)),
    CONSTRAINT ck_notice_structuring_call_closed CHECK ((call_status IN ('PREPARED', 'SENDING')) = (responded_at IS NULL)),
    CONSTRAINT ck_notice_structuring_call_responded CHECK (call_status <> 'RESPONDED'
        OR (response_sha256 IS NOT NULL AND response_complete IS TRUE AND response_bytes_observed IS NOT NULL
            AND (response_body IS NOT NULL OR body_purged_at IS NOT NULL))),
    -- 보관 본문은 받은 바이트보다 길 수 없고, RESPONDED(전부 받음)는 본문 파기 전까지 받은 바이트 수와 보관 길이가 같아야 한다(은찬님 !368 P2)
    CONSTRAINT ck_notice_structuring_call_observed CHECK (response_body IS NULL OR response_bytes_observed IS NULL
        OR octet_length(response_body) <= response_bytes_observed),
    CONSTRAINT ck_notice_structuring_call_responded_length CHECK (call_status <> 'RESPONDED' OR body_purged_at IS NOT NULL
        OR octet_length(response_body) = response_bytes_observed),
    -- 다 받았다고(complete true) 하면 상태와 관계없이 관측량 = 보관 본문 길이 ≤ 응답 상한(건우님 !368 보완: 1바이트 본문 + 관측 16 MiB+1 차단).
    -- 관측량 상한은 본문 파기 뒤에도 유지된다.
    CONSTRAINT ck_notice_structuring_call_complete CHECK (response_complete IS NOT TRUE
        OR (response_bytes_observed IS NOT NULL AND response_bytes_observed <= response_max_bytes
            AND (body_purged_at IS NOT NULL
                 OR (response_body IS NOT NULL AND octet_length(response_body) = response_bytes_observed))))
);

-- 같은 시도·같은 단계의 MODEL은 한 번만(다시 보내려면 새 시도)
CREATE UNIQUE INDEX uqx_notice_structuring_call_stage
    ON notice_structuring_call (processing_run_id, stage_name) WHERE call_kind = 'MODEL';
CREATE INDEX ix_notice_structuring_call_revision ON notice_structuring_call (opportunity_revision_id);
CREATE INDEX ix_notice_structuring_call_purge ON notice_structuring_call (responded_at)
    WHERE body_purged_at IS NULL AND (request_body IS NOT NULL OR response_body IS NOT NULL);

-- ---------------------------------------------------------------- 보호 트리거: 쓰기는 소유자(= 아래 함수)만, 삭제 금지
CREATE FUNCTION fn_be2_guard_structuring_call() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_run record;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION '% 행은 지울 수 없습니다', TG_TABLE_NAME USING ERRCODE = '23514';
    END IF;
    IF NOT fn_be2_is_table_owner(TG_RELID) THEN
        RAISE EXCEPTION '% 쓰기는 fn_be2_*_structuring_call 함수로만 할 수 있습니다', TG_TABLE_NAME USING ERRCODE = '42501';
    END IF;
    IF TG_OP = 'INSERT' THEN
        SELECT event_type, run_type, document_id INTO v_run FROM processing_run WHERE id = NEW.processing_run_id;
        IF NOT FOUND OR v_run.event_type <> 'PROCESSING' OR v_run.run_type IS DISTINCT FROM 'NOTICE_STRUCTURING'
           OR v_run.document_id IS NOT NULL THEN
            RAISE EXCEPTION '구조화 호출은 NOTICE_STRUCTURING 시도에만 기록합니다' USING ERRCODE = '23514';
        END IF;
    ELSIF (NEW.id, NEW.opportunity_revision_id, NEW.processing_run_id, NEW.call_seq, NEW.call_kind, NEW.stage_name,
           NEW.ai_request_sha256, NEW.ai_wire_request_sha256, NEW.request_sha256, NEW.request_max_bytes,
           NEW.response_max_bytes, NEW.prepared_at)
          IS DISTINCT FROM
          (OLD.id, OLD.opportunity_revision_id, OLD.processing_run_id, OLD.call_seq, OLD.call_kind, OLD.stage_name,
           OLD.ai_request_sha256, OLD.ai_wire_request_sha256, OLD.request_sha256, OLD.request_max_bytes,
           OLD.response_max_bytes, OLD.prepared_at) THEN
        RAISE EXCEPTION '구조화 호출의 식별·요청 칸은 바꿀 수 없습니다' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER tg_be2_guard_structuring_call BEFORE INSERT OR UPDATE OR DELETE ON notice_structuring_call
    FOR EACH ROW EXECUTE FUNCTION fn_be2_guard_structuring_call();

-- ---------------------------------------------------------------- 유료 호출 뒤 재시도 승인(함수 전용)
CREATE TABLE notice_structuring_retry_approval (
    id                      uuid        NOT NULL,
    created_at              timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    opportunity_revision_id uuid        NOT NULL,
    approved_by             uuid        NOT NULL,
    reason                  text        NOT NULL CHECK (btrim(reason) <> ''),
    approved_at             timestamptz NOT NULL,
    consumed_by_run         uuid        NULL,
    consumed_at             timestamptz NULL,
    CONSTRAINT pk_notice_structuring_retry_approval PRIMARY KEY (id),
    CONSTRAINT fk_nsra_revision FOREIGN KEY (opportunity_revision_id)
        REFERENCES opportunity_revision (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_nsra_operator FOREIGN KEY (approved_by) REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    -- 시도 행은 같은 문장 안에서 생기므로 FK는 커밋 때 검사한다
    CONSTRAINT fk_nsra_run FOREIGN KEY (consumed_by_run) REFERENCES processing_run (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT DEFERRABLE INITIALLY DEFERRED,
    CONSTRAINT ck_nsra_consumed CHECK ((consumed_by_run IS NULL) = (consumed_at IS NULL))
);
-- 버전마다 쓰지 않은 승인은 하나만
CREATE UNIQUE INDEX uqx_nsra_open ON notice_structuring_retry_approval (opportunity_revision_id) WHERE consumed_by_run IS NULL;

CREATE FUNCTION fn_be2_guard_structuring_retry_approval() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION '% 행은 지울 수 없습니다', TG_TABLE_NAME USING ERRCODE = '23514';
    END IF;
    IF NOT fn_be2_is_table_owner(TG_RELID) THEN
        RAISE EXCEPTION '% 쓰기는 fn_be2_approve_structuring_retry로만 할 수 있습니다', TG_TABLE_NAME USING ERRCODE = '42501';
    END IF;
    IF TG_OP = 'UPDATE' AND ((NEW.id, NEW.opportunity_revision_id, NEW.approved_by, NEW.reason, NEW.approved_at)
        IS DISTINCT FROM (OLD.id, OLD.opportunity_revision_id, OLD.approved_by, OLD.reason, OLD.approved_at)
        OR OLD.consumed_by_run IS NOT NULL) THEN
        RAISE EXCEPTION '재시도 승인은 한 번 쓰는 것 말고는 바꿀 수 없습니다' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER tg_be2_guard_structuring_retry_approval BEFORE INSERT OR UPDATE OR DELETE ON notice_structuring_retry_approval
    FOR EACH ROW EXECUTE FUNCTION fn_be2_guard_structuring_retry_approval();

-- 운영자 승인: DB에서 활성 운영자인지, 유료 호출이 나간 버전인지 확인하고 승인 한 건을 남긴다.
CREATE FUNCTION fn_be2_approve_structuring_retry(p_revision uuid, p_operator uuid, p_reason text) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_id uuid := gen_random_uuid();
BEGIN
    IF NOT EXISTS (SELECT 1 FROM users WHERE id = p_operator AND service_role = 'OPERATOR' AND account_status = 'ACTIVE') THEN
        RAISE EXCEPTION '활성 운영자만 구조화 재시도를 승인할 수 있습니다' USING ERRCODE = '42501';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM notice_structuring_call
                   WHERE opportunity_revision_id = p_revision AND call_kind = 'MODEL'
                     AND call_status IN ('SENDING', 'UNKNOWN', 'RESPONDED', 'FAILED')) THEN
        RAISE EXCEPTION '유료 호출이 나간 적 없는 버전은 승인이 필요 없습니다' USING ERRCODE = '22023';
    END IF;
    INSERT INTO notice_structuring_retry_approval (id, opportunity_revision_id, approved_by, reason, approved_at)
    VALUES (v_id, p_revision, p_operator, p_reason, clock_timestamp());
    RETURN v_id;
END $$;

-- ---------------------------------------------------------------- 구조화 시도 시작 보호(015 INSERT)
-- SECURITY DEFINER: 승인 표(함수 전용)를 소비하려면 소유자 권한이 필요하다
CREATE FUNCTION fn_be2_guard_structuring_attempt() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_attempts integer;
    v_paid     boolean;
    v_approval uuid;
BEGIN
    -- 같은 버전의 시도 시작을 줄 세운다(동시 실행기가 같은 판단으로 함께 통과하지 못하게)
    PERFORM pg_advisory_xact_lock(hashtextextended('be2-structuring-attempt:' || NEW.opportunity_revision_id::text, 0));
    SELECT count(*) INTO v_attempts FROM processing_run
     WHERE opportunity_revision_id = NEW.opportunity_revision_id AND event_type = 'PROCESSING'
       AND run_type = 'NOTICE_STRUCTURING' AND document_id IS NULL;
    IF v_attempts >= 3 THEN
        RAISE EXCEPTION '공고 버전당 구조화 시도는 3회까지입니다(%)', NEW.opportunity_revision_id USING ERRCODE = '23514';
    END IF;
    SELECT EXISTS (SELECT 1 FROM notice_structuring_call c
                   WHERE c.opportunity_revision_id = NEW.opportunity_revision_id AND c.call_kind = 'MODEL'
                     AND c.call_status IN ('SENDING', 'UNKNOWN', 'RESPONDED', 'FAILED')) INTO v_paid;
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
CREATE TRIGGER tg_be2_guard_structuring_attempt BEFORE INSERT ON processing_run
    FOR EACH ROW WHEN (NEW.event_type = 'PROCESSING' AND NEW.run_type = 'NOTICE_STRUCTURING' AND NEW.document_id IS NULL)
    EXECUTE FUNCTION fn_be2_guard_structuring_attempt();

-- ---------------------------------------------------------------- 쓰기 함수(SECURITY DEFINER)

-- 시도가 PROCESSING이고 임대가 유효한지(늦게 온 작업자 차단). 시도 행을 잠근다.
CREATE FUNCTION fn_be2_lock_structuring_run(p_run uuid, p_lease uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_run record;
BEGIN
    SELECT id, opportunity_revision_id, event_type, run_type, run_status, document_id, lease_token, lease_expires_at
      INTO v_run FROM processing_run WHERE id = p_run FOR UPDATE;
    IF NOT FOUND OR v_run.event_type <> 'PROCESSING' OR v_run.run_type IS DISTINCT FROM 'NOTICE_STRUCTURING'
       OR v_run.document_id IS NOT NULL THEN
        RAISE EXCEPTION '구조화 시도가 아닙니다: %', p_run USING ERRCODE = '23503';
    END IF;
    IF v_run.run_status IS DISTINCT FROM 'PROCESSING' THEN
        RAISE EXCEPTION '구조화 시도 %가 PROCESSING이 아닙니다(%)', p_run, v_run.run_status USING ERRCODE = '55000';
    END IF;
    IF p_lease IS NULL OR v_run.lease_token IS DISTINCT FROM p_lease OR v_run.lease_expires_at <= clock_timestamp() THEN
        RAISE EXCEPTION '구조화 시도 %의 임대가 다르거나 만료됐습니다', p_run USING ERRCODE = '55000';
    END IF;
    RETURN v_run.opportunity_revision_id;
END $$;

-- 보낼 요청을 확정(PREPARED). MODEL: p_request_body = 실제로 보낼 바이트, 그 SHA가 AI wire SHA와 같아야 한다.
-- AI_POSTPROCESS: 본문은 보관하지 않고(S1·P에서 다시 만듦) 보낸 바이트 SHA만 p_request_sha256으로 받는다.
CREATE FUNCTION fn_be2_prepare_structuring_call(p_run uuid, p_lease uuid, p_kind text, p_stage text,
                                                p_ai_request_sha256 text, p_ai_wire_request_sha256 text,
                                                p_request_body bytea, p_request_sha256 text,
                                                p_request_max_bytes integer, p_response_max_bytes integer) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_rev     uuid := fn_be2_lock_structuring_run(p_run, p_lease);
    v_id      uuid := gen_random_uuid();
    v_seq     integer;
    v_sha     text;
    v_models  integer;
BEGIN
    IF p_kind = 'MODEL' THEN
        IF p_request_body IS NULL OR p_stage IS NULL THEN
            RAISE EXCEPTION 'MODEL 호출은 단계와 송신 바이트가 필요합니다' USING ERRCODE = '22023';
        END IF;
        v_sha := encode(sha256(p_request_body), 'hex');
        IF v_sha IS DISTINCT FROM p_ai_wire_request_sha256 THEN
            RAISE EXCEPTION '송신 바이트 SHA가 AI wireRequestSha256과 다릅니다' USING ERRCODE = '22023';
        END IF;
        SELECT count(*) INTO v_models FROM notice_structuring_call WHERE processing_run_id = p_run AND call_kind = 'MODEL';
        IF v_models >= 4 THEN
            RAISE EXCEPTION '시도당 MODEL 호출은 4회까지입니다' USING ERRCODE = '23514';
        END IF;
        -- 앞 단계 MODEL이 모두 응답을 받았을 때만 다음 단계를 준비한다
        IF EXISTS (SELECT 1 FROM notice_structuring_call
                   WHERE processing_run_id = p_run AND call_kind = 'MODEL' AND call_status <> 'RESPONDED') THEN
            RAISE EXCEPTION '앞 단계 MODEL 호출이 응답을 받지 못해 다음 단계를 준비할 수 없습니다' USING ERRCODE = '55000';
        END IF;
    ELSIF p_kind = 'AI_POSTPROCESS' THEN
        IF p_stage IS NOT NULL OR p_request_body IS NOT NULL OR p_ai_request_sha256 IS NOT NULL
           OR p_ai_wire_request_sha256 IS NOT NULL THEN
            RAISE EXCEPTION 'AI 후처리 호출에는 단계·본문·AI SHA를 두지 않습니다' USING ERRCODE = '22023';
        END IF;
        v_sha := p_request_sha256;
    ELSE
        RAISE EXCEPTION '알 수 없는 호출 종류: %', p_kind USING ERRCODE = '22023';
    END IF;
    SELECT coalesce(max(call_seq), 0) + 1 INTO v_seq FROM notice_structuring_call WHERE processing_run_id = p_run;
    INSERT INTO notice_structuring_call (id, opportunity_revision_id, processing_run_id, call_seq, call_kind, stage_name,
                                         call_status, ai_request_sha256, ai_wire_request_sha256, request_sha256,
                                         request_body, request_max_bytes, response_max_bytes, prepared_at)
    VALUES (v_id, v_rev, p_run, v_seq, p_kind, p_stage, 'PREPARED', p_ai_request_sha256, p_ai_wire_request_sha256, v_sha,
            p_request_body, p_request_max_bytes, p_response_max_bytes, clock_timestamp());
    RETURN v_id;
END $$;

-- PREPARED → SENDING(커밋한 뒤에 HTTP를 보낸다)
CREATE FUNCTION fn_be2_mark_structuring_call_sending(p_call uuid, p_lease uuid) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_run uuid;
BEGIN
    SELECT processing_run_id INTO v_run FROM notice_structuring_call WHERE id = p_call;
    PERFORM fn_be2_lock_structuring_run(v_run, p_lease);
    UPDATE notice_structuring_call SET call_status = 'SENDING', sent_at = clock_timestamp()
     WHERE id = p_call AND call_status = 'PREPARED';
    IF NOT FOUND THEN
        RAISE EXCEPTION '구조화 호출 %가 PREPARED가 아닙니다', p_call USING ERRCODE = '55000';
    END IF;
END $$;

-- PREPARED → NOT_SENT(보내기 전 검사 실패·시도 취소). 보내지 않았음이 확실한 경우에만.
CREATE FUNCTION fn_be2_close_structuring_call_not_sent(p_call uuid, p_lease uuid, p_error_code text) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_run uuid;
BEGIN
    SELECT processing_run_id INTO v_run FROM notice_structuring_call WHERE id = p_call;
    PERFORM fn_be2_lock_structuring_run(v_run, p_lease);
    UPDATE notice_structuring_call SET call_status = 'NOT_SENT', error_code = p_error_code, responded_at = clock_timestamp()
     WHERE id = p_call AND call_status = 'PREPARED';
    IF NOT FOUND THEN
        RAISE EXCEPTION '구조화 호출 %가 PREPARED가 아닙니다', p_call USING ERRCODE = '55000';
    END IF;
END $$;

-- SENDING → RESPONDED·FAILED·UNKNOWN. 응답 바이트는 response_max_bytes까지만 받아 넘긴다(넘으면 잘린 바이트 + complete false).
CREATE FUNCTION fn_be2_record_structuring_call_result(p_call uuid, p_lease uuid, p_status text, p_http_status integer,
                                                      p_response_body bytea, p_response_bytes_observed bigint,
                                                      p_response_complete boolean, p_response_phase text,
                                                      p_error_code text, p_retryable boolean,
                                                      p_provider_request_id text, p_model_name text,
                                                      p_input_tokens integer, p_output_tokens integer) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_run uuid;
BEGIN
    IF p_status NOT IN ('RESPONDED', 'FAILED', 'UNKNOWN') THEN
        RAISE EXCEPTION '결과 상태가 아닙니다: %', p_status USING ERRCODE = '22023';
    END IF;
    SELECT processing_run_id INTO v_run FROM notice_structuring_call WHERE id = p_call;
    PERFORM fn_be2_lock_structuring_run(v_run, p_lease);
    UPDATE notice_structuring_call
       SET call_status = p_status, http_status = p_http_status, response_body = p_response_body,
           response_sha256 = CASE WHEN p_response_body IS NULL THEN NULL ELSE encode(sha256(p_response_body), 'hex') END,
           response_bytes_observed = p_response_bytes_observed, response_complete = p_response_complete,
           response_phase = p_response_phase, error_code = p_error_code, retryable = p_retryable,
           provider_request_id = p_provider_request_id, model_name = p_model_name, input_tokens = p_input_tokens,
           output_tokens = p_output_tokens, responded_at = clock_timestamp()
     WHERE id = p_call AND call_status = 'SENDING';
    IF NOT FOUND THEN
        RAISE EXCEPTION '구조화 호출 %가 SENDING이 아닙니다', p_call USING ERRCODE = '55000';
    END IF;
END $$;

-- 임대가 만료된 시도 회수: SENDING → UNKNOWN(자동 재송신 없음), PREPARED → NOT_SENT, 시도는 FAILED로 끝낸다.
CREATE FUNCTION fn_be2_reclaim_structuring_attempt(p_run uuid) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_run record;
BEGIN
    SELECT id, event_type, run_type, run_status, document_id, lease_expires_at
      INTO v_run FROM processing_run WHERE id = p_run FOR UPDATE;
    IF NOT FOUND OR v_run.event_type <> 'PROCESSING' OR v_run.run_type IS DISTINCT FROM 'NOTICE_STRUCTURING'
       OR v_run.document_id IS NOT NULL OR v_run.run_status IS DISTINCT FROM 'PROCESSING'
       OR (v_run.lease_expires_at IS NOT NULL AND v_run.lease_expires_at > clock_timestamp()) THEN
        RETURN false;
    END IF;
    UPDATE notice_structuring_call SET call_status = 'UNKNOWN', error_code = 'LEASE_EXPIRED_WHILE_SENDING',
                                       responded_at = clock_timestamp()
     WHERE processing_run_id = p_run AND call_status = 'SENDING';
    UPDATE notice_structuring_call SET call_status = 'NOT_SENT', error_code = 'LEASE_EXPIRED_BEFORE_SEND',
                                       responded_at = clock_timestamp()
     WHERE processing_run_id = p_run AND call_status = 'PREPARED';
    UPDATE processing_run SET run_status = 'FAILED', completed_at = clock_timestamp(), error_code = 'LEASE_EXPIRED',
                              lease_token = NULL, lease_expires_at = NULL
     WHERE id = p_run;
    RETURN true;
END $$;

-- 본문 정리(보관 30일, 은찬님 확정): 시도가 끝났고 끝난 지 p_before 이전이며, 그 시도의 R이 없거나 봉인·버림인 호출만.
-- SHA·상태·사용량은 남긴다.
CREATE FUNCTION fn_be2_purge_structuring_call_bodies(p_before timestamptz) RETURNS integer
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_count integer;
BEGIN
    UPDATE notice_structuring_call c SET request_body = NULL, response_body = NULL, body_purged_at = clock_timestamp()
      FROM processing_run r
     WHERE r.id = c.processing_run_id AND c.body_purged_at IS NULL
       AND (c.request_body IS NOT NULL OR c.response_body IS NOT NULL)
       AND c.call_status NOT IN ('PREPARED', 'SENDING')
       AND r.run_status IN ('SUCCEEDED', 'FAILED', 'CANCELLED') AND r.completed_at < p_before
       AND NOT EXISTS (SELECT 1 FROM notice_result_set s WHERE s.processing_run_id = r.id AND s.set_status = 'OPEN');
    GET DIAGNOSTICS v_count = ROW_COUNT;
    RETURN v_count;
END $$;

-- 앱 역할 권한 정리: 표는 SELECT만, 쓰기는 함수 EXECUTE만. 소유 역할에는 쓰지 않는다.
CREATE FUNCTION fn_be2_restrict_structuring_call_privileges(p_role name) RETURNS void
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
BEGIN
    IF p_role = pg_get_userbyid((SELECT relowner FROM pg_class WHERE oid = 'notice_structuring_call'::regclass)) THEN
        RAISE EXCEPTION '소유 역할에는 적용하지 않습니다: %', p_role;
    END IF;
    EXECUTE format('REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON notice_structuring_call FROM %I', p_role);
    EXECUTE format('GRANT SELECT ON notice_structuring_call TO %I', p_role);
    EXECUTE format('REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON notice_structuring_retry_approval FROM %I', p_role);
    EXECUTE format('GRANT SELECT ON notice_structuring_retry_approval TO %I', p_role);
    EXECUTE format('GRANT EXECUTE ON FUNCTION fn_be2_approve_structuring_retry(uuid, uuid, text) TO %I', p_role);
    EXECUTE format('GRANT EXECUTE ON FUNCTION fn_be2_prepare_structuring_call(uuid, uuid, text, text, text, text, bytea, text, '
                   'integer, integer), fn_be2_mark_structuring_call_sending(uuid, uuid), '
                   'fn_be2_close_structuring_call_not_sent(uuid, uuid, text), '
                   'fn_be2_record_structuring_call_result(uuid, uuid, text, integer, bytea, bigint, boolean, text, text, '
                   'boolean, text, text, integer, integer), fn_be2_reclaim_structuring_attempt(uuid), '
                   'fn_be2_purge_structuring_call_bodies(timestamptz) TO %I', p_role);
END $$;

REVOKE ALL ON FUNCTION fn_be2_lock_structuring_run(uuid, uuid) FROM PUBLIC;
REVOKE ALL ON FUNCTION fn_be2_approve_structuring_retry(uuid, uuid, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION fn_be2_guard_structuring_attempt() FROM PUBLIC;
REVOKE ALL ON FUNCTION fn_be2_prepare_structuring_call(uuid, uuid, text, text, text, text, bytea, text, integer, integer) FROM PUBLIC;
REVOKE ALL ON FUNCTION fn_be2_mark_structuring_call_sending(uuid, uuid) FROM PUBLIC;
REVOKE ALL ON FUNCTION fn_be2_close_structuring_call_not_sent(uuid, uuid, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION fn_be2_record_structuring_call_result(uuid, uuid, text, integer, bytea, bigint, boolean, text, text,
    boolean, text, text, integer, integer) FROM PUBLIC;
REVOKE ALL ON FUNCTION fn_be2_reclaim_structuring_attempt(uuid) FROM PUBLIC;
REVOKE ALL ON FUNCTION fn_be2_purge_structuring_call_bodies(timestamptz) FROM PUBLIC;
REVOKE ALL ON FUNCTION fn_be2_restrict_structuring_call_privileges(name) FROM PUBLIC;

-- 앱 역할이 있는 환경이면 지금 적용한다. 배포 권한 스크립트(서버 고정본)에 호출을 넣는 것은 인프라와 순서를 맞춰 따로 한다
-- (그 전에도 직접 쓰기는 보호 트리거가 막는다).
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'sai42_app') AND current_user <> 'sai42_app' THEN
        PERFORM fn_be2_restrict_structuring_call_privileges('sai42_app');
    END IF;
END $$;

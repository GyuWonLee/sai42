-- 기업 문서 값 추출 GMS 사용량 장부(BE1). BE1 서버가 GMS를 직접 부르므로 BE1이 호출 전 예상 비용을 예약하고 호출 뒤 usage로
-- 정산한다. 한도(KST 하루·프로젝트 누적·호출 1회·문서 버전 누적)는 운영 설정이고 이 표들은 합계와 호출 기록만 남긴다.

-- 하루 합계(KST 날짜). 예약할 때 이 행을 잠가(INSERT ... ON CONFLICT DO NOTHING 뒤 SELECT ... FOR UPDATE) 서버 여러 대가 동시에
-- 예약해도 하루 한도를 넘지 않게 한다. reserved_credits는 아직 정산하지 않은 예약(확인 대기 포함), used_credits는 정산한 사용액이다.
CREATE TABLE be1_gms_daily_usage
(
    usage_date       date           NOT NULL,
    reserved_credits numeric(14, 3) NOT NULL DEFAULT 0,
    used_credits     numeric(14, 3) NOT NULL DEFAULT 0,
    call_count       integer        NOT NULL DEFAULT 0,
    created_at       timestamptz    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at       timestamptz    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_be1_gms_daily_usage PRIMARY KEY (usage_date),
    CONSTRAINT ck_be1_gms_daily_reserved CHECK (reserved_credits >= 0),
    CONSTRAINT ck_be1_gms_daily_used CHECK (used_credits >= 0),
    CONSTRAINT ck_be1_gms_daily_calls CHECK (call_count >= 0)
);

-- 호출 기록(추가 전용). GMS 호출 하나(call_id)마다 예약 행 1개를 먼저 남기고, 결과가 나오면 결과 행 1개를 더한다.
--   RESERVED    호출 전 예상 비용 예약(credits = 예약액)
--   SETTLED     usage로 정산(credits = 실제 사용액, 예약보다 커도 그대로)
--   UNCONFIRMED usage 누락·타임아웃 등 과금 여부를 모름(credits = 예약액 유지, 시간이 지나도 환급하지 않음)
--   RELEASED    요청이 가지 않았거나 무과금이 확인된 실패(credits = 0, 예약 환급)
-- 같은 호출의 결과 행은 하나뿐이다. 실제 GMS 사용액과 대조할 때 쓴다.
CREATE TABLE be1_gms_usage_events
(
    id                  uuid           NOT NULL,
    call_id             uuid           NOT NULL,
    event_type          text           NOT NULL,
    extraction_run_id   uuid           NOT NULL,
    company_document_id uuid           NOT NULL,
    content_version     bigint         NOT NULL,
    usage_date          date           NOT NULL,
    model               text           NOT NULL,
    price_version       text           NOT NULL,
    input_tokens        bigint         NULL,
    output_tokens       bigint         NULL,
    reasoning_tokens    bigint         NULL,
    credits             numeric(14, 3) NOT NULL,
    created_at          timestamptz    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_be1_gms_usage_events PRIMARY KEY (id),
    CONSTRAINT ck_be1_gms_usage_event_type CHECK (event_type IN ('RESERVED', 'SETTLED', 'UNCONFIRMED', 'RELEASED')),
    CONSTRAINT ck_be1_gms_usage_credits CHECK (credits >= 0),
    CONSTRAINT ck_be1_gms_usage_released CHECK (event_type <> 'RELEASED' OR credits = 0),
    CONSTRAINT ck_be1_gms_usage_tokens CHECK ((input_tokens IS NULL OR input_tokens >= 0)
        AND (output_tokens IS NULL OR output_tokens >= 0) AND (reasoning_tokens IS NULL OR reasoning_tokens >= 0)),
    CONSTRAINT ck_be1_gms_usage_content_version CHECK (content_version > 0),
    CONSTRAINT fk_be1_gms_usage_run FOREIGN KEY (extraction_run_id)
        REFERENCES company_document_extraction_runs (id) ON DELETE RESTRICT ON UPDATE RESTRICT
);

-- 호출마다 예약 1개, 결과 1개
CREATE UNIQUE INDEX uqx_be1_gms_usage_reserved ON be1_gms_usage_events (call_id) WHERE event_type = 'RESERVED';
CREATE UNIQUE INDEX uqx_be1_gms_usage_result ON be1_gms_usage_events (call_id) WHERE event_type <> 'RESERVED';
-- 같은 문서 버전 누적 검사
CREATE INDEX ix_be1_gms_usage_document ON be1_gms_usage_events (company_document_id, content_version);
CREATE INDEX ix_be1_gms_usage_run ON be1_gms_usage_events (extraction_run_id);

CREATE TRIGGER tg_be1_gms_usage_events_append_only
    BEFORE UPDATE OR DELETE ON be1_gms_usage_events
    FOR EACH ROW EXECUTE FUNCTION fn_be1_append_only();

-- 같은 기업의 같은 파일(내용 해시) 누적 검사(GMS 호출 수·비용). 문서를 지우고 다시 올려도 한도를 우회하지 않게 파일 해시로 센다
CREATE INDEX ix_extraction_runs_file_hash ON company_document_extraction_runs (file_hash);

-- 077 추출 시도의 대기 사유. GMS 예산 때문에 호출하지 않고 미뤄 둔 동안만 남고 다시 처리되면 지운다.
-- model_call_id: 보관한 GMS 원응답의 호출(be1_gms_usage_events.call_id). 정산이 멈췄으면 다시 잡을 때 GMS를 다시 부르지 않고
-- 이 호출의 정산만 이어서 한다
ALTER TABLE company_document_extraction_runs
    ADD COLUMN wait_reason text NULL,
    ADD COLUMN model_call_id uuid NULL,
    ADD CONSTRAINT ck_extraction_runs_wait_reason
        CHECK (wait_reason IN ('GMS_DAILY_LIMIT', 'GMS_TOTAL_LIMIT', 'GMS_PRICE_NOT_SET'));

-- 139 notice_outbox_events — 공고 버전 생성·정정 재분석 요청 outbox(ERD v4 6.1 2단계, API 10.3)
--
-- 기준: 통합 ERD 최종 v4(2026-10-27 반영본) 139.
-- - DOMAIN은 모두 공통 DOMAIN(V202610271320_00)을 재사용한다.
-- - id는 dispatchRequestId이자 이벤트 봉투의 eventId다(앱 발급).
-- - analysis_job_id는 136 논리 참조라 FK를 두지 않는다(모듈 경계).
-- - 전달 후 불변(tg_outbox_immutable_after_delivery)·두 basis 행 동시 생성 검사·DELETE 거절·lease 규칙은
--   합의 3번에 따라 서비스 코드와 앱 롤 권한으로 구현한다(docs/backend/service-rules.md BE2 9절).
--   DB 트리거는 tg_touch_updated_at만 둔다.
-- - FK 중 002 opportunity는 V202610281910_02에서 등록하고, BE1 companies·users FK는 해당 테이블 병합 후 등록한다.

CREATE TABLE notice_outbox_events (
    id                       uuid                     NOT NULL,
    created_at               timestamptz              NOT NULL DEFAULT CURRENT_TIMESTAMP,
    producer                 d_outbox_producer        NOT NULL CHECK (producer = 'BE2'),
    event_type               text                     NOT NULL CHECK (event_type ~ '^[a-z]+(\.[a-z-]+)+\.v[0-9]+$'),
    aggregate_type           text                     NOT NULL CHECK (btrim(aggregate_type) <> ''),
    aggregate_id             uuid                     NOT NULL,
    opportunity_id           uuid                     NOT NULL,
    company_id               uuid                     NULL,
    data_basis               d_data_basis             NOT NULL,
    requested_by_user_id     uuid                     NULL,
    trigger_type             d_reanalysis_trigger     NOT NULL,
    change_type              d_reanalysis_change_type NULL,
    source_profile_version   bigint                   NULL
        CHECK (source_profile_version IS NULL OR source_profile_version > 0),
    source_notice_version_no bigint                   NULL
        CHECK (source_notice_version_no IS NULL OR source_notice_version_no > 0),
    payload_json             jsonb                    NOT NULL CHECK (jsonb_typeof(payload_json) = 'object'),
    delivery_status          d_delivery_status        NOT NULL DEFAULT 'QUEUED',
    attempt_count            integer                  NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    max_attempts             integer                  NOT NULL DEFAULT 8 CHECK (max_attempts > 0),
    last_error               text                     NULL,
    next_retry_at            timestamptz              NULL,
    delivered_at             timestamptz              NULL,
    analysis_job_id          uuid                     NULL,
    disposition              d_dispatch_disposition   NULL,
    occurred_at              timestamptz              NOT NULL,
    updated_at               timestamptz              NOT NULL DEFAULT CURRENT_TIMESTAMP,
    lease_owner              text                     NULL,
    lease_token              uuid                     NULL,
    lease_expires_at         timestamptz              NULL,
    CONSTRAINT pk_notice_outbox_events PRIMARY KEY (id),
    CHECK (delivery_status <> 'DELIVERED'
        OR (analysis_job_id IS NOT NULL AND disposition IS NOT NULL AND delivered_at IS NOT NULL)),
    CHECK (delivery_status = 'DELIVERED'
        OR (analysis_job_id IS NULL AND disposition IS NULL AND delivered_at IS NULL)),
    CHECK (delivery_status <> 'FAILED' OR last_error IS NOT NULL),
    CHECK (attempt_count <= max_attempts),
    CHECK (trigger_type IN ('ON_DEMAND_REQUESTED', 'SCHEDULED_DAILY_REFRESH') OR change_type IS NOT NULL),
    CHECK ((lease_token IS NULL) = (lease_expires_at IS NULL)),
    CHECK (trigger_type NOT IN ('NOTICE_VERSION_CREATED', 'NOTICE_CORRECTED') OR source_notice_version_no IS NOT NULL)
);

CREATE UNIQUE INDEX uqx_ntc_outbox_revision_basis
    ON notice_outbox_events (opportunity_id, source_notice_version_no, event_type, data_basis)
    WHERE trigger_type IN ('NOTICE_VERSION_CREATED', 'NOTICE_CORRECTED') AND company_id IS NULL;

CREATE INDEX ix_notice_outbox_events_queue
    ON notice_outbox_events (COALESCE(next_retry_at, created_at), created_at) WHERE delivery_status = 'QUEUED';
CREATE INDEX ix_notice_outbox_events_failed
    ON notice_outbox_events (created_at DESC) WHERE delivery_status = 'FAILED';
CREATE INDEX ix_notice_outbox_events_owner
    ON notice_outbox_events (opportunity_id, created_at DESC);
CREATE INDEX ix_notice_outbox_events_job
    ON notice_outbox_events (analysis_job_id) WHERE analysis_job_id IS NOT NULL;
CREATE INDEX ix_ntc_outbox_lease
    ON notice_outbox_events (lease_expires_at) WHERE delivery_status = 'DELIVERING';

CREATE TRIGGER tg_touch_updated_at
    BEFORE UPDATE
    ON notice_outbox_events
    FOR EACH ROW
EXECUTE FUNCTION fn_touch_updated_at();

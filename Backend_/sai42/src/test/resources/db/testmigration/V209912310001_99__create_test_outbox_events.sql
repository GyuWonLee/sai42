-- 테스트 전용 outbox 테이블. ERD 138 company_outbox_events와 같은 컬럼·상태 제약을 갖되 FK는 두지 않는다.
CREATE TABLE test_outbox_events
(
    id                       uuid        NOT NULL PRIMARY KEY,
    created_at               timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    producer                 text        NOT NULL,
    event_type               text        NOT NULL,
    aggregate_type           text        NOT NULL,
    aggregate_id             uuid        NOT NULL,
    company_id               uuid        NOT NULL,
    opportunity_id           uuid        NULL,
    data_basis               text        NOT NULL,
    requested_by_user_id     uuid        NULL,
    trigger_type             text        NOT NULL,
    change_type              text        NULL,
    source_profile_version   bigint      NULL,
    source_notice_version_no bigint      NULL,
    payload_json             jsonb       NOT NULL,
    delivery_status          text        NOT NULL DEFAULT 'QUEUED'
        CHECK (delivery_status IN ('QUEUED', 'DELIVERING', 'DELIVERED', 'FAILED')),
    attempt_count            integer     NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    max_attempts             integer     NOT NULL DEFAULT 8 CHECK (max_attempts > 0),
    last_error               text        NULL,
    next_retry_at            timestamptz NULL,
    delivered_at             timestamptz NULL,
    analysis_job_id          uuid        NULL,
    disposition              text        NULL,
    occurred_at              timestamptz NOT NULL,
    updated_at               timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    lease_owner              text        NULL,
    lease_token              uuid        NULL,
    lease_expires_at         timestamptz NULL,
    CHECK (delivery_status <> 'DELIVERED' OR
           (analysis_job_id IS NOT NULL AND disposition IS NOT NULL AND delivered_at IS NOT NULL)),
    CHECK (delivery_status = 'DELIVERED' OR (analysis_job_id IS NULL AND disposition IS NULL AND delivered_at IS NULL)),
    CHECK (delivery_status <> 'FAILED' OR last_error IS NOT NULL),
    CHECK (attempt_count <= max_attempts),
    CHECK ((lease_token IS NULL) = (lease_expires_at IS NULL))
);

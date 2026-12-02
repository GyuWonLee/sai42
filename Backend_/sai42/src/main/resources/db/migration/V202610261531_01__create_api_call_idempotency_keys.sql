-- ERD v4 041 api_call, 142 idempotency_keys
-- 041 -> 047(external_api_sync_jobs) FK는 ERD 6.1·합의 2번에 따라 047 생성 후 별도 마이그레이션에서 등록한다.
-- 041 DELETE 금지·종료 후 불변 트리거는 합의 3번에 따라 ApiCallRecorder(서비스 코드)에서 보장한다.

CREATE TABLE api_call
(
    id                       uuid                    NOT NULL,
    created_at               timestamptz             NOT NULL DEFAULT CURRENT_TIMESTAMP,
    external_api_sync_job_id uuid                    NULL,
    source_system            text                    NOT NULL,
    service_name             text                    NOT NULL,
    operation_name           text                    NOT NULL,
    schema_version           text                    NOT NULL,
    adapter_version          text                    NOT NULL,
    mapping_version          text                    NOT NULL,
    policy_version           text                    NOT NULL,
    request_params_json      jsonb                   NOT NULL,
    request_scope_json       jsonb                   NOT NULL,
    requested_at             timestamptz             NOT NULL,
    completed_at             timestamptz             NULL,
    http_status              integer                 NULL,
    api_result_code          text                    NULL,
    api_result_message       text                    NULL,
    call_status              d_call_status           NOT NULL,
    total_count              bigint                  NULL,
    returned_count           bigint                  NULL,
    error_code               text                    NULL,
    error_message            text                    NULL,
    response_format          text                    NULL,
    response_text            text                    NULL,
    response_object_uri      text                    NULL,
    response_hash            text                    NULL,
    response_availability    d_response_availability NOT NULL,
    retention_until          timestamptz             NULL,
    response_deleted_at      timestamptz             NULL,
    response_metadata_json   jsonb                   NOT NULL,
    updated_at               timestamptz             NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_api_call PRIMARY KEY (id),
    CONSTRAINT ck_api_call_source_system CHECK (btrim(source_system) <> ''),
    CONSTRAINT ck_api_call_service_name CHECK (btrim(service_name) <> ''),
    CONSTRAINT ck_api_call_operation_name CHECK (btrim(operation_name) <> ''),
    CONSTRAINT ck_api_call_schema_version CHECK (btrim(schema_version) <> ''),
    CONSTRAINT ck_api_call_adapter_version CHECK (btrim(adapter_version) <> ''),
    CONSTRAINT ck_api_call_mapping_version CHECK (btrim(mapping_version) <> ''),
    CONSTRAINT ck_api_call_policy_version CHECK (btrim(policy_version) <> ''),
    CONSTRAINT ck_api_call_request_params_object CHECK (jsonb_typeof(request_params_json) = 'object'),
    CONSTRAINT ck_api_call_request_scope_object CHECK (jsonb_typeof(request_scope_json) = 'object'),
    CONSTRAINT ck_api_call_http_status CHECK (http_status BETWEEN 100 AND 599),
    CONSTRAINT ck_api_call_total_count CHECK (total_count >= 0),
    CONSTRAINT ck_api_call_returned_count CHECK (returned_count >= 0),
    CONSTRAINT ck_api_call_response_metadata_object CHECK (jsonb_typeof(response_metadata_json) = 'object'),
    CONSTRAINT ck_api_call_completed_when_finished CHECK (call_status = 'IN_PROGRESS' OR completed_at IS NOT NULL),
    CONSTRAINT ck_api_call_single_response_store CHECK (NOT (response_text IS NOT NULL AND response_object_uri IS NOT NULL)),
    CONSTRAINT ck_api_call_available_has_response CHECK (response_availability <> 'AVAILABLE' OR
                                                         (num_nonnulls(response_text, response_object_uri) = 1 AND
                                                          response_hash IS NOT NULL)),
    CONSTRAINT ck_api_call_unavailable_no_response CHECK (response_availability NOT IN ('DELETED', 'NOT_STORED') OR
                                                          (response_text IS NULL AND response_object_uri IS NULL)),
    CONSTRAINT ck_api_call_deleted_at_required CHECK (response_availability <> 'DELETED' OR response_deleted_at IS NOT NULL),
    CONSTRAINT ck_api_call_no_secret_params CHECK (NOT (request_params_json ?|
                                                        ARRAY ['serviceKey','ServiceKey','apiKey','api_key','authorization','Authorization','crtfcKey'])),
    CONSTRAINT ck_api_call_time_order CHECK (completed_at IS NULL OR requested_at <= completed_at),
    CONSTRAINT ck_api_call_success_empty_count CHECK (call_status <> 'SUCCESS_EMPTY' OR COALESCE(returned_count, -1) = 0),
    CONSTRAINT ck_api_call_success_data_count CHECK (call_status <> 'SUCCESS_WITH_DATA' OR COALESCE(returned_count, 0) > 0),
    CONSTRAINT ck_api_call_hash_algorithm CHECK (response_hash IS NULL OR response_metadata_json ? 'hash_algorithm'),
    CONSTRAINT ck_api_call_in_progress_not_completed CHECK (call_status <> 'IN_PROGRESS' OR completed_at IS NULL),
    CONSTRAINT ck_api_call_deleted_at_only_deleted CHECK (response_deleted_at IS NULL OR response_availability = 'DELETED')
);

CREATE INDEX ix_api_call_source_op_time ON api_call (source_system, operation_name, requested_at DESC);
CREATE INDEX ix_api_call_retention ON api_call (retention_until) WHERE response_availability = 'AVAILABLE';
CREATE INDEX ix_api_call_sync_job ON api_call (external_api_sync_job_id) WHERE external_api_sync_job_id IS NOT NULL;

CREATE TRIGGER tg_touch_updated_at
    BEFORE UPDATE
    ON api_call
    FOR EACH ROW
EXECUTE FUNCTION fn_touch_updated_at();


CREATE TABLE idempotency_keys
(
    id               uuid        NOT NULL,
    created_at       timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    caller_id        uuid        NOT NULL,
    http_method      text        NOT NULL,
    normalized_path  text        NOT NULL,
    idempotency_key  text        NOT NULL,
    request_hash     text        NOT NULL,
    operation_status text        NOT NULL,
    resource_type    text        NULL,
    resource_id      uuid        NULL,
    response_status  integer     NULL,
    completed_at     timestamptz NULL,
    expires_at       timestamptz NULL,
    lease_token      uuid        NULL,
    lease_expires_at timestamptz NULL,
    version          bigint      NOT NULL DEFAULT 0,
    updated_at       timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_idempotency_keys PRIMARY KEY (id),
    CONSTRAINT uq_idempotency_keys_scope UNIQUE (caller_id, http_method, normalized_path, idempotency_key),
    CONSTRAINT ck_idempotency_keys_operation_status CHECK (operation_status IN ('PROCESSING', 'COMPLETED', 'FAILED')),
    CONSTRAINT ck_idempotency_keys_response_status CHECK (response_status BETWEEN 100 AND 599),
    CONSTRAINT ck_idempotency_keys_version CHECK (version >= 0),
    CONSTRAINT ck_idempotency_keys_completed CHECK ((operation_status <> 'COMPLETED' OR
                                                     (resource_type IS NOT NULL AND resource_id IS NOT NULL AND
                                                      completed_at IS NOT NULL AND
                                                      (expires_at IS NULL OR expires_at >= completed_at + interval '24 hours'))) IS TRUE),
    CONSTRAINT ck_idempotency_keys_lease_pair CHECK ((lease_token IS NULL) = (lease_expires_at IS NULL))
);

CREATE INDEX ix_idem_expiry ON idempotency_keys (expires_at) WHERE expires_at IS NOT NULL;

CREATE TRIGGER tg_touch_updated_at
    BEFORE UPDATE
    ON idempotency_keys
    FOR EACH ROW
EXECUTE FUNCTION fn_touch_updated_at();

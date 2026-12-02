-- BE1 계정·기업 핵심 테이블 (ERD v4 042·043·057·058·059·126·138·140·141)
-- 가입·최초 관리자 확정·권한·가입 승인·BE1 outbox가 쓰는 테이블을 먼저 만든다. 나머지 BE1 테이블은 후속 마이그레이션.
-- 상태 전이·불변성 검증은 합의 3번에 따라 서비스 코드로 구현하고(docs/backend/service-rules.md),
-- DB에는 컬럼·CHECK·UNIQUE·부분 UNIQUE·FK·인덱스로 마지막 방어를 둔다.
-- 다른 담당 테이블을 참조하는 FK(138.opportunity_id → 002 opportunity)는 대상 테이블 병합 후 별도 마이그레이션으로 등록한다(ERD 6.1).

-- BE1 업무 사전(ERD 2.4.6)
CREATE DOMAIN d_account_status AS text
    CHECK (VALUE IN ('ACTIVE', 'SUSPENDED', 'WITHDRAWN'));

CREATE DOMAIN d_companies_company_status AS text
    CHECK (VALUE IN ('ACTIVE', 'SUSPENDED', 'CLOSED', 'UNKNOWN'));

CREATE DOMAIN d_company_join_requests_request_status AS text
    CHECK (VALUE IN ('PENDING', 'APPROVED', 'REJECTED', 'CANCELLED'));


-- 042 기업
CREATE TABLE companies
(
    id                       uuid                       NOT NULL,
    created_at               timestamptz                NOT NULL DEFAULT CURRENT_TIMESTAMP,
    business_registration_no text                       NOT NULL,
    company_name_cache       text                       NULL,
    company_status           d_companies_company_status NOT NULL,
    verified_at              timestamptz                NULL,
    cache_source_refs_json   jsonb                      NULL,
    cache_updated_at         timestamptz                NULL,
    updated_at               timestamptz                NOT NULL DEFAULT CURRENT_TIMESTAMP,
    version                  bigint                     NOT NULL DEFAULT 0,
    CONSTRAINT pk_companies PRIMARY KEY (id),
    CONSTRAINT uq_companies_business_registration_no UNIQUE (business_registration_no),
    CONSTRAINT ck_companies_brn_not_blank CHECK (btrim(business_registration_no) <> ''),
    CONSTRAINT ck_companies_brn_format CHECK (business_registration_no ~ '^[0-9]{10}$'),
    CONSTRAINT ck_companies_cache_refs_array CHECK (jsonb_typeof(cache_source_refs_json) = 'array'),
    CONSTRAINT ck_companies_version CHECK (version >= 0)
);

CREATE INDEX ix_companies_name_cache ON companies (company_name_cache text_pattern_ops);


-- 043 사용자. 이메일 소유 인증(Redis proof)을 소비한 뒤에만 만든다.
CREATE TABLE users
(
    id                uuid             NOT NULL,
    created_at        timestamptz      NOT NULL DEFAULT CURRENT_TIMESTAMP,
    email_normalized  text             NOT NULL,
    email_domain      text             NOT NULL,
    display_name      text             NOT NULL,
    password_hash     text             NOT NULL,
    service_role      text             NOT NULL,
    account_status    d_account_status NOT NULL,
    email_verified_at timestamptz      NOT NULL,
    last_login_at     timestamptz      NULL,
    withdrawn_at      timestamptz      NULL,
    updated_at        timestamptz      NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_users PRIMARY KEY (id),
    CONSTRAINT ck_users_email_normalized CHECK (email_normalized = lower(email_normalized)
        AND position('@' IN email_normalized) > 1),
    CONSTRAINT ck_users_email_domain CHECK (btrim(email_domain) <> ''),
    CONSTRAINT ck_users_display_name CHECK (btrim(display_name) <> ''),
    CONSTRAINT ck_users_password_hash CHECK (btrim(password_hash) <> ''),
    CONSTRAINT ck_users_service_role CHECK (service_role IN ('USER', 'OPERATOR')),
    CONSTRAINT ck_users_withdrawn_at CHECK (account_status <> 'WITHDRAWN' OR withdrawn_at IS NOT NULL)
);

-- 탈퇴하지 않은 계정끼리만 이메일이 유일하다(탈퇴 후 같은 이메일 재가입 허용, 새 user ID).
CREATE UNIQUE INDEX uqx_users_active_email ON users (email_normalized) WHERE account_status <> 'WITHDRAWN';


-- 059 관심 분야 코드. 코드 데이터는 나라장터 사업 분야 기준 목록 확정 후 별도 마이그레이션으로 넣는다.
CREATE TABLE business_fields
(
    id            uuid        NOT NULL,
    created_at    timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    field_code    text        NOT NULL,
    field_name    text        NOT NULL,
    description   text        NULL,
    is_active     boolean     NOT NULL,
    display_order integer     NOT NULL,
    updated_at    timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_business_fields PRIMARY KEY (id),
    CONSTRAINT uq_business_fields_field_code UNIQUE (field_code),
    CONSTRAINT ck_business_fields_field_code CHECK (btrim(field_code) <> ''),
    CONSTRAINT ck_business_fields_field_name CHECK (btrim(field_name) <> ''),
    CONSTRAINT ck_business_fields_display_order CHECK (display_order >= 0)
);


-- 058 기업 관심 분야
CREATE TABLE company_interest_fields
(
    created_at        timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id        uuid        NOT NULL,
    business_field_id uuid        NOT NULL,
    selected_at       timestamptz NOT NULL,
    CONSTRAINT pk_company_interest_fields PRIMARY KEY (company_id, business_field_id)
);

CREATE INDEX ix_company_interest_fields_business_field ON company_interest_fields (business_field_id);


-- 140 기업 회원 연결. 사용자당 활성 연결 1건, 기업당 현재 관리자 1명.
CREATE TABLE company_members
(
    id                uuid        NOT NULL,
    created_at        timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    user_id           uuid        NOT NULL,
    company_id        uuid        NOT NULL,
    company_role      text        NOT NULL,
    connection_status text        NOT NULL,
    domain_verified   boolean     NOT NULL DEFAULT false,
    joined_at         timestamptz NULL,
    ended_at          timestamptz NULL,
    end_reason        text        NULL,
    version           bigint      NOT NULL DEFAULT 0,
    updated_at        timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_company_members PRIMARY KEY (id),
    CONSTRAINT ck_members_company_role CHECK (company_role IN ('NONE', 'ADMIN_CANDIDATE', 'MEMBER', 'ADMIN')),
    CONSTRAINT ck_members_connection_status CHECK (connection_status IN ('UNLINKED', 'AFFILIATION_REQUIRED',
                                                                         'AFFILIATION_IN_PROGRESS',
                                                                         'JOIN_APPROVAL_PENDING', 'CONNECTED',
                                                                         'REJECTED')),
    CONSTRAINT ck_members_version CHECK (version >= 0),
    CONSTRAINT ck_members_end_reason CHECK (ended_at IS NULL OR end_reason IS NOT NULL),
    CONSTRAINT ck_members_end_order CHECK (ended_at IS NULL OR created_at <= ended_at),
    CONSTRAINT ck_members_connected_role CHECK (connection_status <> 'CONNECTED'
        OR (company_role IN ('MEMBER', 'ADMIN') AND joined_at IS NOT NULL)),
    CONSTRAINT ck_members_role_connected CHECK (company_role NOT IN ('MEMBER', 'ADMIN') OR connection_status = 'CONNECTED')
);

CREATE UNIQUE INDEX uqx_members_one_active ON company_members (user_id) WHERE ended_at IS NULL;
CREATE UNIQUE INDEX uqx_members_one_current_admin ON company_members (company_id)
    WHERE company_role = 'ADMIN' AND ended_at IS NULL;
CREATE INDEX ix_members_company_role ON company_members (company_id, company_role, connection_status)
    WHERE ended_at IS NULL;
CREATE INDEX ix_members_user_history ON company_members (user_id, created_at DESC);
CREATE INDEX ix_members_candidate ON company_members (company_id, id)
    WHERE ended_at IS NULL AND company_role = 'ADMIN_CANDIDATE';


-- 057 기업 가입 요청
CREATE TABLE company_join_requests
(
    id                uuid                                   NOT NULL,
    created_at        timestamptz                            NOT NULL DEFAULT CURRENT_TIMESTAMP,
    requester_user_id uuid                                   NOT NULL,
    company_id        uuid                                   NOT NULL,
    reviewer_user_id  uuid                                   NULL,
    request_status    d_company_join_requests_request_status NOT NULL,
    requested_at      timestamptz                            NOT NULL,
    reviewed_at       timestamptz                            NULL,
    rejection_reason  text                                   NULL,
    request_note      text                                   NULL,
    updated_at        timestamptz                            NOT NULL DEFAULT CURRENT_TIMESTAMP,
    source            text                                   NOT NULL,
    version           bigint                                 NOT NULL DEFAULT 0,
    closed_at         timestamptz                            NULL,
    close_reason      text                                   NULL,
    CONSTRAINT pk_company_join_requests PRIMARY KEY (id),
    CONSTRAINT ck_join_requests_source CHECK (source IN ('DIRECT', 'ADMIN_CANDIDATE_CONVERTED')),
    CONSTRAINT ck_join_requests_version CHECK (version >= 0),
    CONSTRAINT ck_join_requests_reviewed CHECK (request_status NOT IN ('APPROVED', 'REJECTED')
        OR (reviewer_user_id IS NOT NULL AND reviewed_at IS NOT NULL)),
    CONSTRAINT ck_join_requests_cancelled CHECK (request_status <> 'CANCELLED'
        OR (closed_at IS NOT NULL AND close_reason IS NOT NULL AND btrim(close_reason) <> ''))
);

CREATE UNIQUE INDEX uqx_company_join_requests_pending ON company_join_requests (company_id, requester_user_id)
    WHERE request_status = 'PENDING';
CREATE INDEX ix_company_join_requests_reviewer_user ON company_join_requests (reviewer_user_id)
    WHERE reviewer_user_id IS NOT NULL;


-- 126 소속 확인·관리자 이의제기 요청
-- homepage_source는 ERD의 FSC·DART에 나라장터 조달업체 홈페이지(G2B)를 보조 출처로 추가했다(ERD 수정 요청).
CREATE TABLE company_affiliation_requests
(
    id                          uuid        NOT NULL,
    created_at                  timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id                  uuid        NOT NULL,
    requester_user_id           uuid        NOT NULL,
    request_type                text        NOT NULL,
    method                      text        NOT NULL,
    status                      text        NOT NULL,
    nts_business_status         text        NULL,
    homepage_domain             text        NULL,
    homepage_source             text        NULL,
    domain_matched              boolean     NULL,
    auto_result_reason          text        NULL,
    verification_basis_json     jsonb       NOT NULL,
    verification_policy_version text        NOT NULL,
    submitted_at                timestamptz NULL,
    reviewed_at                 timestamptz NULL,
    closed_at                   timestamptz NULL,
    close_reason                text        NULL,
    assigned_operator_id        uuid        NULL,
    reviewer_user_id            uuid        NULL,
    rejection_reason            text        NULL,
    previous_admin_user_id      uuid        NULL,
    submitted_documents_json    jsonb       NOT NULL,
    disposal_status             text        NOT NULL DEFAULT 'NOT_REQUIRED',
    disposal_attempt_count      integer     NOT NULL DEFAULT 0,
    disposal_next_retry_at      timestamptz NULL,
    disposal_lease_token        uuid        NULL,
    disposal_lease_expires_at   timestamptz NULL,
    version                     bigint      NOT NULL DEFAULT 0,
    updated_at                  timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_company_affiliation_requests PRIMARY KEY (id),
    CONSTRAINT ck_aff_req_request_type CHECK (request_type IN ('AFFILIATION', 'ADMIN_CLAIM')),
    CONSTRAINT ck_aff_req_method CHECK (method IN ('AUTO', 'MANUAL')),
    CONSTRAINT ck_aff_req_status CHECK (status IN ('DOCUMENTS_REQUIRED', 'OPERATOR_REVIEW_PENDING',
                                                   'RESUBMISSION_REQUIRED', 'APPROVED', 'REJECTED', 'WITHDRAWN',
                                                   'SUPERSEDED', 'EXPIRED')),
    CONSTRAINT ck_aff_req_homepage_source CHECK (homepage_source IN ('FSC', 'G2B', 'DART')),
    CONSTRAINT ck_aff_req_basis_object CHECK (jsonb_typeof(verification_basis_json) = 'object'),
    CONSTRAINT ck_aff_req_documents_array CHECK (jsonb_typeof(submitted_documents_json) = 'array'),
    CONSTRAINT ck_aff_req_disposal_status CHECK (disposal_status IN ('NOT_REQUIRED', 'PENDING', 'PROCESSING',
                                                                     'SUCCEEDED', 'FAILED')),
    CONSTRAINT ck_aff_req_disposal_attempts CHECK (disposal_attempt_count >= 0),
    CONSTRAINT ck_aff_req_version CHECK (version >= 0),
    CONSTRAINT ck_aff_req_closed CHECK ((status IN ('APPROVED', 'REJECTED', 'WITHDRAWN', 'SUPERSEDED', 'EXPIRED'))
        = (closed_at IS NOT NULL)),
    CONSTRAINT ck_aff_req_close_reason CHECK (status NOT IN ('REJECTED', 'WITHDRAWN', 'SUPERSEDED', 'EXPIRED')
        OR close_reason IS NOT NULL),
    CONSTRAINT ck_aff_req_rejection_reason CHECK (status <> 'REJECTED' OR rejection_reason IS NOT NULL),
    CONSTRAINT ck_aff_req_disposal_lease CHECK ((disposal_lease_token IS NULL) = (disposal_lease_expires_at IS NULL)),
    CONSTRAINT ck_aff_req_submitted CHECK (status NOT IN ('OPERATOR_REVIEW_PENDING', 'RESUBMISSION_REQUIRED',
                                                          'APPROVED', 'REJECTED') OR submitted_at IS NOT NULL)
);

CREATE UNIQUE INDEX uqx_affiliation_open ON company_affiliation_requests (company_id, requester_user_id, request_type)
    WHERE status IN ('DOCUMENTS_REQUIRED', 'OPERATOR_REVIEW_PENDING', 'RESUBMISSION_REQUIRED');
CREATE INDEX ix_aff_req_requester ON company_affiliation_requests (requester_user_id, submitted_at DESC);
CREATE INDEX ix_aff_req_reviewer ON company_affiliation_requests (reviewer_user_id) WHERE reviewer_user_id IS NOT NULL;
CREATE INDEX ix_aff_req_queue ON company_affiliation_requests (assigned_operator_id, status, created_at)
    WHERE closed_at IS NULL;
CREATE INDEX ix_aff_req_disposal ON company_affiliation_requests (disposal_next_retry_at)
    WHERE disposal_status IN ('PENDING', 'FAILED');
CREATE INDEX ix_aff_req_company ON company_affiliation_requests (company_id, request_type, submitted_at DESC);


-- 141 운영자 감사 로그(추가 전용)
CREATE TABLE operator_audit_logs
(
    id                uuid        NOT NULL,
    operator_user_id  uuid        NOT NULL,
    company_id        uuid        NULL,
    target_type       text        NOT NULL,
    target_id         uuid        NOT NULL,
    action_type       text        NOT NULL,
    before_state_json jsonb       NULL,
    after_state_json  jsonb       NULL,
    reason            text        NULL,
    request_id        text        NOT NULL,
    occurred_at       timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_operator_audit_logs PRIMARY KEY (id),
    CONSTRAINT ck_op_audit_before_object CHECK (jsonb_typeof(before_state_json) = 'object'),
    CONSTRAINT ck_op_audit_after_object CHECK (jsonb_typeof(after_state_json) = 'object')
);

CREATE INDEX ix_op_audit_actor ON operator_audit_logs (operator_user_id, occurred_at DESC);
CREATE INDEX ix_op_audit_target ON operator_audit_logs (target_type, target_id, occurred_at DESC);


-- 138 BE1 재분석 요청 outbox. id = dispatchRequestId = eventId. 공통 OutboxDispatcher가 발송한다.
CREATE TABLE company_outbox_events
(
    id                       uuid                     NOT NULL,
    created_at               timestamptz              NOT NULL DEFAULT CURRENT_TIMESTAMP,
    producer                 d_outbox_producer        NOT NULL,
    event_type               text                     NOT NULL,
    aggregate_type           text                     NOT NULL,
    aggregate_id             uuid                     NOT NULL,
    company_id               uuid                     NOT NULL,
    opportunity_id           uuid                     NULL,
    data_basis               d_data_basis             NOT NULL,
    requested_by_user_id     uuid                     NULL,
    trigger_type             d_reanalysis_trigger     NOT NULL,
    change_type              d_reanalysis_change_type NULL,
    source_profile_version   bigint                   NULL,
    source_notice_version_no bigint                   NULL,
    payload_json             jsonb                    NOT NULL,
    delivery_status          d_delivery_status        NOT NULL DEFAULT 'QUEUED',
    attempt_count            integer                  NOT NULL DEFAULT 0,
    max_attempts             integer                  NOT NULL DEFAULT 8,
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
    CONSTRAINT pk_company_outbox_events PRIMARY KEY (id),
    CONSTRAINT ck_co_outbox_producer CHECK (producer = 'BE1'),
    CONSTRAINT ck_co_outbox_event_type CHECK (event_type ~ '^[a-z]+(\.[a-z-]+)+\.v[0-9]+$'),
    CONSTRAINT ck_co_outbox_aggregate_type CHECK (btrim(aggregate_type) <> ''),
    CONSTRAINT ck_co_outbox_profile_version CHECK (source_profile_version IS NULL OR source_profile_version > 0),
    CONSTRAINT ck_co_outbox_notice_version CHECK (source_notice_version_no IS NULL OR source_notice_version_no > 0),
    CONSTRAINT ck_co_outbox_payload_object CHECK (jsonb_typeof(payload_json) = 'object'),
    CONSTRAINT ck_co_outbox_attempt_count CHECK (attempt_count >= 0),
    CONSTRAINT ck_co_outbox_max_attempts CHECK (max_attempts > 0),
    CONSTRAINT ck_co_outbox_delivered CHECK (delivery_status <> 'DELIVERED'
        OR (analysis_job_id IS NOT NULL AND disposition IS NOT NULL AND delivered_at IS NOT NULL)),
    CONSTRAINT ck_co_outbox_not_delivered CHECK (delivery_status = 'DELIVERED'
        OR (analysis_job_id IS NULL AND disposition IS NULL AND delivered_at IS NULL)),
    CONSTRAINT ck_co_outbox_failed_error CHECK (delivery_status <> 'FAILED' OR last_error IS NOT NULL),
    CONSTRAINT ck_co_outbox_attempt_limit CHECK (attempt_count <= max_attempts),
    CONSTRAINT ck_co_outbox_change_type CHECK (trigger_type IN ('ON_DEMAND_REQUESTED', 'SCHEDULED_DAILY_REFRESH')
        OR change_type IS NOT NULL),
    CONSTRAINT ck_co_outbox_lease CHECK ((lease_token IS NULL) = (lease_expires_at IS NULL))
);

CREATE INDEX ix_company_outbox_events_queue ON company_outbox_events (COALESCE(next_retry_at, created_at), created_at)
    WHERE delivery_status = 'QUEUED';
CREATE INDEX ix_company_outbox_events_failed ON company_outbox_events (created_at DESC)
    WHERE delivery_status = 'FAILED';
CREATE INDEX ix_company_outbox_events_owner ON company_outbox_events (company_id, created_at DESC);
CREATE INDEX ix_company_outbox_events_job ON company_outbox_events (analysis_job_id)
    WHERE analysis_job_id IS NOT NULL;
CREATE INDEX ix_co_outbox_lease ON company_outbox_events (lease_expires_at)
    WHERE delivery_status = 'DELIVERING';


-- BE1 내부 FK(ERD 6.1: 테이블을 먼저 만든 뒤 등록). 모두 ON DELETE/UPDATE RESTRICT.
ALTER TABLE company_interest_fields
    ADD CONSTRAINT fk_company_interest_fields_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_company_interest_fields_business_field FOREIGN KEY (business_field_id)
        REFERENCES business_fields (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_members
    ADD CONSTRAINT fk_company_members_user FOREIGN KEY (user_id)
        REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_company_members_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_join_requests
    ADD CONSTRAINT fk_company_join_requests_requester FOREIGN KEY (requester_user_id)
        REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_company_join_requests_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_company_join_requests_reviewer FOREIGN KEY (reviewer_user_id)
        REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_affiliation_requests
    ADD CONSTRAINT fk_aff_req_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_aff_req_requester FOREIGN KEY (requester_user_id)
        REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_aff_req_assigned_operator FOREIGN KEY (assigned_operator_id)
        REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_aff_req_reviewer FOREIGN KEY (reviewer_user_id)
        REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_aff_req_previous_admin FOREIGN KEY (previous_admin_user_id)
        REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE operator_audit_logs
    ADD CONSTRAINT fk_op_audit_operator FOREIGN KEY (operator_user_id)
        REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_op_audit_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_outbox_events
    ADD CONSTRAINT fk_co_outbox_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_co_outbox_requested_by FOREIGN KEY (requested_by_user_id)
        REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT;


-- updated_at 갱신 트리거(공통 함수 fn_touch_updated_at 재사용)
CREATE TRIGGER tg_touch_updated_at BEFORE UPDATE ON companies
    FOR EACH ROW EXECUTE FUNCTION fn_touch_updated_at();
CREATE TRIGGER tg_touch_updated_at BEFORE UPDATE ON users
    FOR EACH ROW EXECUTE FUNCTION fn_touch_updated_at();
CREATE TRIGGER tg_touch_updated_at BEFORE UPDATE ON business_fields
    FOR EACH ROW EXECUTE FUNCTION fn_touch_updated_at();
CREATE TRIGGER tg_touch_updated_at BEFORE UPDATE ON company_members
    FOR EACH ROW EXECUTE FUNCTION fn_touch_updated_at();
CREATE TRIGGER tg_touch_updated_at BEFORE UPDATE ON company_join_requests
    FOR EACH ROW EXECUTE FUNCTION fn_touch_updated_at();
CREATE TRIGGER tg_touch_updated_at BEFORE UPDATE ON company_affiliation_requests
    FOR EACH ROW EXECUTE FUNCTION fn_touch_updated_at();
CREATE TRIGGER tg_touch_updated_at BEFORE UPDATE ON company_outbox_events
    FOR EACH ROW EXECUTE FUNCTION fn_touch_updated_at();

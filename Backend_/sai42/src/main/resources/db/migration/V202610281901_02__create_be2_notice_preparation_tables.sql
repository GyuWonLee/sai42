-- BE2(공고·저장·준비) 테이블 1차: 컬럼·PK·UNIQUE·CHECK·인덱스
--
-- 기준: 통합 ERD 최종 v4 3장 테이블 정의, 6.1 신규 구축 순서, BE 공통기반 합의 2·3번.
-- - ERD 6.1 2단계에 따라 REFERENCES/FOREIGN KEY는 여기서 만들지 않는다.
--   · 이번에 함께 생기는 BE2 테이블 사이의 FK는 V202610281902_02에서 등록한다.
--   · 아직 없는 테이블(002 opportunity, 003 opportunity_revision, 009 evidence_span, 018 pre_spec,
--     029 notice_license_limit, BE1 companies·users·company_evidence·company_documents,
--     BE3 company_opportunity_analyses)을 참조하는 FK는 참조 대상이 병합된 뒤 별도 마이그레이션으로 등록한다.
--     (합의 2번: FK 등록 마이그레이션은 참조하는 쪽 담당이 작성)
-- - ERD의 트리거·지연 검증·프로시저는 합의 3번에 따라 서비스 코드로 구현한다(docs/backend/service-rules.md BE2 섹션).
--   updated_at 갱신 공통 함수(ERD tg_touch_updated_at, 실제 이름 fn_touch_updated_at)는 공통 마이그레이션
--   V202610261530_00 담당이며, 그 파일이 backend에 병합된 뒤 107·108·121·125에 트리거를 설치한다.
-- - id는 앱이 발급한다(DEFAULT 없음).

-- ---------------------------------------------------------------------------
-- 012 evaluation_criterion — 공고 평가 항목(상위 항목 트리)
-- ---------------------------------------------------------------------------
CREATE TABLE evaluation_criterion (
    id                       uuid           NOT NULL,
    created_at               timestamptz    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    opportunity_revision_id  uuid           NOT NULL,
    parent_criterion_id      uuid           NULL,
    item_id                  text           NOT NULL CHECK (btrim(item_id) <> ''),
    criterion_order          integer        NOT NULL CHECK (criterion_order >= 0),
    title                    text           NOT NULL CHECK (btrim(title) <> ''),
    description              text           NULL,
    official_points          numeric(12, 4) NULL CHECK (official_points >= 0),
    scoring_method_text      text           NULL,
    canonical_path           text           NOT NULL CHECK (btrim(canonical_path) <> ''),
    evaluation_stage         text           NULL,
    is_disqualifying         boolean        NULL,
    official_threshold_json  jsonb          NULL CHECK (jsonb_typeof(official_threshold_json) = 'object'),
    CONSTRAINT pk_evaluation_criterion PRIMARY KEY (id),
    UNIQUE (opportunity_revision_id, item_id),
    -- 상위 항목 복합 FK(같은 공고 버전 보장)의 참조 대상
    CONSTRAINT uq_evaluation_criterion_id_revision UNIQUE (id, opportunity_revision_id),
    CHECK (parent_criterion_id IS NULL OR parent_criterion_id <> id),
    CHECK (is_disqualifying IS NOT TRUE OR official_threshold_json IS NOT NULL)
);

CREATE INDEX ix_evaluation_criterion_parent
    ON evaluation_criterion (parent_criterion_id) WHERE parent_criterion_id IS NOT NULL;

-- ---------------------------------------------------------------------------
-- 021 pre_spec_attachment — 사전규격 첨부(관측 버전별)
-- ---------------------------------------------------------------------------
CREATE TABLE pre_spec_attachment (
    id                   uuid        NOT NULL,
    created_at           timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    pre_spec_id          uuid        NOT NULL,
    attachment_seq       integer     NOT NULL CHECK (attachment_seq > 0),
    observation_version  bigint      NOT NULL CHECK (observation_version > 0),
    original_name        text        NULL,
    source_url           text        NOT NULL CHECK (btrim(source_url) <> ''),
    source_refs_json     jsonb       NOT NULL CHECK (jsonb_typeof(source_refs_json) = 'array'),
    content_hash         text        NULL,
    observed_at          timestamptz NOT NULL,
    CONSTRAINT pk_pre_spec_attachment PRIMARY KEY (id),
    UNIQUE (pre_spec_id, observation_version, attachment_seq)
);

-- ---------------------------------------------------------------------------
-- 023 public_organization — 공공기관(원천 기관 코드)
-- ---------------------------------------------------------------------------
CREATE TABLE public_organization (
    id                 uuid        NOT NULL,
    created_at         timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    source_system      text        NOT NULL CHECK (btrim(source_system) <> ''),
    organization_code  text        NOT NULL CHECK (btrim(organization_code) <> ''),
    organization_name  text        NOT NULL CHECK (btrim(organization_name) <> ''),
    valid_from         date        NULL,
    valid_to           date        NULL,
    source_refs_json   jsonb       NOT NULL CHECK (jsonb_typeof(source_refs_json) = 'array'),
    CONSTRAINT pk_public_organization PRIMARY KEY (id),
    UNIQUE (source_system, organization_code)
);

-- ---------------------------------------------------------------------------
-- 026 notice_base_amount — 공고 기초금액
-- ---------------------------------------------------------------------------
CREATE TABLE notice_base_amount (
    id                       uuid           NOT NULL,
    created_at               timestamptz    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    opportunity_revision_id  uuid           NOT NULL,
    bid_classification_no    text           NULL,
    base_amount              numeric(24, 4) NULL CHECK (base_amount >= 0),
    base_amount_raw          text           NULL,
    opened_at                timestamptz    NULL,
    evaluation_base_amount   numeric(24, 4) NULL CHECK (evaluation_base_amount >= 0),
    available_amount         numeric(24, 4) NULL CHECK (available_amount >= 0),
    reserve_rate_min         numeric(12, 6) NULL,
    reserve_rate_max         numeric(12, 6) NULL,
    currency                 text           NULL CHECK (currency ~ '^[A-Z]{3}$'),
    insurance_json           jsonb          NULL CHECK (jsonb_typeof(insurance_json) = 'object'),
    standard_rates_json      jsonb          NULL CHECK (jsonb_typeof(standard_rates_json) = 'object'),
    safety_cost_json         jsonb          NULL CHECK (jsonb_typeof(safety_cost_json) = 'object'),
    canonical_item_id        text           NOT NULL CHECK (btrim(canonical_item_id) <> ''),
    CONSTRAINT pk_notice_base_amount PRIMARY KEY (id),
    UNIQUE (opportunity_revision_id, canonical_item_id),
    CHECK (reserve_rate_min IS NULL OR reserve_rate_max IS NULL OR reserve_rate_min <= reserve_rate_max)
);

-- ---------------------------------------------------------------------------
-- 028 notice_license_limit_group — 업종·면허 제한 그룹
-- ---------------------------------------------------------------------------
CREATE TABLE notice_license_limit_group (
    id                       uuid               NOT NULL,
    created_at               timestamptz        NOT NULL DEFAULT CURRENT_TIMESTAMP,
    opportunity_revision_id  uuid               NOT NULL,
    source_group_no          text               NOT NULL CHECK (btrim(source_group_no) <> ''),
    logical_operator         d_logical_operator NOT NULL,
    review_required          boolean            NOT NULL,
    canonical_item_id        text               NOT NULL CHECK (btrim(canonical_item_id) <> ''),
    CONSTRAINT pk_notice_license_limit_group PRIMARY KEY (id),
    UNIQUE (opportunity_revision_id, canonical_item_id)
);

-- ---------------------------------------------------------------------------
-- 030 notice_allowed_industry — 제한 그룹 안의 허용 업종
-- ---------------------------------------------------------------------------
CREATE TABLE notice_allowed_industry (
    id                       uuid           NOT NULL,
    created_at               timestamptz    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    notice_license_limit_id  uuid           NOT NULL,
    item_order               integer        NOT NULL CHECK (item_order >= 0),
    industry_code            text           NULL,
    industry_name            text           NULL,
    industry_field_name      text           NULL,
    parse_status             d_parse_status NOT NULL,
    source_token             text           NOT NULL CHECK (btrim(source_token) <> ''),
    canonical_item_id        text           NOT NULL CHECK (btrim(canonical_item_id) <> ''),
    CONSTRAINT pk_notice_allowed_industry PRIMARY KEY (id),
    UNIQUE (notice_license_limit_id, canonical_item_id)
);

-- ---------------------------------------------------------------------------
-- 031 notice_region_limit — 참가 가능 지역
-- ---------------------------------------------------------------------------
CREATE TABLE notice_region_limit (
    id                       uuid           NOT NULL,
    created_at               timestamptz    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    opportunity_revision_id  uuid           NOT NULL,
    source_limit_no          text           NOT NULL CHECK (btrim(source_limit_no) <> ''),
    region_code              text           NULL,
    region_name              text           NOT NULL CHECK (btrim(region_name) <> ''),
    business_division_name   text           NULL,
    source_registered_at     timestamptz    NULL,
    parse_status             d_parse_status NOT NULL,
    canonical_item_id        text           NOT NULL CHECK (btrim(canonical_item_id) <> ''),
    CONSTRAINT pk_notice_region_limit PRIMARY KEY (id),
    UNIQUE (opportunity_revision_id, canonical_item_id)
);

-- ---------------------------------------------------------------------------
-- 033 notice_change_history — 공고 변경 이력
-- ---------------------------------------------------------------------------
CREATE TABLE notice_change_history (
    id                             uuid        NOT NULL,
    created_at                     timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    opportunity_revision_id        uuid        NOT NULL,
    rebid_no                       text        NULL,
    changed_at                     timestamptz NULL,
    changed_item_name              text        NOT NULL CHECK (btrim(changed_item_name) <> ''),
    before_value                   text        NULL,
    after_value                    text        NULL,
    change_division_name           text        NULL,
    license_registration_list_raw  text        NULL,
    canonical_item_id              text        NOT NULL CHECK (btrim(canonical_item_id) <> ''),
    CONSTRAINT pk_notice_change_history PRIMARY KEY (id),
    UNIQUE (opportunity_revision_id, canonical_item_id)
);

-- ---------------------------------------------------------------------------
-- 106 submission_requirements — 공고 제출 요구사항
-- ---------------------------------------------------------------------------
CREATE TABLE submission_requirements (
    id                       uuid        NOT NULL,
    created_at               timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    opportunity_revision_id  uuid        NOT NULL,
    item_id                  text        NOT NULL CHECK (btrim(item_id) <> ''),
    title                    text        NOT NULL CHECK (btrim(title) <> ''),
    description              text        NULL,
    is_required              boolean     NOT NULL,
    submission_phase         text        NOT NULL CHECK (btrim(submission_phase) <> ''),
    due_at                   timestamptz NULL,
    accepted_formats_json    jsonb       NULL CHECK (jsonb_typeof(accepted_formats_json) = 'array'),
    canonical_path           text        NOT NULL CHECK (btrim(canonical_path) <> ''),
    CONSTRAINT pk_submission_requirements PRIMARY KEY (id),
    UNIQUE (opportunity_revision_id, item_id)
);

-- ---------------------------------------------------------------------------
-- 107 application_checklists — 기업 공용 준비(회사·공고당 1행)
-- ---------------------------------------------------------------------------
CREATE TABLE application_checklists (
    id                               uuid                                       NOT NULL,
    created_at                       timestamptz                                NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id                       uuid                                       NOT NULL,
    opportunity_id                   uuid                                       NOT NULL,
    checklist_status                 d_application_checklists_checklist_status  NOT NULL,
    started_at                       timestamptz                                NOT NULL,
    closed_at                        timestamptz                                NULL,
    is_active                        boolean                                    NOT NULL,
    readiness_status                 d_application_checklists_readiness_status  NOT NULL,
    readiness_basis_json             jsonb                                      NOT NULL CHECK (jsonb_typeof(readiness_basis_json) = 'object'),
    lock_version                     bigint                                     NOT NULL,
    updated_at                       timestamptz                                NOT NULL DEFAULT CURRENT_TIMESTAMP,
    current_opportunity_revision_id  uuid                                       NOT NULL,
    lifecycle_seq                    bigint                                     NOT NULL DEFAULT 0 CHECK (lifecycle_seq >= 0),
    CONSTRAINT pk_application_checklists PRIMARY KEY (id),
    UNIQUE (company_id, opportunity_id),
    CHECK ((checklist_status = 'STOPPED' AND NOT is_active AND closed_at IS NOT NULL)
        OR (checklist_status IN ('IN_PROGRESS', 'COMPLETED') AND is_active AND closed_at IS NULL))
);

CREATE INDEX ix_application_checklists_opportunity
    ON application_checklists (opportunity_id);
CREATE INDEX ix_acl_current_rev
    ON application_checklists (current_opportunity_revision_id);

-- ---------------------------------------------------------------------------
-- 108 application_checklist_items — 준비 항목
-- ---------------------------------------------------------------------------
CREATE TABLE application_checklist_items (
    id                              uuid                                     NOT NULL,
    created_at                      timestamptz                              NOT NULL DEFAULT CURRENT_TIMESTAMP,
    application_checklist_id        uuid                                     NOT NULL,
    origin_opportunity_revision_id  uuid                                     NOT NULL,
    submission_requirement_id       uuid                                     NULL,
    created_from_analysis_id        uuid                                     NULL,
    assignee_user_id                uuid                                     NULL,
    item_key                        text                                     NOT NULL CHECK (btrim(item_key) <> ''),
    item_type                       d_application_checklist_items_item_type  NOT NULL,
    title                           text                                     NOT NULL CHECK (btrim(title) <> ''),
    description                     text                                     NULL,
    is_required                     boolean                                  NOT NULL,
    due_at                          timestamptz                              NULL,
    completion_status               d_completion_status                      NOT NULL,
    completed_at                    timestamptz                              NULL,
    validity_status                 d_validity_status                        NOT NULL,
    review_required                 boolean                                  NOT NULL,
    display_order                   integer                                  NOT NULL CHECK (display_order >= 0),
    version_mapping_json            jsonb                                    NOT NULL CHECK (jsonb_typeof(version_mapping_json) = 'object'),
    updated_at                      timestamptz                              NOT NULL DEFAULT CURRENT_TIMESTAMP,
    lock_version                    bigint                                   NOT NULL DEFAULT 0 CHECK (lock_version >= 0),
    creation_source                 text                                     NOT NULL CHECK (creation_source IN ('NOTICE', 'USER')),
    created_by_user_id              uuid                                     NULL,
    deleted_at                      timestamptz                              NULL,
    deletion_reason                 text                                     NULL,
    CONSTRAINT pk_application_checklist_items PRIMARY KEY (id),
    UNIQUE (application_checklist_id, item_key),
    CHECK (completion_status <> 'DONE' OR completed_at IS NOT NULL),
    CHECK (creation_source <> 'USER' OR created_by_user_id IS NOT NULL),
    CHECK (deleted_at IS NULL OR (creation_source = 'USER' AND deletion_reason IS NOT NULL))
);

CREATE INDEX ix_acl_items_list_order
    ON application_checklist_items (application_checklist_id, display_order);
CREATE INDEX ix_acl_items_assignee
    ON application_checklist_items (assignee_user_id, completion_status) WHERE assignee_user_id IS NOT NULL;
CREATE INDEX ix_acl_items_due
    ON application_checklist_items (due_at) WHERE completion_status <> 'DONE' AND due_at IS NOT NULL;
CREATE INDEX ix_application_checklist_items_origin_opportunity_revision
    ON application_checklist_items (origin_opportunity_revision_id);
CREATE INDEX ix_application_checklist_items_submission_requirement
    ON application_checklist_items (submission_requirement_id) WHERE submission_requirement_id IS NOT NULL;
CREATE INDEX ix_application_checklist_items_created_from_analysis
    ON application_checklist_items (created_from_analysis_id) WHERE created_from_analysis_id IS NOT NULL;

-- ---------------------------------------------------------------------------
-- 110 application_checklist_item_evidence — 준비 항목 ↔ 기업 근거(복합 PK)
-- ---------------------------------------------------------------------------
CREATE TABLE application_checklist_item_evidence (
    created_at                     timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    application_checklist_item_id  uuid        NOT NULL,
    company_evidence_id            uuid        NOT NULL,
    linked_at                      timestamptz NOT NULL,
    link_reason                    text        NULL,
    CONSTRAINT pk_application_checklist_item_evidence PRIMARY KEY (application_checklist_item_id, company_evidence_id)
);

CREATE INDEX ix_application_checklist_item_evidence_company_evidence
    ON application_checklist_item_evidence (company_evidence_id);

-- ---------------------------------------------------------------------------
-- 120 saved_opportunities — 개인 저장 공고(기업 문맥별)
-- ---------------------------------------------------------------------------
CREATE TABLE saved_opportunities (
    id                uuid        NOT NULL,
    created_at        timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id        uuid        NOT NULL,
    saved_by_user_id  uuid        NOT NULL,
    opportunity_id    uuid        NOT NULL,
    saved_at          timestamptz NOT NULL,
    released_at       timestamptz NULL,
    is_active         boolean     NOT NULL,
    is_test_data      boolean     NOT NULL,
    CONSTRAINT pk_saved_opportunities PRIMARY KEY (id),
    CHECK (is_active = (released_at IS NULL)),
    CHECK (released_at IS NULL OR saved_at <= released_at)
);

CREATE UNIQUE INDEX uqx_saved_opportunities_active
    ON saved_opportunities (company_id, saved_by_user_id, opportunity_id) WHERE is_active;
CREATE INDEX ix_saved_opp_user_active
    ON saved_opportunities (saved_by_user_id, saved_at DESC) WHERE is_active AND NOT is_test_data;
CREATE INDEX ix_saved_opportunities_opportunity
    ON saved_opportunities (opportunity_id);

-- ---------------------------------------------------------------------------
-- 121 checklist_document_links — 준비 항목 ↔ 기업 문서 연결
-- ---------------------------------------------------------------------------
CREATE TABLE checklist_document_links (
    id                             uuid                              NOT NULL,
    application_checklist_item_id  uuid                              NOT NULL,
    company_document_id            uuid                              NOT NULL,
    confirmed_by_user_id           uuid                              NULL,
    created_at                     timestamptz                       NOT NULL DEFAULT CURRENT_TIMESTAMP,
    match_reason                   text                              NULL,
    match_score                    numeric(6, 5)                     NULL CHECK (match_score BETWEEN 0 AND 1),
    rules_version                  text                              NULL,
    link_status                    d_checklist_document_link_status  NOT NULL,
    proposed_at                    timestamptz                       NULL,
    confirmed_at                   timestamptz                       NULL,
    released_at                    timestamptz                       NULL,
    updated_at                     timestamptz                       NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_checklist_document_links PRIMARY KEY (id),
    CHECK (link_status <> 'CONFIRMED' OR (confirmed_by_user_id IS NOT NULL AND confirmed_at IS NOT NULL)),
    CHECK (link_status <> 'RELEASED' OR released_at IS NOT NULL)
);

CREATE UNIQUE INDEX uqx_checklist_document_links_live
    ON checklist_document_links (application_checklist_item_id, company_document_id)
    WHERE link_status IN ('PROPOSED', 'CONFIRMED');
CREATE INDEX ix_checklist_document_links_company_document
    ON checklist_document_links (company_document_id);
CREATE INDEX ix_checklist_document_links_confirmed_by_user
    ON checklist_document_links (confirmed_by_user_id) WHERE confirmed_by_user_id IS NOT NULL;

-- ---------------------------------------------------------------------------
-- 122 checklist_item_status_events — 준비 항목 상태 변경 이력(추가 전용)
-- ---------------------------------------------------------------------------
CREATE TABLE checklist_item_status_events (
    id                             uuid                                          NOT NULL,
    created_at                     timestamptz                                   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    application_checklist_item_id  uuid                                          NOT NULL,
    changed_by_user_id             uuid                                          NULL,
    before_status                  d_checklist_item_status_events_before_status  NOT NULL,
    after_status                   d_checklist_item_status_events_after_status   NOT NULL,
    changed_at                     timestamptz                                   NOT NULL,
    change_reason                  text                                          NOT NULL CHECK (btrim(change_reason) <> ''),
    idempotency_key                text                                          NOT NULL CHECK (btrim(idempotency_key) <> ''),
    actor_type                     d_actor_type                                  NOT NULL,
    actor_ref                      text                                          NOT NULL CHECK (btrim(actor_ref) <> ''),
    CONSTRAINT pk_checklist_item_status_events PRIMARY KEY (id),
    UNIQUE (application_checklist_item_id, idempotency_key),
    CHECK ((actor_type = 'USER' AND changed_by_user_id IS NOT NULL AND actor_ref = changed_by_user_id::text)
        OR (actor_type = 'SYSTEM' AND changed_by_user_id IS NULL))
);

CREATE INDEX ix_checklist_item_status_events_changed_by_user
    ON checklist_item_status_events (changed_by_user_id) WHERE changed_by_user_id IS NOT NULL;

-- ---------------------------------------------------------------------------
-- 123 opportunity_deadlines — 공고 일정
-- timezone_name 유효성(ERD tg_opportunity_deadlines_tz/fn_is_valid_timezone)은 서비스 검증 대상이다.
-- ---------------------------------------------------------------------------
CREATE TABLE opportunity_deadlines (
    id                          uuid                                   NOT NULL,
    created_at                  timestamptz                            NOT NULL DEFAULT CURRENT_TIMESTAMP,
    opportunity_revision_id     uuid                                   NOT NULL,
    evidence_span_id            uuid                                   NULL,
    item_id                     text                                   NOT NULL CHECK (btrim(item_id) <> ''),
    source_schedule_key         text                                   NOT NULL CHECK (btrim(source_schedule_key) <> ''),
    schedule_type               d_opportunity_deadlines_schedule_type  NOT NULL,
    starts_at                   timestamptz                            NULL,
    ends_at                     timestamptz                            NULL,
    timezone_name               text                                   NOT NULL CHECK (btrim(timezone_name) <> ''),
    is_required                 boolean                                NULL,
    requirement_policy_version  text                                   NULL,
    source_field                text                                   NULL,
    canonical_path              text                                   NULL,
    schedule_raw                text                                   NOT NULL CHECK (btrim(schedule_raw) <> ''),
    interpretation_status       d_parse_status                         NOT NULL,
    CONSTRAINT pk_opportunity_deadlines PRIMARY KEY (id),
    UNIQUE (opportunity_revision_id, source_schedule_key),
    CHECK (is_required IS NULL OR requirement_policy_version IS NOT NULL),
    CHECK (starts_at IS NULL OR ends_at IS NULL OR starts_at <= ends_at),
    CHECK (interpretation_status <> 'SUCCEEDED' OR num_nonnulls(starts_at, ends_at) >= 1)
);

CREATE INDEX ix_opp_deadlines_required_end
    ON opportunity_deadlines (ends_at) WHERE is_required IS TRUE AND ends_at IS NOT NULL;
CREATE INDEX ix_opp_deadlines_type
    ON opportunity_deadlines (schedule_type, ends_at);
CREATE INDEX ix_opportunity_deadlines_evidence_span
    ON opportunity_deadlines (evidence_span_id) WHERE evidence_span_id IS NOT NULL;

-- ---------------------------------------------------------------------------
-- 125 company_deadline_states — 기업별 일정 완료 상태
-- ---------------------------------------------------------------------------
CREATE TABLE company_deadline_states (
    id                             uuid                                         NOT NULL,
    company_id                     uuid                                         NOT NULL,
    opportunity_deadline_id        uuid                                         NOT NULL,
    completed_by_user_id           uuid                                         NULL,
    application_checklist_item_id  uuid                                         NULL,
    created_at                     timestamptz                                  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    completion_status              d_completion_status                          NOT NULL DEFAULT 'UNKNOWN',
    actor_type                     d_actor_type                                 NULL,
    completion_method              d_company_deadline_states_completion_method  NULL,
    confirmed_at                   timestamptz                                  NULL,
    basis_refs_json                jsonb                                        NULL CHECK (jsonb_typeof(basis_refs_json) = 'array'),
    updated_at                     timestamptz                                  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    actor_ref                      text                                         NULL CHECK (actor_ref IS NULL OR btrim(actor_ref) <> ''),
    CONSTRAINT pk_company_deadline_states PRIMARY KEY (id),
    UNIQUE (company_id, opportunity_deadline_id),
    CHECK (actor_type IS DISTINCT FROM 'USER' OR (completed_by_user_id IS NOT NULL AND confirmed_at IS NOT NULL)),
    CHECK ((completion_status <> 'DONE'
        OR (actor_type IS NOT NULL AND actor_ref IS NOT NULL AND btrim(actor_ref) <> ''
            AND confirmed_at IS NOT NULL AND completion_method IS NOT NULL)) IS TRUE),
    CHECK (actor_type IS DISTINCT FROM 'SYSTEM' OR completed_by_user_id IS NULL),
    CHECK ((actor_type IS DISTINCT FROM 'USER' OR actor_ref = completed_by_user_id::text) IS TRUE),
    CHECK ((completion_status <> 'DONE' OR actor_type <> 'SYSTEM'
        OR (basis_refs_json IS NOT NULL AND jsonb_array_length(basis_refs_json) > 0)) IS TRUE)
);

CREATE INDEX ix_company_deadline_states_opportunity_deadline
    ON company_deadline_states (opportunity_deadline_id);
CREATE INDEX ix_company_deadline_states_completed_by_user
    ON company_deadline_states (completed_by_user_id) WHERE completed_by_user_id IS NOT NULL;
CREATE INDEX ix_company_deadline_states_application_checklist_item
    ON company_deadline_states (application_checklist_item_id) WHERE application_checklist_item_id IS NOT NULL;

-- ---------------------------------------------------------------------------
-- 143 application_checklist_verifications — 전체 제출 항목 확인(추가 전용)
-- ---------------------------------------------------------------------------
CREATE TABLE application_checklist_verifications (
    id                           uuid        NOT NULL,
    created_at                   timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    application_checklist_id     uuid        NOT NULL,
    opportunity_revision_id      uuid        NOT NULL,
    verified_by_user_id          uuid        NOT NULL,
    verified_at                  timestamptz NOT NULL,
    no_required_items_confirmed  boolean     NOT NULL,
    required_item_count          integer     NOT NULL CHECK (required_item_count >= 0),
    item_set_hash                text        NOT NULL,
    idempotency_key              text        NOT NULL,
    hash_schema_version          text        NOT NULL CHECK (hash_schema_version = 'acl-item-set-v1'),
    verification_sequence        bigint      NOT NULL CHECK (verification_sequence > 0),
    CONSTRAINT pk_application_checklist_verifications PRIMARY KEY (id),
    UNIQUE (application_checklist_id, idempotency_key),
    UNIQUE (application_checklist_id, verification_sequence),
    CHECK (required_item_count <> 0 OR no_required_items_confirmed),
    CHECK (item_set_hash ~ '^[0-9a-f]{64}$')
);

CREATE INDEX ix_acl_ver_latest
    ON application_checklist_verifications (application_checklist_id, opportunity_revision_id, verified_at DESC);

-- ---------------------------------------------------------------------------
-- 150 preparation_status_events — 준비 시작·중단·재개·완료·재열기 이력(추가 전용)
-- ---------------------------------------------------------------------------
CREATE TABLE preparation_status_events (
    id                        uuid         NOT NULL,
    application_checklist_id  uuid         NOT NULL,
    event_sequence            bigint       NOT NULL CHECK (event_sequence > 0),
    event_type                text         NOT NULL CHECK (event_type IN ('START', 'STOP', 'RESUME', 'COMPLETE', 'REOPEN', 'BASELINE_IMPORT')),
    before_status             text         NULL CHECK (before_status IN ('IN_PROGRESS', 'COMPLETED', 'STOPPED')),
    after_status              text         NOT NULL CHECK (after_status IN ('IN_PROGRESS', 'COMPLETED', 'STOPPED')),
    actor_type                d_actor_type NOT NULL,
    changed_by_user_id        uuid         NULL,
    actor_ref                 text         NOT NULL CHECK (btrim(actor_ref) <> ''),
    reason_code               text         NOT NULL CHECK (btrim(reason_code) <> ''),
    opportunity_revision_id   uuid         NOT NULL,
    idempotency_key           text         NOT NULL CHECK (btrim(idempotency_key) <> ''),
    occurred_at               timestamptz  NOT NULL,
    created_at                timestamptz  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_preparation_status_events PRIMARY KEY (id),
    UNIQUE (application_checklist_id, event_sequence),
    UNIQUE (application_checklist_id, idempotency_key),
    CHECK ((actor_type = 'USER' AND changed_by_user_id IS NOT NULL AND actor_ref = changed_by_user_id::text)
        OR (actor_type = 'SYSTEM' AND changed_by_user_id IS NULL)),
    CHECK ((event_type IN ('START', 'BASELINE_IMPORT')) = (before_status IS NULL))
);

CREATE INDEX ix_prep_events_actor
    ON preparation_status_events (changed_by_user_id, occurred_at DESC) WHERE changed_by_user_id IS NOT NULL;

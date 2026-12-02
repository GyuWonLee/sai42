-- BE1 기업 프로필 테이블 (ERD v4 2026-10-27: 050·051·052·053·054·055·056)
-- 확정 프로필 불변·최종화(sp_finalize_profile)·확정 후 하위 변경 금지·같은 기업 소속 검사·data_basis 일치는
-- 합의 3번에 따라 서비스 코드로 구현한다(docs/backend/service-rules.md).
-- 053·055·056은 BE3 101·110·105가 참조한다.
-- 050.company_document_value_review_id → 079 FK는 문서 테이블(075~080) 생성 시 등록한다. 컬럼·CHECK·인덱스는 지금 만든다.

-- BE1 업무 사전(ERD 2.4.6)
CREATE DOMAIN d_resolved_profile_values_resolution_method AS text
    CHECK (VALUE IN ('SINGLE_SOURCE', 'SOURCE_PRIORITY', 'LATEST_OBSERVATION', 'USER_SUPPLEMENT', 'MANUAL_REVIEW'));

CREATE DOMAIN d_resolved_profile_values_resolution_status AS text
    CHECK (VALUE IN ('RESOLVED', 'CONFLICT', 'INSUFFICIENT'));

CREATE DOMAIN d_resolved_profile_value_sources_input_role AS text
    CHECK (VALUE IN ('PRIMARY', 'SUPPORTING', 'CONFLICTING'));

CREATE DOMAIN d_company_evidence_evidence_type AS text
    CHECK (VALUE IN ('PROJECT_EXPERIENCE', 'CERTIFICATE', 'FINANCIAL', 'WORKFORCE', 'PATENT', 'REGISTRATION', 'OTHER'));

CREATE DOMAIN d_company_evidence_availability_status AS text
    CHECK (VALUE IN ('AVAILABLE', 'EXPIRED', 'WITHDRAWN', 'SOURCE_DELETED'));

CREATE DOMAIN d_company_profile_revision_evidence_evidence_role AS text
    CHECK (VALUE IN ('ELIGIBILITY', 'TASK_FIT', 'EVALUATION', 'GENERAL'));


-- 053 프로필 특징 JSON 봉투 검사. 세부 구조(items[].feature_id 유일 등)는 Java DTO에서 검증한다.
CREATE FUNCTION fn_check_features_json(doc jsonb) RETURNS boolean
    LANGUAGE sql
    IMMUTABLE
    STRICT
    PARALLEL SAFE
AS
$$
SELECT jsonb_typeof(doc) = 'object'
           AND jsonb_typeof(doc -> 'schema_version') IS NOT DISTINCT FROM 'number'
           AND doc ->> 'schema_version' = '1'
$$;


-- 050 사용자 보완값. 수정·삭제는 item_id를 유지하고 item_version을 올린 새 행으로 남긴다(서비스 규칙).
CREATE TABLE user_supplements
(
    id                               uuid                  NOT NULL,
    created_at                       timestamptz           NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id                       uuid                  NOT NULL,
    author_user_id                   uuid                  NOT NULL,
    field_code                       text                  NOT NULL,
    value_json                       jsonb                 NOT NULL,
    value_raw                        text                  NULL,
    unit                             text                  NULL,
    basis_date                       date                  NULL,
    scope_json                       jsonb                 NOT NULL,
    supplement_type                  text                  NOT NULL,
    verification_status              d_verification_status NOT NULL,
    submitted_at                     timestamptz           NOT NULL,
    valid_until                      timestamptz           NULL,
    supersedes_ref                   uuid                  NULL,
    company_document_value_review_id uuid                  NULL,
    item_id                          uuid                  NOT NULL,
    item_version                     bigint                NOT NULL,
    item_status                      text                  NOT NULL,
    CONSTRAINT pk_user_supplements PRIMARY KEY (id),
    -- 055 company_evidence의 복합 FK 대상
    CONSTRAINT uq_user_supplements_id_company UNIQUE (id, company_id),
    CONSTRAINT uq_user_supplements_item_version UNIQUE (company_id, item_id, item_version),
    CONSTRAINT ck_user_supplements_field_code CHECK (btrim(field_code) <> ''),
    -- 값 컬럼: 스칼라·배열·객체 허용
    CONSTRAINT ck_user_supplements_value_json CHECK (jsonb_typeof(value_json) <> 'null'),
    CONSTRAINT ck_user_supplements_scope_object CHECK (jsonb_typeof(scope_json) = 'object'),
    CONSTRAINT ck_user_supplements_supplement_type CHECK (supplement_type IN ('DIRECT_INPUT', 'DOCUMENT_REVIEW')),
    CONSTRAINT ck_user_supplements_item_version CHECK (item_version > 0),
    CONSTRAINT ck_user_supplements_item_status CHECK (item_status IN ('ACTIVE', 'DELETED')),
    CONSTRAINT ck_user_supplements_not_self_superseding CHECK (supersedes_ref IS NULL OR supersedes_ref <> id),
    -- 문서 검수 보완값만 검수 결과를 가리킨다
    CONSTRAINT ck_user_supplements_document_review CHECK ((supplement_type = 'DOCUMENT_REVIEW')
        = (company_document_value_review_id IS NOT NULL))
);

CREATE INDEX ix_user_supplements_company ON user_supplements (company_id);
CREATE INDEX ix_user_supplements_author_user ON user_supplements (author_user_id);
CREATE INDEX ix_user_supplements_company_document_value_review ON user_supplements (company_document_value_review_id)
    WHERE company_document_value_review_id IS NOT NULL;
CREATE INDEX ix_user_supplements_supersedes ON user_supplements (supersedes_ref)
    WHERE supersedes_ref IS NOT NULL;


-- 051 출처를 합쳐 정한 대표값. finalized_at 이후 변경 금지(서비스 규칙).
CREATE TABLE resolved_profile_values
(
    id                        uuid                                        NOT NULL,
    created_at                timestamptz                                 NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id                uuid                                        NOT NULL,
    field_code                text                                        NOT NULL,
    value_json                jsonb                                       NOT NULL,
    unit                      text                                        NULL,
    basis_date                date                                        NULL,
    scope_json                jsonb                                       NOT NULL,
    resolution_method         d_resolved_profile_values_resolution_method NOT NULL,
    resolution_policy_version text                                        NOT NULL,
    normalization_version     text                                        NOT NULL,
    resolution_reason         text                                        NOT NULL,
    resolution_status         d_resolved_profile_values_resolution_status NOT NULL,
    value_hash                text                                        NOT NULL,
    finalized_at              timestamptz                                 NULL,
    data_basis                d_data_basis                                NOT NULL,
    CONSTRAINT pk_resolved_profile_values PRIMARY KEY (id),
    CONSTRAINT ck_resolved_values_field_code CHECK (btrim(field_code) <> ''),
    CONSTRAINT ck_resolved_values_value_json CHECK (jsonb_typeof(value_json) <> 'null'),
    CONSTRAINT ck_resolved_values_scope_object CHECK (jsonb_typeof(scope_json) = 'object'),
    CONSTRAINT ck_resolved_values_policy_version CHECK (btrim(resolution_policy_version) <> ''),
    CONSTRAINT ck_resolved_values_normalization_version CHECK (btrim(normalization_version) <> ''),
    CONSTRAINT ck_resolved_values_reason CHECK (btrim(resolution_reason) <> ''),
    CONSTRAINT ck_resolved_values_hash CHECK (btrim(value_hash) <> '')
);

CREATE INDEX ix_resolved_profile_values_company ON resolved_profile_values (company_id);


-- 052 대표값의 근거 출처(관측 또는 보완값 중 정확히 하나)
CREATE TABLE resolved_profile_value_sources
(
    id                        uuid                                        NOT NULL,
    created_at                timestamptz                                 NOT NULL DEFAULT CURRENT_TIMESTAMP,
    resolved_profile_value_id uuid                                        NOT NULL,
    source_observation_id     uuid                                        NULL,
    user_supplement_id        uuid                                        NULL,
    input_role                d_resolved_profile_value_sources_input_role NOT NULL,
    source_order              integer                                     NOT NULL,
    transform_rule            text                                        NULL,
    contribution_json         jsonb                                       NULL,
    CONSTRAINT pk_resolved_profile_value_sources PRIMARY KEY (id),
    CONSTRAINT ck_value_sources_one_input CHECK (num_nonnulls(source_observation_id, user_supplement_id) = 1),
    CONSTRAINT ck_value_sources_order CHECK (source_order >= 0),
    CONSTRAINT ck_value_sources_contribution_object CHECK (jsonb_typeof(contribution_json) = 'object')
);

CREATE UNIQUE INDEX uqx_resolved_profile_value_sources_observation
    ON resolved_profile_value_sources (resolved_profile_value_id, source_observation_id, input_role)
    WHERE source_observation_id IS NOT NULL;
CREATE UNIQUE INDEX uqx_resolved_profile_value_sources_supplement
    ON resolved_profile_value_sources (resolved_profile_value_id, user_supplement_id, input_role)
    WHERE user_supplement_id IS NOT NULL;
CREATE INDEX ix_resolved_profile_value_sources_source_observation
    ON resolved_profile_value_sources (source_observation_id) WHERE source_observation_id IS NOT NULL;
CREATE INDEX ix_resolved_profile_value_sources_user_supplement
    ON resolved_profile_value_sources (user_supplement_id) WHERE user_supplement_id IS NOT NULL;


-- 053 기업 프로필 버전. DRAFT→FINALIZED는 최종화 서비스만, FINALIZED 후 변경 금지(서비스 규칙).
CREATE TABLE company_profile_revisions
(
    id                        uuid              NOT NULL,
    created_at                timestamptz       NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id                uuid              NOT NULL,
    revision_no               bigint            NOT NULL,
    schema_version            text              NOT NULL,
    profile_status            d_revision_status NOT NULL,
    profile_hash              text              NOT NULL,
    features_json             jsonb             NOT NULL,
    frozen_inputs_json        jsonb             NOT NULL,
    generation_policy_version text              NOT NULL,
    model_version             text              NULL,
    basis_at                  timestamptz       NOT NULL,
    finalized_at              timestamptz       NULL,
    change_reason             text              NOT NULL,
    data_basis                d_data_basis      NOT NULL,
    CONSTRAINT pk_company_profile_revisions PRIMARY KEY (id),
    CONSTRAINT uq_company_profile_revisions_no UNIQUE (company_id, revision_no),
    CONSTRAINT ck_profile_rev_no CHECK (revision_no > 0),
    CONSTRAINT ck_profile_rev_schema_version CHECK (btrim(schema_version) <> ''),
    CONSTRAINT ck_profile_rev_hash CHECK (btrim(profile_hash) <> ''),
    CONSTRAINT ck_profile_rev_features_object CHECK (jsonb_typeof(features_json) = 'object'),
    CONSTRAINT ck_profile_rev_features CHECK (fn_check_features_json(features_json) IS TRUE),
    CONSTRAINT ck_profile_rev_features_keys CHECK ((features_json ? 'schema_version')
        AND (features_json ? 'collection_state')),
    CONSTRAINT ck_profile_rev_frozen_inputs_object CHECK (jsonb_typeof(frozen_inputs_json) = 'object'),
    CONSTRAINT ck_profile_rev_policy_version CHECK (btrim(generation_policy_version) <> ''),
    CONSTRAINT ck_profile_rev_change_reason CHECK (btrim(change_reason) <> ''),
    CONSTRAINT ck_profile_rev_finalized_at CHECK (profile_status <> 'FINALIZED' OR finalized_at IS NOT NULL)
);

CREATE INDEX ix_profile_rev_latest ON company_profile_revisions (company_id, revision_no DESC)
    WHERE profile_status = 'FINALIZED';


-- 054 프로필 버전에 들어간 대표값. scope_key는 연결된 051 scope_json의 fn_scope_key와 같다(서비스 규칙).
CREATE TABLE company_profile_revision_values
(
    created_at                  timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_profile_revision_id uuid        NOT NULL,
    resolved_profile_value_id   uuid        NOT NULL,
    field_code                  text        NOT NULL,
    scope_key                   text        NOT NULL,
    display_order               integer     NOT NULL,
    CONSTRAINT pk_company_profile_revision_values PRIMARY KEY (company_profile_revision_id, field_code, scope_key),
    CONSTRAINT ck_profile_rev_values_field_code CHECK (btrim(field_code) <> ''),
    CONSTRAINT ck_profile_rev_values_scope_key CHECK (btrim(scope_key) <> ''),
    CONSTRAINT ck_profile_rev_values_display_order CHECK (display_order >= 0)
);

CREATE INDEX ix_company_profile_revision_values_resolved_profile_value
    ON company_profile_revision_values (resolved_profile_value_id);


-- 055 기업 근거(관측 또는 보완값 중 정확히 하나에서 나온다)
CREATE TABLE company_evidence
(
    id                    uuid                                   NOT NULL,
    created_at            timestamptz                            NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id            uuid                                   NOT NULL,
    source_observation_id uuid                                   NULL,
    user_supplement_id    uuid                                   NULL,
    evidence_type         d_company_evidence_evidence_type       NOT NULL,
    title                 text                                   NOT NULL,
    summary_text          text                                   NULL,
    structured_value_json jsonb                                  NOT NULL,
    basis_date            date                                   NULL,
    valid_from            timestamptz                            NULL,
    valid_until           timestamptz                            NULL,
    verification_status   d_verification_status                  NOT NULL,
    content_hash          text                                   NOT NULL,
    availability_status   d_company_evidence_availability_status NOT NULL,
    CONSTRAINT pk_company_evidence PRIMARY KEY (id),
    CONSTRAINT ck_company_evidence_title CHECK (btrim(title) <> ''),
    CONSTRAINT ck_company_evidence_structured_object CHECK (jsonb_typeof(structured_value_json) = 'object'),
    CONSTRAINT ck_company_evidence_hash CHECK (btrim(content_hash) <> ''),
    CONSTRAINT ck_company_evidence_one_source CHECK (num_nonnulls(source_observation_id, user_supplement_id) = 1),
    CONSTRAINT ck_company_evidence_valid_period CHECK (valid_from IS NULL OR valid_until IS NULL
        OR valid_from <= valid_until)
);

CREATE INDEX ix_company_evidence_company_type ON company_evidence (company_id, evidence_type, created_at DESC);
CREATE INDEX ix_company_evidence_source_observation ON company_evidence (source_observation_id)
    WHERE source_observation_id IS NOT NULL;
CREATE INDEX ix_company_evidence_user_supplement ON company_evidence (user_supplement_id)
    WHERE user_supplement_id IS NOT NULL;


-- 056 프로필 버전에 포함된 근거. BE3 105 analysis_evidence_links가 이 ID를 저장한다.
CREATE TABLE company_profile_revision_evidence
(
    id                          uuid                                              NOT NULL,
    created_at                  timestamptz                                       NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_profile_revision_id uuid                                              NOT NULL,
    company_evidence_id         uuid                                              NOT NULL,
    evidence_role               d_company_profile_revision_evidence_evidence_role NOT NULL,
    included_reason             text                                              NOT NULL,
    evidence_hash               text                                              NOT NULL,
    CONSTRAINT pk_company_profile_revision_evidence PRIMARY KEY (id),
    CONSTRAINT uq_profile_rev_evidence UNIQUE (company_profile_revision_id, company_evidence_id),
    CONSTRAINT ck_profile_rev_evidence_reason CHECK (btrim(included_reason) <> ''),
    CONSTRAINT ck_profile_rev_evidence_hash CHECK (btrim(evidence_hash) <> '')
);

CREATE INDEX ix_company_profile_revision_evidence_company_evidence
    ON company_profile_revision_evidence (company_evidence_id);


-- FK(ERD 6.1: 테이블을 먼저 만든 뒤 등록). 모두 ON DELETE/UPDATE RESTRICT.
ALTER TABLE user_supplements
    ADD CONSTRAINT fk_user_supplements_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_user_supplements_author FOREIGN KEY (author_user_id)
        REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_user_supplements_supersedes FOREIGN KEY (supersedes_ref)
        REFERENCES user_supplements (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE resolved_profile_values
    ADD CONSTRAINT fk_resolved_values_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE resolved_profile_value_sources
    ADD CONSTRAINT fk_value_sources_resolved_value FOREIGN KEY (resolved_profile_value_id)
        REFERENCES resolved_profile_values (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_value_sources_observation FOREIGN KEY (source_observation_id)
        REFERENCES source_observations (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_value_sources_supplement FOREIGN KEY (user_supplement_id)
        REFERENCES user_supplements (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_profile_revisions
    ADD CONSTRAINT fk_profile_rev_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_profile_revision_values
    ADD CONSTRAINT fk_profile_rev_values_revision FOREIGN KEY (company_profile_revision_id)
        REFERENCES company_profile_revisions (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_profile_rev_values_resolved_value FOREIGN KEY (resolved_profile_value_id)
        REFERENCES resolved_profile_values (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 보완값 근거는 같은 기업의 보완값만 가리킨다(복합 FK). 단일 FK는 두지 않는다.
ALTER TABLE company_evidence
    ADD CONSTRAINT fk_company_evidence_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_company_evidence_observation FOREIGN KEY (source_observation_id)
        REFERENCES source_observations (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_company_evidence_supplement FOREIGN KEY (user_supplement_id, company_id)
        REFERENCES user_supplements (id, company_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_profile_revision_evidence
    ADD CONSTRAINT fk_profile_rev_evidence_revision FOREIGN KEY (company_profile_revision_id)
        REFERENCES company_profile_revisions (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_profile_rev_evidence_evidence FOREIGN KEY (company_evidence_id)
        REFERENCES company_evidence (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

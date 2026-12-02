-- BE1 기업 수집 테이블 (ERD v4 2026-10-27: 001·044·045·046·047·048·049)
-- 상태 전이·불변성·소속 검사는 합의 3번에 따라 서비스 코드로 구현하고(docs/backend/service-rules.md),
-- DB에는 컬럼·CHECK·UNIQUE·부분 UNIQUE·FK·인덱스로 마지막 방어를 둔다.
-- 047은 BE1 기업 수집(COMPANY)과 BE2 공고 수집(NOTICE)이 함께 쓴다(BE2 합의).
-- 미뤄둔 FK 041 api_call → 047을 여기서 등록한다.

-- BE1 업무 사전(ERD 2.4.6)
CREATE DOMAIN d_company_verifications_verification_type AS text
    CHECK (VALUE IN ('BUSINESS_STATUS'));

-- 잠정: 원천 응답 검증 후 매핑 확정. 바뀌면 DOMAIN CHECK만 교체한다.
CREATE DOMAIN d_company_external_identifiers_identifier_type AS text
    CHECK (VALUE IN ('BUSINESS_REGISTRATION_NO', 'CORPORATE_REGISTRATION_NO', 'DART_CORP_CODE', 'G2B_VENDOR_NO',
                     'KIPRIS_APPLICANT_CODE'));

CREATE DOMAIN d_company_source_connections_connection_status AS text
    CHECK (VALUE IN ('ACTIVE', 'NOT_APPLICABLE', 'DISABLED', 'ERROR'));

CREATE DOMAIN d_external_api_sync_jobs_job_type AS text
    CHECK (VALUE IN ('COMPANY', 'NOTICE'));

CREATE DOMAIN d_company_match_candidates_candidate_type AS text
    CHECK (VALUE IN ('DART_CORPORATION', 'PROCUREMENT_VENDOR', 'PATENT_APPLICANT', 'NTIS_ORGANIZATION'));

-- 제안 상태(값은 ERD에 있음). 바뀌면 DOMAIN CHECK만 교체한다.
CREATE DOMAIN d_value_status AS text
    CHECK (VALUE IN ('PRESENT', 'NOT_PROVIDED', 'MASKED', 'UNKNOWN'));


-- 047 수집 JSON 봉투 검사. BE1 전용 JSON 함수는 DB에서 객체·schema_version만 확인하고
-- 필수 키·타입·모드별 규칙은 각 담당 Java DTO에서 검증한다(COMPANY는 BE1, NOTICE는 BE2).
-- CHECK 함수를 나중에 바꿔도 PostgreSQL은 기존 행을 다시 검사하지 않으므로 DB 함수는 바뀌지 않을 봉투만 둔다.
CREATE FUNCTION fn_check_collection_envelope_json(doc jsonb) RETURNS boolean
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

CREATE FUNCTION fn_check_collection_checkpoint_json(doc jsonb) RETURNS boolean
    LANGUAGE sql
    IMMUTABLE
    STRICT
    PARALLEL SAFE
AS
$$
SELECT fn_check_collection_envelope_json(doc)
$$;

CREATE FUNCTION fn_check_collection_criteria_json(doc jsonb) RETURNS boolean
    LANGUAGE sql
    IMMUTABLE
    STRICT
    PARALLEL SAFE
AS
$$
SELECT fn_check_collection_envelope_json(doc)
$$;

CREATE FUNCTION fn_check_collection_evidence_json(doc jsonb) RETURNS boolean
    LANGUAGE sql
    IMMUTABLE
    STRICT
    PARALLEL SAFE
AS
$$
SELECT fn_check_collection_envelope_json(doc)
$$;


-- scope_json 정규화 키. 049 생성 열과 054 검증에 쓴다.
-- jsonb 텍스트는 키 순서·공백이 정리돼 있어 같은 내용이면 같은 값이 나온다. 그 UTF-8 바이트의 SHA-256 hex.
-- 숫자 표기(1과 1.0)는 jsonb가 구분하므로 다른 키가 된다. 호출자는 scope 값을 DTO로 정규화해 저장한다.
CREATE FUNCTION fn_scope_key(scope_json jsonb) RETURNS text
    LANGUAGE plpgsql
    IMMUTABLE
    STRICT
    PARALLEL SAFE
AS
$$
BEGIN
    RETURN encode(sha256(convert_to(scope_json::text, 'UTF8')), 'hex');
END;
$$;


-- 001 DART 고유번호 색인(사업자번호 → corp_code 찾기용)
CREATE TABLE dart_corporation_index
(
    id                     uuid        NOT NULL,
    created_at             timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    corp_code              text        NOT NULL,
    corp_name              text        NOT NULL,
    corp_eng_name          text        NULL,
    stock_code             text        NULL,
    provider_modified_date date        NULL,
    indexed_at             timestamptz NOT NULL,
    index_version          text        NOT NULL,
    CONSTRAINT pk_dart_corporation_index PRIMARY KEY (id),
    CONSTRAINT uq_dart_corporation_index_corp_code UNIQUE (corp_code),
    CONSTRAINT ck_dart_corp_index_corp_code CHECK (btrim(corp_code) <> ''),
    CONSTRAINT ck_dart_corp_index_corp_name CHECK (btrim(corp_name) <> ''),
    CONSTRAINT ck_dart_corp_index_index_version CHECK (btrim(index_version) <> '')
);


-- 044 국세청 사업자 상태 확인 결과
CREATE TABLE company_verifications
(
    id                    uuid                                      NOT NULL,
    created_at            timestamptz                               NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id            uuid                                      NOT NULL,
    verification_type     d_company_verifications_verification_type NOT NULL,
    verification_status   d_verification_status                     NOT NULL,
    business_status_code  text                                      NULL,
    business_status_name  text                                      NULL,
    tax_type_code         text                                      NULL,
    tax_type_name         text                                      NULL,
    closed_date           date                                      NULL,
    tax_type_changed_date date                                      NULL,
    checked_at            timestamptz                               NOT NULL,
    reason_text           text                                      NULL,
    api_call_id           uuid                                      NOT NULL,
    record_locator        text                                      NOT NULL,
    source_ref_json       jsonb                                     NOT NULL,
    CONSTRAINT pk_company_verifications PRIMARY KEY (id),
    CONSTRAINT uq_company_verifications_source UNIQUE (api_call_id, record_locator, verification_type),
    -- 098 company_business_status_details의 복합 FK 대상
    CONSTRAINT uq_company_verifications_id_company UNIQUE (id, company_id),
    CONSTRAINT ck_company_verifications_record_locator CHECK (btrim(record_locator) <> ''),
    CONSTRAINT ck_company_verifications_source_ref_object CHECK (jsonb_typeof(source_ref_json) = 'object'),
    CONSTRAINT ck_company_verifications_source_ref CHECK (fn_check_source_ref_json(source_ref_json) IS TRUE)
);

-- ix_company_verifications_api_call은 ERD상 보류(응답 GC 활성화 시 생성)
CREATE INDEX ix_company_verifications_current
    ON company_verifications (company_id, verification_type, checked_at DESC);


-- 045 기업 외부 식별자(DART 코드·조달업체번호 등)
CREATE TABLE company_external_identifiers
(
    id                  uuid                                           NOT NULL,
    created_at          timestamptz                                    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id          uuid                                           NOT NULL,
    source_system       text                                           NOT NULL,
    identifier_type     d_company_external_identifiers_identifier_type NOT NULL,
    identifier_value    text                                           NOT NULL,
    verification_status d_verification_status                          NOT NULL,
    valid_from          timestamptz                                    NULL,
    valid_to            timestamptz                                    NULL,
    source_refs_json    jsonb                                          NOT NULL,
    CONSTRAINT pk_company_external_identifiers PRIMARY KEY (id),
    CONSTRAINT ck_company_ext_ids_source_system CHECK (btrim(source_system) <> ''),
    CONSTRAINT ck_company_ext_ids_identifier_value CHECK (btrim(identifier_value) <> ''),
    CONSTRAINT ck_company_ext_ids_source_refs_array CHECK (jsonb_typeof(source_refs_json) = 'array')
);

-- 확인된 식별자는 원천·종류·값마다 한 기업에만 속한다.
CREATE UNIQUE INDEX uqx_company_external_identifiers_verified
    ON company_external_identifiers (source_system, identifier_type, identifier_value)
    WHERE verification_status = 'VERIFIED';
CREATE INDEX ix_company_external_identifiers_company ON company_external_identifiers (company_id);


-- 046 기업별 원천 연결 상태
CREATE TABLE company_source_connections
(
    id                    uuid                                           NOT NULL,
    created_at            timestamptz                                    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id            uuid                                           NOT NULL,
    source_system         text                                           NOT NULL,
    domain_code           text                                           NOT NULL,
    connection_status     d_company_source_connections_connection_status NOT NULL,
    collection_scope_json jsonb                                          NOT NULL,
    last_success_at       timestamptz                                    NULL,
    last_attempt_at       timestamptz                                    NULL,
    refresh_after         timestamptz                                    NULL,
    last_error_code       text                                           NULL,
    updated_at            timestamptz                                    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_company_source_connections PRIMARY KEY (id),
    CONSTRAINT uq_company_source_connections UNIQUE (company_id, source_system, domain_code),
    CONSTRAINT ck_company_source_conn_source_system CHECK (btrim(source_system) <> ''),
    CONSTRAINT ck_company_source_conn_domain_code CHECK (btrim(domain_code) <> ''),
    CONSTRAINT ck_company_source_conn_scope_object CHECK (jsonb_typeof(collection_scope_json) = 'object')
);


-- 047 외부 API 수집 작업 큐. 선점은 FOR UPDATE SKIP LOCKED + lease_token, 기록은 lease_token 일치 시에만(서비스).
CREATE TABLE external_api_sync_jobs
(
    id                           uuid                              NOT NULL,
    created_at                   timestamptz                       NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_source_connection_id uuid                              NULL,
    job_type                     d_external_api_sync_jobs_job_type NOT NULL,
    source_system                text                              NOT NULL,
    domain_code                  text                              NOT NULL,
    scope_json                   jsonb                             NOT NULL,
    idempotency_key              text                              NOT NULL,
    job_status                   d_job_status                      NOT NULL,
    attempt_count                integer                           NOT NULL,
    max_attempts                 integer                           NOT NULL,
    requested_at                 timestamptz                       NOT NULL,
    started_at                   timestamptz                       NULL,
    completed_at                 timestamptz                       NULL,
    next_retry_at                timestamptz                       NULL,
    lease_owner                  text                              NULL,
    lease_expires_at             timestamptz                       NULL,
    collection_complete          boolean                           NOT NULL,
    error_code                   text                              NULL,
    error_message                text                              NULL,
    updated_at                   timestamptz                       NOT NULL DEFAULT CURRENT_TIMESTAMP,
    checkpoint_json              jsonb                             NOT NULL,
    completion_criteria_json     jsonb                             NOT NULL,
    completion_evidence_json     jsonb                             NULL,
    lease_token                  uuid                              NULL,
    CONSTRAINT pk_external_api_sync_jobs PRIMARY KEY (id),
    CONSTRAINT uq_external_api_sync_jobs_idempotency_key UNIQUE (idempotency_key),
    CONSTRAINT ck_sync_jobs_source_system CHECK (btrim(source_system) <> ''),
    CONSTRAINT ck_sync_jobs_domain_code CHECK (btrim(domain_code) <> ''),
    CONSTRAINT ck_sync_jobs_scope_object CHECK (jsonb_typeof(scope_json) = 'object'),
    CONSTRAINT ck_sync_jobs_idempotency_key CHECK (btrim(idempotency_key) <> ''),
    CONSTRAINT ck_sync_jobs_attempt_count CHECK (attempt_count >= 0),
    CONSTRAINT ck_sync_jobs_max_attempts CHECK (max_attempts > 0),
    CONSTRAINT ck_sync_jobs_checkpoint_object CHECK (jsonb_typeof(checkpoint_json) = 'object'),
    CONSTRAINT ck_sync_jobs_checkpoint CHECK (fn_check_collection_checkpoint_json(checkpoint_json) IS TRUE),
    CONSTRAINT ck_sync_jobs_criteria_object CHECK (jsonb_typeof(completion_criteria_json) = 'object'),
    CONSTRAINT ck_sync_jobs_criteria CHECK (fn_check_collection_criteria_json(completion_criteria_json) IS TRUE),
    CONSTRAINT ck_sync_jobs_evidence CHECK (completion_evidence_json IS NULL
        OR fn_check_collection_evidence_json(completion_evidence_json) IS TRUE),
    -- COMPANY는 기업 원천 연결 필수, NOTICE는 연결 없음
    CONSTRAINT ck_sync_jobs_company_connection CHECK (job_type <> 'COMPANY' OR company_source_connection_id IS NOT NULL),
    CONSTRAINT ck_sync_jobs_notice_no_connection CHECK (job_type <> 'NOTICE' OR company_source_connection_id IS NULL),
    -- 점유 필드(owner·token·만료)는 함께 있거나 함께 없다
    CONSTRAINT ck_sync_jobs_lease_owner CHECK ((lease_owner IS NULL) = (lease_expires_at IS NULL)),
    CONSTRAINT ck_sync_jobs_lease_token CHECK ((lease_token IS NULL) = (lease_expires_at IS NULL)),
    CONSTRAINT ck_sync_jobs_started_before_completed CHECK (started_at IS NULL OR completed_at IS NULL
        OR started_at <= completed_at),
    CONSTRAINT ck_sync_jobs_requested_before_completed CHECK (completed_at IS NULL OR requested_at <= completed_at),
    -- 시작된 시도 수 기준
    CONSTRAINT ck_sync_jobs_attempts_within_max CHECK (attempt_count <= max_attempts),
    CONSTRAINT ck_sync_jobs_succeeded_complete CHECK (job_status <> 'SUCCEEDED' OR collection_complete),
    CONSTRAINT ck_sync_jobs_complete_has_evidence CHECK (NOT collection_complete
        OR (job_status = 'SUCCEEDED' AND completion_evidence_json IS NOT NULL))
);

CREATE INDEX ix_sync_jobs_queue ON external_api_sync_jobs (job_status, next_retry_at)
    WHERE job_status IN ('QUEUED', 'FAILED');
CREATE INDEX ix_sync_jobs_lease ON external_api_sync_jobs (lease_expires_at)
    WHERE lease_owner IS NOT NULL;
CREATE INDEX ix_sync_jobs_connection ON external_api_sync_jobs (company_source_connection_id, requested_at DESC)
    WHERE company_source_connection_id IS NOT NULL;


-- 048 원천 후보 매칭(예: DART 동명 법인 여러 개)
CREATE TABLE company_match_candidates
(
    id                         uuid                                      NOT NULL,
    created_at                 timestamptz                               NOT NULL DEFAULT CURRENT_TIMESTAMP,
    api_call_id                uuid                                      NOT NULL,
    company_id                 uuid                                      NOT NULL,
    source_system              text                                      NOT NULL,
    candidate_type             d_company_match_candidates_candidate_type NOT NULL,
    candidate_business_key     text                                      NOT NULL,
    candidate_name             text                                      NOT NULL,
    candidate_identifiers_json jsonb                                     NOT NULL,
    match_score                numeric(6, 5)                             NULL,
    match_basis_json           jsonb                                     NOT NULL,
    review_status              d_review_status                           NOT NULL,
    reviewed_by_ref            text                                      NULL,
    reviewed_at                timestamptz                               NULL,
    decision_reason            text                                      NULL,
    source_business_key        text                                      NULL,
    record_locator             text                                      NOT NULL,
    source_ref_json            jsonb                                     NOT NULL,
    updated_at                 timestamptz                               NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_company_match_candidates PRIMARY KEY (id),
    CONSTRAINT uq_company_match_candidates
        UNIQUE (company_id, api_call_id, record_locator, candidate_type, candidate_business_key),
    CONSTRAINT ck_match_cand_source_system CHECK (btrim(source_system) <> ''),
    CONSTRAINT ck_match_cand_business_key CHECK (btrim(candidate_business_key) <> ''),
    CONSTRAINT ck_match_cand_name CHECK (btrim(candidate_name) <> ''),
    CONSTRAINT ck_match_cand_identifiers_object CHECK (jsonb_typeof(candidate_identifiers_json) = 'object'),
    CONSTRAINT ck_match_cand_score CHECK (match_score BETWEEN 0 AND 1),
    CONSTRAINT ck_match_cand_basis_object CHECK (jsonb_typeof(match_basis_json) = 'object'),
    CONSTRAINT ck_match_cand_record_locator CHECK (btrim(record_locator) <> ''),
    CONSTRAINT ck_match_cand_source_ref_object CHECK (jsonb_typeof(source_ref_json) = 'object'),
    CONSTRAINT ck_match_cand_source_ref CHECK (fn_check_source_ref_json(source_ref_json) IS TRUE),
    -- 승인·거절은 검토자와 시각을 남긴다
    CONSTRAINT ck_match_cand_reviewed CHECK (review_status NOT IN ('APPROVED', 'REJECTED')
        OR (reviewed_by_ref IS NOT NULL AND reviewed_at IS NOT NULL))
);

CREATE INDEX ix_match_cand_company_status ON company_match_candidates (company_id, review_status);
-- ix_company_match_candidates_api_call은 ERD상 보류(응답 GC 활성화 시 생성)


-- 049 원천 관측값. 1 관측 = 1 행이고 값은 바꾸지 않는다(서비스 규칙).
CREATE TABLE source_observations
(
    id                         uuid                  NOT NULL,
    created_at                 timestamptz           NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id                 uuid                  NULL,
    company_match_candidate_id uuid                  NULL,
    api_call_id                uuid                  NOT NULL,
    field_code                 text                  NOT NULL,
    value_raw                  text                  NULL,
    value_json                 jsonb                 NULL,
    unit                       text                  NULL,
    basis_date                 date                  NULL,
    observed_at                timestamptz           NOT NULL,
    scope_json                 jsonb                 NOT NULL,
    scope_key                  text                  NOT NULL GENERATED ALWAYS AS (fn_scope_key(scope_json)) STORED,
    normalization_version      text                  NOT NULL,
    verification_status        d_verification_status NOT NULL,
    value_status               d_value_status        NOT NULL,
    observation_hash           text                  NOT NULL,
    record_locator             text                  NOT NULL,
    source_ref_json            jsonb                 NOT NULL,
    source_field_path          text                  NOT NULL,
    CONSTRAINT pk_source_observations PRIMARY KEY (id),
    CONSTRAINT uq_source_observations
        UNIQUE (api_call_id, record_locator, source_field_path, field_code, scope_key),
    CONSTRAINT ck_source_obs_field_code CHECK (btrim(field_code) <> ''),
    -- 값 컬럼: 스칼라·배열·객체 허용, JSON null은 금지(값 없음은 SQL NULL + value_status)
    CONSTRAINT ck_source_obs_value_json CHECK (jsonb_typeof(value_json) <> 'null'),
    CONSTRAINT ck_source_obs_scope_object CHECK (jsonb_typeof(scope_json) = 'object'),
    CONSTRAINT ck_source_obs_normalization_version CHECK (btrim(normalization_version) <> ''),
    CONSTRAINT ck_source_obs_hash CHECK (btrim(observation_hash) <> ''),
    CONSTRAINT ck_source_obs_record_locator CHECK (btrim(record_locator) <> ''),
    CONSTRAINT ck_source_obs_source_ref_object CHECK (jsonb_typeof(source_ref_json) = 'object'),
    CONSTRAINT ck_source_obs_source_ref CHECK (fn_check_source_ref_json(source_ref_json) IS TRUE),
    CONSTRAINT ck_source_obs_source_field_path CHECK (btrim(source_field_path) <> ''),
    -- 기업 또는 후보 중 하나 이상에 귀속
    CONSTRAINT ck_source_obs_owner CHECK (num_nonnulls(company_id, company_match_candidate_id) >= 1),
    CONSTRAINT ck_source_obs_present_has_value CHECK (value_status <> 'PRESENT'
        OR (value_raw IS NOT NULL OR value_json IS NOT NULL))
);

CREATE INDEX ix_source_obs_company_field
    ON source_observations (company_id, field_code, basis_date DESC, observed_at DESC)
    WHERE company_id IS NOT NULL;
CREATE INDEX ix_source_obs_candidate ON source_observations (company_match_candidate_id)
    WHERE company_match_candidate_id IS NOT NULL;


-- FK(ERD 6.1: 테이블을 먼저 만든 뒤 등록). 모두 ON DELETE/UPDATE RESTRICT.
ALTER TABLE api_call
    ADD CONSTRAINT fk_api_call_sync_job FOREIGN KEY (external_api_sync_job_id)
        REFERENCES external_api_sync_jobs (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_verifications
    ADD CONSTRAINT fk_company_verifications_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_company_verifications_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_external_identifiers
    ADD CONSTRAINT fk_company_ext_ids_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_source_connections
    ADD CONSTRAINT fk_company_source_conn_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE external_api_sync_jobs
    ADD CONSTRAINT fk_sync_jobs_connection FOREIGN KEY (company_source_connection_id)
        REFERENCES company_source_connections (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_match_candidates
    ADD CONSTRAINT fk_match_cand_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_match_cand_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE source_observations
    ADD CONSTRAINT fk_source_obs_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_source_obs_candidate FOREIGN KEY (company_match_candidate_id)
        REFERENCES company_match_candidates (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_source_obs_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call (id) ON DELETE RESTRICT ON UPDATE RESTRICT;


-- updated_at 갱신 트리거(공통 함수 fn_touch_updated_at 재사용)
CREATE TRIGGER tg_touch_updated_at BEFORE UPDATE ON company_source_connections
    FOR EACH ROW EXECUTE FUNCTION fn_touch_updated_at();
CREATE TRIGGER tg_touch_updated_at BEFORE UPDATE ON external_api_sync_jobs
    FOR EACH ROW EXECUTE FUNCTION fn_touch_updated_at();
CREATE TRIGGER tg_touch_updated_at BEFORE UPDATE ON company_match_candidates
    FOR EACH ROW EXECUTE FUNCTION fn_touch_updated_at();

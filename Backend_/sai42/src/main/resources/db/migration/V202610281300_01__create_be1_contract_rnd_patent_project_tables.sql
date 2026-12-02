-- BE1 계약·R&D·특허·실적 테이블 (ERD v4 2026-10-27: 066~074·089~095·099·100)
-- 같은 기업 소속 검사·070 검증 후 불변·전년도 과제 순환 금지는 합의 3번에 따라 서비스 코드로 구현한다
-- (docs/backend/service-rules.md).
-- 다른 담당 테이블을 참조하는 FK(089.public_organization_id → 023 public_organization, BE2)는
-- 대상 테이블 병합 후 별도 마이그레이션으로 등록한다. 컬럼·인덱스는 지금 만든다.
--
-- 값 목록이 아직 없는 사전(070 company_role, 093 publicity_status, 094 classification_type, 095 relation_type)은
-- 임시로 text 컬럼에 두고 NULL·DEFAULT·UNIQUE는 ERD 그대로 유지한다. 원천 매핑이 확정되면 BE1이 후속
-- 마이그레이션에서 기존 값을 정제한 뒤 DOMAIN으로 바꾼다(ALTER COLUMN TYPE 시 기존 행 전체 검증).
-- 잠정 사전은 DB 제약을 둔 것이지 업무 정책 확정이 아니다. 값이 바뀌면 후속 마이그레이션으로 교체한다.

-- BE1 업무 사전(ERD 2.4.6)
CREATE DOMAIN d_procurement_contracts_contract_status AS text
    CHECK (VALUE IN ('ACTIVE', 'CHANGED', 'COMPLETED', 'TERMINATED', 'UNKNOWN'));

CREATE DOMAIN d_procurement_contract_source_links_number_type AS text
    CHECK (VALUE IN ('UNIFIED_CONTRACT_NO', 'SOURCE_CONTRACT_NO'));

CREATE DOMAIN d_procurement_contract_source_links_match_status AS text
    CHECK (VALUE IN ('MATCHED', 'CANDIDATE', 'UNMATCHED', 'REJECTED'));

CREATE DOMAIN d_procurement_contract_source_links_match_method AS text
    CHECK (VALUE IN ('EXACT_NUMBER', 'BUSINESS_NO', 'MANUAL'));

CREATE DOMAIN d_company_contract_relations_party_role AS text
    CHECK (VALUE IN ('SOLE', 'JOINT_LEAD', 'JOINT_MEMBER', 'SUBCONTRACTOR'));

CREATE DOMAIN d_patent_parties_party_kind AS text
    CHECK (VALUE IN ('APPLICANT', 'RIGHT_HOLDER', 'INVENTOR', 'AGENT'));

CREATE DOMAIN d_company_patent_relations_relation_type AS text
    CHECK (VALUE IN ('APPLICANT', 'RIGHT_HOLDER'));

CREATE DOMAIN d_company_patent_relations_match_method AS text
    CHECK (VALUE IN ('BUSINESS_NO', 'NAME_ADDRESS', 'MANUAL'));

CREATE DOMAIN d_company_projects_amount_scope AS text
    CHECK (VALUE IN ('TOTAL_CONTRACT', 'COMPANY_SHARE', 'UNKNOWN'));

CREATE DOMAIN d_company_project_sources_source_role AS text
    CHECK (VALUE IN ('PRIMARY', 'SUPPORTING'));

CREATE DOMAIN d_procurement_awards_identity_status AS text
    CHECK (VALUE IN ('VERIFIED', 'CANDIDATE', 'REJECTED'));

CREATE DOMAIN d_company_project_evidence_evidence_role AS text
    CHECK (VALUE IN ('CONTRACT_PROOF', 'COMPLETION_PROOF', 'AMOUNT_PROOF', 'OTHER'));

CREATE DOMAIN d_patent_publications_publication_kind AS text
    CHECK (VALUE IN ('PUBLICATION', 'REGISTRATION'));

CREATE DOMAIN d_patent_media_availability_status AS text
    CHECK (VALUE IN ('AVAILABLE', 'UNAVAILABLE', 'UNKNOWN'));

CREATE DOMAIN d_patent_media_media_kind AS text
    CHECK (VALUE IN ('FULL_TEXT_PDF', 'DRAWING'));


-- 070·093 연구비 내역, 093 키워드 JSON 봉투 검사. 세부 구조는 Java DTO에서 검증한다.
CREATE FUNCTION fn_check_funds_breakdown_json(doc jsonb) RETURNS boolean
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

CREATE FUNCTION fn_check_keywords_json(doc jsonb) RETURNS boolean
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


-- 066 조달 계약(내부 식별)
CREATE TABLE procurement_contracts
(
    id                    uuid                                   NOT NULL,
    created_at            timestamptz                            NOT NULL DEFAULT CURRENT_TIMESTAMP,
    internal_contract_key text                                   NOT NULL,
    contract_name         text                                   NOT NULL,
    contract_status       d_procurement_contracts_contract_status NOT NULL,
    identity_basis_json   jsonb                                  NOT NULL,
    identified_at         timestamptz                            NOT NULL,
    updated_at            timestamptz                            NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_procurement_contracts PRIMARY KEY (id),
    CONSTRAINT uq_procurement_contracts_key UNIQUE (internal_contract_key),
    CONSTRAINT ck_contracts_key CHECK (btrim(internal_contract_key) <> ''),
    CONSTRAINT ck_contracts_name CHECK (btrim(contract_name) <> ''),
    CONSTRAINT ck_contracts_identity_basis_object CHECK (jsonb_typeof(identity_basis_json) = 'object')
);


-- 067 계약 변경 이력
CREATE TABLE procurement_contract_changes
(
    id                      uuid                  NOT NULL,
    created_at              timestamptz           NOT NULL DEFAULT CURRENT_TIMESTAMP,
    procurement_contract_id uuid                  NOT NULL,
    source_change_key       text                  NOT NULL,
    change_sequence         text                  NULL,
    effective_at            timestamptz           NULL,
    changed_at              timestamptz           NULL,
    change_reason           text                  NULL,
    contract_amount         numeric(24, 4)        NULL,
    total_contract_amount   numeric(24, 4)        NULL,
    delta_amount            numeric(24, 4)        NULL,
    currency                text                  NULL,
    change_details_json     jsonb                 NOT NULL,
    verification_status     d_verification_status NOT NULL,
    source_refs_json        jsonb                 NOT NULL,
    CONSTRAINT pk_procurement_contract_changes PRIMARY KEY (id),
    CONSTRAINT uq_contract_changes UNIQUE (procurement_contract_id, source_change_key),
    CONSTRAINT ck_contract_changes_key CHECK (btrim(source_change_key) <> ''),
    CONSTRAINT ck_contract_changes_amount CHECK (contract_amount >= 0),
    CONSTRAINT ck_contract_changes_total_amount CHECK (total_contract_amount >= 0),
    CONSTRAINT ck_contract_changes_currency CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT ck_contract_changes_details_object CHECK (jsonb_typeof(change_details_json) = 'object'),
    CONSTRAINT ck_contract_changes_source_refs_array CHECK (jsonb_typeof(source_refs_json) = 'array')
);

CREATE INDEX ix_contract_changes_effective ON procurement_contract_changes (procurement_contract_id, effective_at);


-- 068 계약 원천 번호 연결
CREATE TABLE procurement_contract_source_links
(
    id                      uuid                                             NOT NULL,
    created_at              timestamptz                                      NOT NULL DEFAULT CURRENT_TIMESTAMP,
    procurement_contract_id uuid                                             NULL,
    api_call_id             uuid                                             NOT NULL,
    number_type             d_procurement_contract_source_links_number_type  NOT NULL,
    source_contract_no      text                                             NOT NULL,
    unified_contract_no     text                                             NULL,
    contract_sequence       text                                             NULL,
    source_snapshot_json    jsonb                                            NOT NULL,
    match_status            d_procurement_contract_source_links_match_status NOT NULL,
    match_method            d_procurement_contract_source_links_match_method NULL,
    match_basis_json        jsonb                                            NOT NULL,
    observed_at             timestamptz                                      NOT NULL,
    record_locator          text                                             NOT NULL,
    source_ref_json         jsonb                                            NOT NULL,
    CONSTRAINT pk_procurement_contract_source_links PRIMARY KEY (id),
    CONSTRAINT uq_contract_source_links UNIQUE (api_call_id, record_locator, number_type),
    CONSTRAINT ck_contract_links_source_no CHECK (btrim(source_contract_no) <> ''),
    CONSTRAINT ck_contract_links_snapshot_object CHECK (jsonb_typeof(source_snapshot_json) = 'object'),
    CONSTRAINT ck_contract_links_basis_object CHECK (jsonb_typeof(match_basis_json) = 'object'),
    CONSTRAINT ck_contract_links_record_locator CHECK (btrim(record_locator) <> ''),
    CONSTRAINT ck_contract_links_source_ref_object CHECK (jsonb_typeof(source_ref_json) = 'object'),
    CONSTRAINT ck_contract_links_source_ref CHECK (fn_check_source_ref_json(source_ref_json) IS TRUE)
);

CREATE INDEX ix_procurement_contract_source_links_procurement_contract
    ON procurement_contract_source_links (procurement_contract_id) WHERE procurement_contract_id IS NOT NULL;


-- 069 기업-계약 관계(단독·공동·하도급)
CREATE TABLE company_contract_relations
(
    id                                  uuid                                    NOT NULL,
    created_at                          timestamptz                             NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id                          uuid                                    NOT NULL,
    procurement_contract_source_link_id uuid                                    NOT NULL,
    party_role                          d_company_contract_relations_party_role NOT NULL,
    source_party_key                    text                                    NOT NULL,
    share_rate                          numeric(12, 6)                          NULL,
    attributed_amount                   numeric(24, 4)                          NULL,
    currency                            text                                    NULL,
    verification_status                 d_verification_status                   NOT NULL,
    match_basis_json                    jsonb                                   NOT NULL,
    confirmed_at                        timestamptz                             NULL,
    CONSTRAINT pk_company_contract_relations PRIMARY KEY (id),
    CONSTRAINT uq_company_contract_relations
        UNIQUE (company_id, procurement_contract_source_link_id, source_party_key, party_role),
    CONSTRAINT ck_contract_rel_party_key CHECK (btrim(source_party_key) <> ''),
    -- 단위 %(팀 확인)
    CONSTRAINT ck_contract_rel_share_rate CHECK (share_rate BETWEEN 0 AND 100),
    CONSTRAINT ck_contract_rel_amount CHECK (attributed_amount >= 0),
    CONSTRAINT ck_contract_rel_currency CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT ck_contract_rel_basis_object CHECK (jsonb_typeof(match_basis_json) = 'object'),
    -- 지분율이 있는 확인된 관계는 귀속 금액도 있어야 한다
    CONSTRAINT ck_contract_rel_verified_share_amount CHECK (share_rate IS NULL OR attributed_amount IS NOT NULL
        OR verification_status <> 'VERIFIED')
);

CREATE INDEX ix_company_contract_relations_procurement_contract_source_link
    ON company_contract_relations (procurement_contract_source_link_id);


-- 093 NTIS 과제 원천 기록. publicity_status는 값 미정이라 임시 text(DEFAULT 'UNKNOWN' 유지).
CREATE TABLE ntis_project_records
(
    id                          uuid                  NOT NULL,
    created_at                  timestamptz           NOT NULL DEFAULT CURRENT_TIMESTAMP,
    api_call_id                 uuid                  NOT NULL,
    project_number              text                  NOT NULL,
    project_year                integer               NOT NULL,
    secret_project_raw          text                  NULL,
    title_korean                text                  NULL,
    title_english               text                  NULL,
    organization_project_number text                  NULL,
    manager_name                text                  NULL,
    researcher_names_json       jsonb                 NULL,
    researchers_male_count      integer               NULL,
    researchers_female_count    integer               NULL,
    goal_full                   text                  NULL,
    goal_teaser                 text                  NULL,
    abstract_full               text                  NULL,
    abstract_teaser             text                  NULL,
    effect_full                 text                  NULL,
    effect_teaser               text                  NULL,
    keywords_json               jsonb                 NULL,
    order_agency_name           text                  NULL,
    research_agency_name        text                  NULL,
    budget_project_name         text                  NULL,
    business_name               text                  NULL,
    big_project_title           text                  NULL,
    manage_agency_name          text                  NULL,
    ministry_name               text                  NULL,
    perform_agent               text                  NULL,
    business_registration_no    text                  NULL,
    start_date                  date                  NULL,
    end_date                    date                  NULL,
    total_start_date            date                  NULL,
    total_end_date              date                  NULL,
    development_phases          text                  NULL,
    technology_lifecycle        text                  NULL,
    region                      text                  NULL,
    economic_social_goal        text                  NULL,
    six_technology              text                  NULL,
    continuous_flag_raw         text                  NULL,
    policy_project_flag_raw     text                  NULL,
    funds_raw_json              jsonb                 NULL,
    currency                    text                  NULL,
    funds_unit                  text                  NULL,
    observation_version         bigint                NOT NULL,
    observed_at                 timestamptz           NOT NULL,
    publicity_status            text                  NOT NULL DEFAULT 'UNKNOWN',
    source_business_key         text                  NULL,
    record_locator              text                  NOT NULL,
    source_field_path           text                  NOT NULL,
    record_hash                 text                  NULL,
    funds_breakdown_json        jsonb                 NULL,
    CONSTRAINT pk_ntis_project_records PRIMARY KEY (id),
    CONSTRAINT uq_ntis_project_records UNIQUE (api_call_id, record_locator),
    CONSTRAINT ck_ntis_records_project_number CHECK (btrim(project_number) <> ''),
    CONSTRAINT ck_ntis_records_project_year CHECK (project_year BETWEEN 1900 AND 2200),
    CONSTRAINT ck_ntis_records_researchers_array CHECK (jsonb_typeof(researcher_names_json) = 'array'),
    CONSTRAINT ck_ntis_records_male_count CHECK (researchers_male_count >= 0),
    CONSTRAINT ck_ntis_records_female_count CHECK (researchers_female_count >= 0),
    CONSTRAINT ck_ntis_records_keywords_object CHECK (jsonb_typeof(keywords_json) = 'object'),
    CONSTRAINT ck_ntis_records_keywords CHECK (keywords_json IS NULL OR fn_check_keywords_json(keywords_json) IS TRUE),
    CONSTRAINT ck_ntis_records_keywords_keys CHECK ((keywords_json ? 'schema_version')
        AND (keywords_json ? 'collection_state')),
    CONSTRAINT ck_ntis_records_brn_format CHECK (business_registration_no ~ '^[0-9]{10}$'),
    CONSTRAINT ck_ntis_records_funds_raw_object CHECK (jsonb_typeof(funds_raw_json) = 'object'),
    CONSTRAINT ck_ntis_records_currency CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT ck_ntis_records_observation_version CHECK (observation_version > 0),
    CONSTRAINT ck_ntis_records_record_locator CHECK (btrim(record_locator) <> ''),
    CONSTRAINT ck_ntis_records_source_field_path CHECK (btrim(source_field_path) <> ''),
    CONSTRAINT ck_ntis_records_funds_object CHECK (jsonb_typeof(funds_breakdown_json) = 'object'),
    CONSTRAINT ck_ntis_records_funds CHECK (funds_breakdown_json IS NULL
        OR fn_check_funds_breakdown_json(funds_breakdown_json) IS TRUE),
    CONSTRAINT ck_ntis_records_funds_keys CHECK ((funds_breakdown_json ? 'schema_version')
        AND (funds_breakdown_json ? 'collection_state')),
    CONSTRAINT ck_ntis_records_period CHECK (start_date IS NULL OR end_date IS NULL OR start_date <= end_date),
    CONSTRAINT ck_ntis_records_total_period CHECK (total_start_date IS NULL OR total_end_date IS NULL
        OR total_start_date <= total_end_date)
);

CREATE INDEX ix_ntis_project_key ON ntis_project_records (project_number, project_year, observation_version DESC);
CREATE INDEX ix_ntis_business_no ON ntis_project_records (business_registration_no)
    WHERE business_registration_no IS NOT NULL;


-- 094 NTIS 과제 분류. classification_type은 값 미정이라 임시 text(NOT NULL·UNIQUE 구성 유지).
CREATE TABLE ntis_project_classifications
(
    id                     uuid        NOT NULL,
    created_at             timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    ntis_project_record_id uuid        NOT NULL,
    api_call_id            uuid        NOT NULL,
    classification_system  text        NOT NULL,
    classification_type    text        NOT NULL,
    source_sequence        integer     NOT NULL,
    large_code             text        NULL,
    large_name             text        NULL,
    medium_code            text        NULL,
    medium_name            text        NULL,
    small_code             text        NULL,
    small_name             text        NULL,
    apply_area_rank        integer     NULL,
    source_attributes_json jsonb       NULL,
    source_business_key    text        NULL,
    record_locator         text        NOT NULL,
    source_field_path      text        NOT NULL,
    record_hash            text        NULL,
    CONSTRAINT pk_ntis_project_classifications PRIMARY KEY (id),
    CONSTRAINT uq_ntis_classifications
        UNIQUE (ntis_project_record_id, classification_system, classification_type, source_sequence),
    CONSTRAINT ck_ntis_class_system CHECK (btrim(classification_system) <> ''),
    CONSTRAINT ck_ntis_class_sequence CHECK (source_sequence > 0),
    CONSTRAINT ck_ntis_class_attributes_object CHECK (jsonb_typeof(source_attributes_json) = 'object'),
    CONSTRAINT ck_ntis_class_record_locator CHECK (btrim(record_locator) <> ''),
    CONSTRAINT ck_ntis_class_source_field_path CHECK (btrim(source_field_path) <> '')
);


-- 095 NTIS 과제 관계. relation_type은 값 미정이라 임시 text(NOT NULL·UNIQUE 구성 유지).
CREATE TABLE ntis_project_relations
(
    id                     uuid                  NOT NULL,
    created_at             timestamptz           NOT NULL DEFAULT CURRENT_TIMESTAMP,
    ntis_project_record_id uuid                  NOT NULL,
    api_call_id            uuid                  NOT NULL,
    relation_type          text                  NOT NULL,
    related_project_number text                  NOT NULL,
    related_project_year   integer               NULL,
    verification_status    d_verification_status NOT NULL DEFAULT 'UNKNOWN',
    source_order           integer               NOT NULL,
    source_business_key    text                  NULL,
    record_locator         text                  NOT NULL,
    source_field_path      text                  NOT NULL,
    record_hash            text                  NULL,
    CONSTRAINT pk_ntis_project_relations PRIMARY KEY (id),
    CONSTRAINT uq_ntis_relations UNIQUE (ntis_project_record_id, relation_type, related_project_number, source_order),
    CONSTRAINT ck_ntis_rel_related_number CHECK (btrim(related_project_number) <> ''),
    CONSTRAINT ck_ntis_rel_related_year CHECK (related_project_year BETWEEN 1900 AND 2200),
    CONSTRAINT ck_ntis_rel_source_order CHECK (source_order >= 0),
    CONSTRAINT ck_ntis_rel_record_locator CHECK (btrim(record_locator) <> ''),
    CONSTRAINT ck_ntis_rel_source_field_path CHECK (btrim(source_field_path) <> '')
);


-- 070 기업 R&D 과제(NTIS 기록의 기업 귀속). company_role은 R&D 참여 역할(140 권한 역할과 별개)이며
-- 값 미정이라 임시 text(NULL 허용 유지).
CREATE TABLE company_rnd_projects
(
    id                       uuid                  NOT NULL,
    created_at               timestamptz           NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id               uuid                  NOT NULL,
    previous_year_project_id uuid                  NULL,
    ntis_project_record_id   uuid                  NOT NULL,
    project_number           text                  NULL,
    project_year             integer               NULL,
    company_role             text                  NULL,
    project_title            text                  NULL,
    verification_status      d_verification_status NOT NULL DEFAULT 'UNKNOWN',
    match_basis_json         jsonb                 NULL,
    start_date               date                  NULL,
    end_date                 date                  NULL,
    total_start_date         date                  NULL,
    total_end_date           date                  NULL,
    currency                 text                  NULL,
    funds_unit               text                  NULL,
    completion_status        text                  NOT NULL DEFAULT 'UNKNOWN',
    source_refs_json         jsonb                 NULL,
    funds_breakdown_json     jsonb                 NULL,
    observation_version      bigint                NOT NULL,
    CONSTRAINT pk_company_rnd_projects PRIMARY KEY (id),
    CONSTRAINT uq_company_rnd_projects UNIQUE (company_id, ntis_project_record_id, observation_version),
    CONSTRAINT ck_rnd_project_year CHECK (project_year BETWEEN 1900 AND 2200),
    CONSTRAINT ck_rnd_basis_object CHECK (jsonb_typeof(match_basis_json) = 'object'),
    CONSTRAINT ck_rnd_currency CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT ck_rnd_completion_status CHECK (completion_status IN ('UNKNOWN', 'IN_PROGRESS', 'COMPLETED_CONFIRMED',
                                                                     'STOPPED')),
    CONSTRAINT ck_rnd_source_refs_array CHECK (jsonb_typeof(source_refs_json) = 'array'),
    CONSTRAINT ck_rnd_funds_object CHECK (jsonb_typeof(funds_breakdown_json) = 'object'),
    CONSTRAINT ck_rnd_funds CHECK (funds_breakdown_json IS NULL
        OR fn_check_funds_breakdown_json(funds_breakdown_json) IS TRUE),
    CONSTRAINT ck_rnd_funds_keys CHECK ((funds_breakdown_json ? 'schema_version')
        AND (funds_breakdown_json ? 'collection_state')),
    CONSTRAINT ck_rnd_observation_version CHECK (observation_version > 0),
    CONSTRAINT ck_rnd_not_own_previous CHECK (previous_year_project_id IS NULL OR previous_year_project_id <> id),
    -- 확인된 R&D 이력은 과제번호·연도·참여 역할·매칭 근거가 모두 있어야 한다
    CONSTRAINT ck_rnd_verified_fields CHECK (verification_status <> 'VERIFIED'
        OR (project_number IS NOT NULL AND project_year IS NOT NULL AND company_role IS NOT NULL
            AND match_basis_json IS NOT NULL)),
    CONSTRAINT ck_rnd_period CHECK (start_date IS NULL OR end_date IS NULL OR start_date <= end_date),
    CONSTRAINT ck_rnd_total_period CHECK (total_start_date IS NULL OR total_end_date IS NULL
        OR total_start_date <= total_end_date)
);

CREATE INDEX ix_company_rnd_projects_previous_year_project ON company_rnd_projects (previous_year_project_id)
    WHERE previous_year_project_id IS NOT NULL;
CREATE INDEX ix_company_rnd_projects_ntis_project_record ON company_rnd_projects (ntis_project_record_id);


-- 071 특허
CREATE TABLE patents
(
    id                      uuid        NOT NULL,
    created_at              timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    jurisdiction_code       text        NOT NULL,
    application_number      text        NOT NULL,
    application_date        date        NULL,
    invention_title         text        NULL,
    abstract_text           text        NULL,
    opening_number          text        NULL,
    opening_date            date        NULL,
    registration_number     text        NULL,
    registration_date       date        NULL,
    registration_status_raw text        NULL,
    observed_at             timestamptz NULL,
    source_refs_json        jsonb       NULL,
    CONSTRAINT pk_patents PRIMARY KEY (id),
    CONSTRAINT uq_patents_application UNIQUE (jurisdiction_code, application_number),
    CONSTRAINT ck_patents_jurisdiction CHECK (btrim(jurisdiction_code) <> ''),
    CONSTRAINT ck_patents_application_number CHECK (btrim(application_number) <> ''),
    CONSTRAINT ck_patents_source_refs_array CHECK (jsonb_typeof(source_refs_json) = 'array')
);


-- 072 특허 당사자(출원인·권리자·발명자·대리인)
CREATE TABLE patent_parties
(
    id                     uuid                        NOT NULL,
    created_at             timestamptz                 NOT NULL DEFAULT CURRENT_TIMESTAMP,
    patent_id              uuid                        NOT NULL,
    api_call_id            uuid                        NOT NULL,
    party_kind             d_patent_parties_party_kind NOT NULL,
    party_order            integer                     NOT NULL,
    party_name             text                        NULL,
    party_identifiers_json jsonb                       NULL,
    address_raw            text                        NULL,
    verification_status    d_verification_status       NOT NULL DEFAULT 'UNKNOWN',
    source_business_key    text                        NULL,
    record_locator         text                        NOT NULL,
    source_field_path      text                        NULL,
    record_hash            text                        NULL,
    CONSTRAINT pk_patent_parties PRIMARY KEY (id),
    CONSTRAINT uq_patent_parties UNIQUE (patent_id, api_call_id, record_locator, party_kind, party_order),
    -- 074 company_patent_relations의 복합 FK 대상
    CONSTRAINT uq_patent_parties_id_patent UNIQUE (id, patent_id),
    CONSTRAINT ck_patent_parties_order CHECK (party_order >= 0),
    CONSTRAINT ck_patent_parties_identifiers_object CHECK (jsonb_typeof(party_identifiers_json) = 'object'),
    CONSTRAINT ck_patent_parties_record_locator CHECK (btrim(record_locator) <> '')
);


-- 073 특허 분류
CREATE TABLE patent_classifications
(
    id                     uuid        NOT NULL,
    created_at             timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    patent_id              uuid        NOT NULL,
    api_call_id            uuid        NOT NULL,
    classification_system  text        NOT NULL,
    classification_code    text        NOT NULL,
    classification_name    text        NULL,
    classification_order   integer     NOT NULL,
    classification_version text        NULL,
    source_business_key    text        NULL,
    record_locator         text        NOT NULL,
    source_field_path      text        NULL,
    record_hash            text        NULL,
    CONSTRAINT pk_patent_classifications PRIMARY KEY (id),
    CONSTRAINT uq_patent_classifications UNIQUE (patent_id, api_call_id, record_locator, classification_system,
                                                 classification_code, classification_order),
    CONSTRAINT ck_patent_class_system CHECK (btrim(classification_system) <> ''),
    CONSTRAINT ck_patent_class_code CHECK (btrim(classification_code) <> ''),
    CONSTRAINT ck_patent_class_order CHECK (classification_order >= 0),
    CONSTRAINT ck_patent_class_record_locator CHECK (btrim(record_locator) <> '')
);


-- 074 기업-특허 관계
CREATE TABLE company_patent_relations
(
    id                  uuid                                     NOT NULL,
    created_at          timestamptz                              NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id          uuid                                     NOT NULL,
    patent_id           uuid                                     NOT NULL,
    patent_party_id     uuid                                     NULL,
    relation_type       d_company_patent_relations_relation_type NOT NULL,
    verification_status d_verification_status                    NOT NULL DEFAULT 'UNKNOWN',
    match_method        d_company_patent_relations_match_method  NULL,
    match_basis_json    jsonb                                    NULL,
    valid_from          date                                     NULL,
    valid_to            date                                     NULL,
    confirmed_at        timestamptz                              NULL,
    CONSTRAINT pk_company_patent_relations PRIMARY KEY (id),
    CONSTRAINT uq_company_patent_relations UNIQUE (company_id, patent_id, relation_type),
    CONSTRAINT ck_patent_rel_basis_object CHECK (jsonb_typeof(match_basis_json) = 'object')
);

CREATE INDEX ix_company_patent_relations_patent ON company_patent_relations (patent_id);
CREATE INDEX ix_company_patent_relations_patent_party ON company_patent_relations (patent_party_id)
    WHERE patent_party_id IS NOT NULL;


-- 091 낙찰(나라장터)
CREATE TABLE procurement_awards
(
    id                          uuid                                 NOT NULL,
    created_at                  timestamptz                          NOT NULL DEFAULT CURRENT_TIMESTAMP,
    source_system               text                                 NOT NULL,
    verified_award_business_key text                                 NULL,
    notice_no                   text                                 NOT NULL,
    notice_order                text                                 NULL,
    bid_classification_no       text                                 NULL,
    rebid_no                    text                                 NULL,
    opening_division            text                                 NULL,
    notice_title                text                                 NULL,
    awarded_at                  timestamptz                          NULL,
    award_amount                numeric(24, 4)                       NULL,
    award_amount_raw            text                                 NULL,
    award_rate                  numeric(12, 6)                       NULL,
    currency                    text                                 NULL,
    winner_business_no          text                                 NULL,
    winner_name                 text                                 NULL,
    demand_organization_name    text                                 NULL,
    identity_status             d_procurement_awards_identity_status NOT NULL,
    observed_at                 timestamptz                          NOT NULL,
    api_call_id                 uuid                                 NOT NULL,
    source_business_key         text                                 NULL,
    record_locator              text                                 NOT NULL,
    source_ref_json             jsonb                                NOT NULL,
    source_field_path           text                                 NOT NULL,
    CONSTRAINT pk_procurement_awards PRIMARY KEY (id),
    CONSTRAINT uq_procurement_awards UNIQUE (api_call_id, record_locator, source_field_path),
    CONSTRAINT ck_awards_source_system CHECK (btrim(source_system) <> ''),
    CONSTRAINT ck_awards_notice_no CHECK (btrim(notice_no) <> ''),
    CONSTRAINT ck_awards_amount CHECK (award_amount >= 0),
    -- 상한은 원천 확인 후(100 초과 사례 여부)
    CONSTRAINT ck_awards_rate CHECK (award_rate >= 0),
    CONSTRAINT ck_awards_currency CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT ck_awards_winner_brn CHECK (winner_business_no ~ '^[0-9]{10}$'),
    CONSTRAINT ck_awards_record_locator CHECK (btrim(record_locator) <> ''),
    CONSTRAINT ck_awards_source_ref_object CHECK (jsonb_typeof(source_ref_json) = 'object'),
    CONSTRAINT ck_awards_source_ref CHECK (fn_check_source_ref_json(source_ref_json) IS TRUE),
    CONSTRAINT ck_awards_source_field_path CHECK (btrim(source_field_path) <> '')
);

CREATE INDEX ix_awards_business_key ON procurement_awards (verified_award_business_key)
    WHERE verified_award_business_key IS NOT NULL;
CREATE INDEX ix_awards_winner ON procurement_awards (winner_business_no, awarded_at DESC)
    WHERE winner_business_no IS NOT NULL;


-- 089 기업 실적(조달·R&D·기타 원천을 통합). public_organization_id FK는 BE2 023 병합 후 등록.
CREATE TABLE company_projects
(
    id                     uuid                            NOT NULL,
    created_at             timestamptz                     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id             uuid                            NOT NULL,
    public_organization_id uuid                            NULL,
    project_name           text                            NOT NULL,
    client_name            text                            NULL,
    contract_date          date                            NULL,
    period_raw             text                            NULL,
    start_date             date                            NULL,
    end_date               date                            NULL,
    contract_amount        numeric(24, 4)                  NULL,
    total_amount           numeric(24, 4)                  NULL,
    currency               text                            NULL,
    amount_scope           d_company_projects_amount_scope NOT NULL,
    work_description       text                            NULL,
    verification_status    d_verification_status           NOT NULL,
    completion_status      text                            NOT NULL,
    project_hash           text                            NOT NULL,
    finalized_at           timestamptz                     NULL,
    project_kind           text                            NOT NULL,
    CONSTRAINT pk_company_projects PRIMARY KEY (id),
    CONSTRAINT ck_projects_name CHECK (btrim(project_name) <> ''),
    CONSTRAINT ck_projects_contract_amount CHECK (contract_amount >= 0),
    CONSTRAINT ck_projects_total_amount CHECK (total_amount >= 0),
    CONSTRAINT ck_projects_currency CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT ck_projects_completion_status CHECK (completion_status IN ('UNKNOWN', 'IN_PROGRESS',
                                                                          'COMPLETED_CONFIRMED', 'STOPPED')),
    CONSTRAINT ck_projects_hash CHECK (btrim(project_hash) <> ''),
    CONSTRAINT ck_projects_kind CHECK (project_kind IN ('PROCUREMENT', 'RND', 'OTHER', 'UNKNOWN')),
    CONSTRAINT ck_projects_period CHECK (start_date IS NULL OR end_date IS NULL OR start_date <= end_date)
);

CREATE INDEX ix_company_projects_company ON company_projects (company_id);
CREATE INDEX ix_company_projects_public_organization ON company_projects (public_organization_id)
    WHERE public_organization_id IS NOT NULL;


-- 090 실적 출처(낙찰·계약 관계·보완값·R&D 중 정확히 하나)
CREATE TABLE company_project_sources
(
    id                           uuid                                  NOT NULL,
    created_at                   timestamptz                           NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_project_id           uuid                                  NOT NULL,
    procurement_award_id         uuid                                  NULL,
    company_contract_relation_id uuid                                  NULL,
    user_supplement_id           uuid                                  NULL,
    source_role                  d_company_project_sources_source_role NOT NULL,
    match_basis_json             jsonb                                 NOT NULL,
    source_snapshot_json         jsonb                                 NOT NULL,
    company_rnd_project_id       uuid                                  NULL,
    CONSTRAINT pk_company_project_sources PRIMARY KEY (id),
    CONSTRAINT ck_project_sources_basis_object CHECK (jsonb_typeof(match_basis_json) = 'object'),
    CONSTRAINT ck_project_sources_snapshot_object CHECK (jsonb_typeof(source_snapshot_json) = 'object'),
    -- 네 원천 배타
    CONSTRAINT ck_project_sources_one_source CHECK (num_nonnulls(procurement_award_id, company_contract_relation_id,
                                                                 user_supplement_id, company_rnd_project_id) = 1)
);

CREATE UNIQUE INDEX uqx_company_project_sources_rnd ON company_project_sources (company_project_id, company_rnd_project_id)
    WHERE company_rnd_project_id IS NOT NULL;
CREATE UNIQUE INDEX uqx_company_project_sources_supplement ON company_project_sources (company_project_id, user_supplement_id)
    WHERE user_supplement_id IS NOT NULL;
CREATE UNIQUE INDEX uqx_company_project_sources_contract
    ON company_project_sources (company_project_id, company_contract_relation_id)
    WHERE company_contract_relation_id IS NOT NULL;
CREATE UNIQUE INDEX uqx_company_project_sources_award ON company_project_sources (company_project_id, procurement_award_id)
    WHERE procurement_award_id IS NOT NULL;
CREATE INDEX ix_company_project_sources_procurement_award ON company_project_sources (procurement_award_id)
    WHERE procurement_award_id IS NOT NULL;
CREATE INDEX ix_company_project_sources_company_contract_relation ON company_project_sources (company_contract_relation_id)
    WHERE company_contract_relation_id IS NOT NULL;
CREATE INDEX ix_company_project_sources_user_supplement ON company_project_sources (user_supplement_id)
    WHERE user_supplement_id IS NOT NULL;
CREATE INDEX ix_company_project_sources_company_rnd_project ON company_project_sources (company_rnd_project_id)
    WHERE company_rnd_project_id IS NOT NULL;


-- 092 실적 근거
CREATE TABLE company_project_evidence
(
    created_at          timestamptz                              NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_project_id  uuid                                     NOT NULL,
    company_evidence_id uuid                                     NOT NULL,
    evidence_role       d_company_project_evidence_evidence_role NOT NULL,
    linked_at           timestamptz                              NOT NULL,
    CONSTRAINT pk_company_project_evidence PRIMARY KEY (company_project_id, company_evidence_id)
);

CREATE INDEX ix_company_project_evidence_company_evidence ON company_project_evidence (company_evidence_id);


-- 099 특허 공보
CREATE TABLE patent_publications
(
    id                  uuid                                   NOT NULL,
    created_at          timestamptz                            NOT NULL DEFAULT CURRENT_TIMESTAMP,
    patent_id           uuid                                   NOT NULL,
    api_call_id         uuid                                   NOT NULL,
    publication_kind    d_patent_publications_publication_kind NOT NULL,
    publication_number  text                                   NOT NULL,
    published_date      date                                   NULL,
    source_number_field text                                   NULL,
    source_date_field   text                                   NULL,
    source_business_key text                                   NULL,
    record_locator      text                                   NOT NULL,
    source_field_path   text                                   NULL,
    record_hash         text                                   NULL,
    CONSTRAINT pk_patent_publications PRIMARY KEY (id),
    CONSTRAINT uq_patent_publications UNIQUE (patent_id, publication_kind, publication_number, api_call_id,
                                              record_locator),
    CONSTRAINT ck_patent_pub_number CHECK (btrim(publication_number) <> ''),
    CONSTRAINT ck_patent_pub_record_locator CHECK (btrim(record_locator) <> '')
);


-- 100 특허 원문·도면
CREATE TABLE patent_media
(
    id                   uuid                               NOT NULL,
    created_at           timestamptz                        NOT NULL DEFAULT CURRENT_TIMESTAMP,
    patent_id            uuid                               NOT NULL,
    api_call_id          uuid                               NOT NULL,
    media_kind           d_patent_media_media_kind          NOT NULL,
    source_url           text                               NULL,
    source_serial_number text                               NULL,
    media_order          integer                            NOT NULL,
    availability_status  d_patent_media_availability_status NOT NULL,
    source_business_key  text                               NULL,
    record_locator       text                               NOT NULL,
    source_field_path    text                               NULL,
    record_hash          text                               NULL,
    CONSTRAINT pk_patent_media PRIMARY KEY (id),
    CONSTRAINT uq_patent_media UNIQUE (patent_id, api_call_id, record_locator, media_kind, media_order),
    CONSTRAINT ck_patent_media_order CHECK (media_order >= 0),
    CONSTRAINT ck_patent_media_record_locator CHECK (btrim(record_locator) <> '')
);


-- FK(ERD 6.1: 테이블을 먼저 만든 뒤 등록). 모두 ON DELETE/UPDATE RESTRICT.
ALTER TABLE procurement_contract_changes
    ADD CONSTRAINT fk_contract_changes_contract FOREIGN KEY (procurement_contract_id)
        REFERENCES procurement_contracts (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE procurement_contract_source_links
    ADD CONSTRAINT fk_contract_links_contract FOREIGN KEY (procurement_contract_id)
        REFERENCES procurement_contracts (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_contract_links_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_contract_relations
    ADD CONSTRAINT fk_contract_rel_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_contract_rel_link FOREIGN KEY (procurement_contract_source_link_id)
        REFERENCES procurement_contract_source_links (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE ntis_project_records
    ADD CONSTRAINT fk_ntis_records_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE ntis_project_classifications
    ADD CONSTRAINT fk_ntis_class_record FOREIGN KEY (ntis_project_record_id)
        REFERENCES ntis_project_records (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_ntis_class_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE ntis_project_relations
    ADD CONSTRAINT fk_ntis_rel_record FOREIGN KEY (ntis_project_record_id)
        REFERENCES ntis_project_records (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_ntis_rel_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_rnd_projects
    ADD CONSTRAINT fk_rnd_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_rnd_previous_year FOREIGN KEY (previous_year_project_id)
        REFERENCES company_rnd_projects (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_rnd_ntis_record FOREIGN KEY (ntis_project_record_id)
        REFERENCES ntis_project_records (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE patent_parties
    ADD CONSTRAINT fk_patent_parties_patent FOREIGN KEY (patent_id)
        REFERENCES patents (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_patent_parties_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE patent_classifications
    ADD CONSTRAINT fk_patent_class_patent FOREIGN KEY (patent_id)
        REFERENCES patents (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_patent_class_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 관계의 당사자는 같은 특허의 당사자만(복합 FK). patent_party_id 단일 FK는 두지 않는다.
ALTER TABLE company_patent_relations
    ADD CONSTRAINT fk_patent_rel_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_patent_rel_patent FOREIGN KEY (patent_id)
        REFERENCES patents (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_patent_rel_party FOREIGN KEY (patent_party_id, patent_id)
        REFERENCES patent_parties (id, patent_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE procurement_awards
    ADD CONSTRAINT fk_awards_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_projects
    ADD CONSTRAINT fk_projects_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_project_sources
    ADD CONSTRAINT fk_project_sources_project FOREIGN KEY (company_project_id)
        REFERENCES company_projects (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_project_sources_award FOREIGN KEY (procurement_award_id)
        REFERENCES procurement_awards (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_project_sources_contract_rel FOREIGN KEY (company_contract_relation_id)
        REFERENCES company_contract_relations (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_project_sources_supplement FOREIGN KEY (user_supplement_id)
        REFERENCES user_supplements (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_project_sources_rnd FOREIGN KEY (company_rnd_project_id)
        REFERENCES company_rnd_projects (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_project_evidence
    ADD CONSTRAINT fk_project_evidence_project FOREIGN KEY (company_project_id)
        REFERENCES company_projects (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_project_evidence_evidence FOREIGN KEY (company_evidence_id)
        REFERENCES company_evidence (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE patent_publications
    ADD CONSTRAINT fk_patent_pub_patent FOREIGN KEY (patent_id)
        REFERENCES patents (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_patent_pub_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE patent_media
    ADD CONSTRAINT fk_patent_media_patent FOREIGN KEY (patent_id)
        REFERENCES patents (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_patent_media_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call (id) ON DELETE RESTRICT ON UPDATE RESTRICT;


-- updated_at 갱신 트리거(공통 함수 fn_touch_updated_at 재사용)
CREATE TRIGGER tg_touch_updated_at BEFORE UPDATE ON procurement_contracts
    FOR EACH ROW EXECUTE FUNCTION fn_touch_updated_at();

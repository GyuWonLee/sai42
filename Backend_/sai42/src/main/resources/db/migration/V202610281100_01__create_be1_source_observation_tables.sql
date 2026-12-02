-- BE1 기업 원천 관측 테이블 (ERD v4 2026-10-27: 060~065·081~088·096~098)
-- 공공 API 원천별 관측값을 저장한다. 추가 전용 관측(065·083~088·096·097 tg_observation_append_only)·
-- 같은 기업 소속 검사는 합의 3번에 따라 서비스 코드로 구현한다(docs/backend/service-rules.md).
-- ERD에서 "보류"인 api_call 역조회 인덱스(응답 GC 활성화 시 생성)는 만들지 않는다.

-- BE1 업무 사전(ERD 2.4.6). 잠정 사전은 원천 응답 검증 후 바뀌면 DOMAIN CHECK만 교체한다.
CREATE DOMAIN d_company_workplaces_workplace_type AS text
    CHECK (VALUE IN ('HEAD_OFFICE', 'BRANCH', 'UNKNOWN'));

CREATE DOMAIN d_company_financial_statements_consolidation_type AS text
    CHECK (VALUE IN ('CFS', 'OFS'));

CREATE DOMAIN d_company_sanction_checks_check_status AS text
    CHECK (VALUE IN ('FOUND', 'NOT_FOUND', 'FAILED'));

CREATE DOMAIN d_company_addresses_address_type AS text
    CHECK (VALUE IN ('HEAD_OFFICE', 'BRANCH', 'WORKPLACE'));

CREATE DOMAIN d_company_addresses_source_type AS text
    CHECK (VALUE IN ('FSC', 'DART', 'G2B', 'NPS'));

CREATE DOMAIN d_company_listings_market_type AS text
    CHECK (VALUE IN ('KOSPI', 'KOSDAQ', 'KONEX', 'UNLISTED'));


-- 060 사업장
CREATE TABLE company_workplaces
(
    id                           uuid                                NOT NULL,
    created_at                   timestamptz                         NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id                   uuid                                NOT NULL,
    workplace_key                text                                NOT NULL,
    workplace_name               text                                NOT NULL,
    address_text                 text                                NULL,
    workplace_type               d_company_workplaces_workplace_type NOT NULL,
    workplace_style_code         text                                NULL,
    legal_dong_sido_code         text                                NULL,
    legal_dong_sigungu_code      text                                NULL,
    legal_dong_eupmyeondong_code text                                NULL,
    verification_status          d_verification_status               NOT NULL,
    source_refs_json             jsonb                               NOT NULL,
    CONSTRAINT pk_company_workplaces PRIMARY KEY (id),
    CONSTRAINT uq_company_workplaces UNIQUE (company_id, workplace_key),
    CONSTRAINT ck_workplaces_key CHECK (btrim(workplace_key) <> ''),
    CONSTRAINT ck_workplaces_name CHECK (btrim(workplace_name) <> ''),
    CONSTRAINT ck_workplaces_source_refs_array CHECK (jsonb_typeof(source_refs_json) = 'array')
);


-- 061 사업장 고용 스냅샷(월 단위). 기업은 사업장 또는 후보를 통해 정해진다.
CREATE TABLE company_employment_snapshots
(
    id                           uuid                  NOT NULL,
    created_at                   timestamptz           NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_workplace_id         uuid                  NULL,
    company_match_candidate_id   uuid                  NULL,
    api_call_id                  uuid                  NOT NULL,
    source_workplace_key         text                  NOT NULL,
    source_sequence              text                  NOT NULL,
    basis_month                  date                  NOT NULL,
    subscriber_count             bigint                NULL,
    monthly_notice_amount        numeric(24, 4)        NULL,
    new_subscriber_count         bigint                NULL,
    lost_subscriber_count        bigint                NULL,
    adopted_date                 date                  NULL,
    withdrawn_date               date                  NULL,
    workplace_style_code         text                  NULL,
    legal_dong_sido_code         text                  NULL,
    legal_dong_sigungu_code      text                  NULL,
    legal_dong_eupmyeondong_code text                  NULL,
    valid_value_name             text                  NULL,
    verification_status          d_verification_status NOT NULL,
    record_locator               text                  NOT NULL,
    source_ref_json              jsonb                 NOT NULL,
    CONSTRAINT pk_company_employment_snapshots PRIMARY KEY (id),
    CONSTRAINT uq_employment_snapshots UNIQUE (api_call_id, record_locator, source_sequence, basis_month),
    CONSTRAINT ck_employment_workplace_key CHECK (btrim(source_workplace_key) <> ''),
    CONSTRAINT ck_employment_sequence CHECK (btrim(source_sequence) <> ''),
    -- 기준월은 1일로 저장
    CONSTRAINT ck_employment_basis_month CHECK (extract(DAY FROM basis_month) = 1),
    CONSTRAINT ck_employment_subscriber_count CHECK (subscriber_count >= 0),
    CONSTRAINT ck_employment_notice_amount CHECK (monthly_notice_amount >= 0),
    CONSTRAINT ck_employment_new_count CHECK (new_subscriber_count >= 0),
    CONSTRAINT ck_employment_lost_count CHECK (lost_subscriber_count >= 0),
    CONSTRAINT ck_employment_record_locator CHECK (btrim(record_locator) <> ''),
    CONSTRAINT ck_employment_source_ref_object CHECK (jsonb_typeof(source_ref_json) = 'object'),
    CONSTRAINT ck_employment_source_ref CHECK (fn_check_source_ref_json(source_ref_json) IS TRUE)
);

CREATE INDEX ix_company_employment_snapshots_company_workplace ON company_employment_snapshots (company_workplace_id)
    WHERE company_workplace_id IS NOT NULL;
CREATE INDEX ix_company_employment_snapshots_company_match_candidate
    ON company_employment_snapshots (company_match_candidate_id) WHERE company_match_candidate_id IS NOT NULL;


-- 062 재무제표(DART)
CREATE TABLE company_financial_statements
(
    id                      uuid                                              NOT NULL,
    created_at              timestamptz                                       NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id              uuid                                              NOT NULL,
    source_system           text                                              NOT NULL,
    business_year           integer                                           NOT NULL,
    report_code             text                                              NOT NULL,
    receipt_no              text                                              NULL,
    statement_division_code text                                              NOT NULL,
    statement_division_name text                                              NULL,
    consolidation_type      d_company_financial_statements_consolidation_type NOT NULL,
    period_start            date                                              NULL,
    period_end              date                                              NULL,
    currency                text                                              NULL,
    observed_at             timestamptz                                       NOT NULL,
    report_version          text                                              NOT NULL,
    api_call_id             uuid                                              NOT NULL,
    record_locator          text                                              NOT NULL,
    source_ref_json         jsonb                                             NOT NULL,
    CONSTRAINT pk_company_financial_statements PRIMARY KEY (id),
    CONSTRAINT uq_financial_statements UNIQUE (company_id, source_system, business_year, report_code,
                                               statement_division_code, consolidation_type, report_version),
    CONSTRAINT ck_fin_statements_source_system CHECK (btrim(source_system) <> ''),
    CONSTRAINT ck_fin_statements_business_year CHECK (business_year BETWEEN 1900 AND 2200),
    CONSTRAINT ck_fin_statements_report_code CHECK (btrim(report_code) <> ''),
    CONSTRAINT ck_fin_statements_division_code CHECK (btrim(statement_division_code) <> ''),
    CONSTRAINT ck_fin_statements_currency CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT ck_fin_statements_report_version CHECK (btrim(report_version) <> ''),
    CONSTRAINT ck_fin_statements_record_locator CHECK (btrim(record_locator) <> ''),
    CONSTRAINT ck_fin_statements_source_ref_object CHECK (jsonb_typeof(source_ref_json) = 'object'),
    CONSTRAINT ck_fin_statements_source_ref CHECK (fn_check_source_ref_json(source_ref_json) IS TRUE)
);


-- 063 재무 계정. 금액은 손실·결손·자본잠식 계정이 있어 음수를 허용한다.
CREATE TABLE company_financial_accounts
(
    id                             uuid           NOT NULL,
    created_at                     timestamptz    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_financial_statement_id uuid           NOT NULL,
    account_code                   text           NULL,
    account_name                   text           NOT NULL,
    account_detail                 text           NULL,
    source_order                   integer        NOT NULL,
    current_amount                 numeric(24, 4) NULL,
    current_cumulative_amount      numeric(24, 4) NULL,
    previous_amount                numeric(24, 4) NULL,
    previous_quarter_amount        numeric(24, 4) NULL,
    previous_cumulative_amount     numeric(24, 4) NULL,
    two_years_prior_amount         numeric(24, 4) NULL,
    currency                       text           NULL,
    value_status                   d_value_status NOT NULL,
    api_call_id                    uuid           NOT NULL,
    record_locator                 text           NOT NULL,
    source_ref_json                jsonb          NOT NULL,
    raw_values_json                jsonb          NULL,
    CONSTRAINT pk_company_financial_accounts PRIMARY KEY (id),
    CONSTRAINT uq_financial_accounts UNIQUE (company_financial_statement_id, source_order),
    CONSTRAINT ck_fin_accounts_name CHECK (btrim(account_name) <> ''),
    CONSTRAINT ck_fin_accounts_source_order CHECK (source_order >= 0),
    CONSTRAINT ck_fin_accounts_currency CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT ck_fin_accounts_record_locator CHECK (btrim(record_locator) <> ''),
    CONSTRAINT ck_fin_accounts_source_ref_object CHECK (jsonb_typeof(source_ref_json) = 'object'),
    CONSTRAINT ck_fin_accounts_source_ref CHECK (fn_check_source_ref_json(source_ref_json) IS TRUE),
    CONSTRAINT ck_fin_accounts_raw_values_object CHECK (jsonb_typeof(raw_values_json) = 'object'),
    CONSTRAINT ck_fin_accounts_raw_values CHECK (raw_values_json IS NULL
        OR fn_check_raw_values_json(raw_values_json) IS TRUE)
);


-- 064 공시 목록(DART)
CREATE TABLE company_disclosures
(
    id                  uuid        NOT NULL,
    created_at          timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id          uuid        NOT NULL,
    receipt_no          text        NOT NULL,
    report_name         text        NOT NULL,
    filer_name          text        NULL,
    receipt_date        date        NOT NULL,
    remarks             text        NULL,
    document_url        text        NULL,
    observation_version text        NOT NULL,
    api_call_id         uuid        NOT NULL,
    record_locator      text        NOT NULL,
    source_ref_json     jsonb       NOT NULL,
    CONSTRAINT pk_company_disclosures PRIMARY KEY (id),
    CONSTRAINT uq_company_disclosures UNIQUE (company_id, receipt_no, observation_version),
    CONSTRAINT ck_disclosures_receipt_no CHECK (btrim(receipt_no) <> ''),
    CONSTRAINT ck_disclosures_report_name CHECK (btrim(report_name) <> ''),
    CONSTRAINT ck_disclosures_observation_version CHECK (btrim(observation_version) <> ''),
    CONSTRAINT ck_disclosures_record_locator CHECK (btrim(record_locator) <> ''),
    CONSTRAINT ck_disclosures_source_ref_object CHECK (jsonb_typeof(source_ref_json) = 'object'),
    CONSTRAINT ck_disclosures_source_ref CHECK (fn_check_source_ref_json(source_ref_json) IS TRUE)
);


-- 065 조달업체 등록 정보(나라장터). 추가 전용 관측.
CREATE TABLE company_procurement_registrations
(
    id                          uuid        NOT NULL,
    created_at                  timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id                  uuid        NOT NULL,
    basis_at                    timestamptz NOT NULL,
    company_name                text        NULL,
    english_name                text        NULL,
    ceo_name                    text        NULL,
    opening_date                date        NULL,
    region_code                 text        NULL,
    region_name                 text        NULL,
    postal_code                 text        NULL,
    homepage_url                text        NULL,
    fax_no                      text        NULL,
    head_office_division_name   text        NULL,
    country_code                text        NULL,
    country_name                text        NULL,
    business_division_code      text        NULL,
    business_division_name      text        NULL,
    manufacturing_division_code text        NULL,
    manufacturing_division_name text        NULL,
    employee_count              bigint      NULL,
    api_call_id                 uuid        NOT NULL,
    record_locator              text        NOT NULL,
    source_ref_json             jsonb       NOT NULL,
    CONSTRAINT pk_company_procurement_registrations PRIMARY KEY (id),
    CONSTRAINT uq_procurement_registrations UNIQUE (api_call_id, record_locator),
    CONSTRAINT ck_proc_reg_employee_count CHECK (employee_count >= 0),
    CONSTRAINT ck_proc_reg_record_locator CHECK (btrim(record_locator) <> ''),
    CONSTRAINT ck_proc_reg_source_ref_object CHECK (jsonb_typeof(source_ref_json) = 'object'),
    CONSTRAINT ck_proc_reg_source_ref CHECK (fn_check_source_ref_json(source_ref_json) IS TRUE)
);

CREATE INDEX ix_company_proc_registrations_current ON company_procurement_registrations (company_id, basis_at DESC);


-- 081 제재 조회 기록
CREATE TABLE company_sanction_checks
(
    id               uuid                                   NOT NULL,
    created_at       timestamptz                            NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id       uuid                                   NOT NULL,
    api_call_id      uuid                                   NOT NULL,
    query_scope_json jsonb                                  NOT NULL,
    checked_at       timestamptz                            NOT NULL,
    check_status     d_company_sanction_checks_check_status NOT NULL,
    returned_count   bigint                                 NULL,
    scope_start      date                                   NULL,
    scope_end        date                                   NULL,
    reason_text      text                                   NULL,
    CONSTRAINT pk_company_sanction_checks PRIMARY KEY (id),
    CONSTRAINT uq_sanction_checks UNIQUE (company_id, api_call_id),
    CONSTRAINT ck_sanction_checks_scope_object CHECK (jsonb_typeof(query_scope_json) = 'object'),
    CONSTRAINT ck_sanction_checks_returned_count CHECK (returned_count >= 0),
    CONSTRAINT ck_sanction_checks_scope_period CHECK (scope_start IS NULL OR scope_end IS NULL
        OR scope_start <= scope_end)
);

CREATE INDEX ix_sanction_checks_company ON company_sanction_checks (company_id, checked_at DESC);


-- 082 제재 기록. sanction_type은 값 미정이라 text로 두고 BE1 프로필 자동 구축(원천 매핑) 때 DOMAIN을 적용한다.
CREATE TABLE company_sanction_records
(
    id                        uuid                  NOT NULL,
    company_sanction_check_id uuid                  NOT NULL,
    created_at                timestamptz           NOT NULL DEFAULT CURRENT_TIMESTAMP,
    source_event_key          text                  NOT NULL,
    sanction_type             text                  NULL,
    reason_text               text                  NULL,
    effective_from            date                  NULL,
    effective_to              date                  NULL,
    verification_status       d_verification_status NOT NULL DEFAULT 'UNKNOWN',
    source_refs_json          jsonb                 NULL,
    CONSTRAINT pk_company_sanction_records PRIMARY KEY (id),
    CONSTRAINT uq_sanction_records UNIQUE (company_sanction_check_id, source_event_key),
    CONSTRAINT ck_sanction_records_event_key CHECK (btrim(source_event_key) <> ''),
    CONSTRAINT ck_sanction_records_source_refs_array CHECK (jsonb_typeof(source_refs_json) = 'array')
);


-- 083 주소. 추가 전용 관측.
CREATE TABLE company_addresses
(
    id                  uuid                             NOT NULL,
    created_at          timestamptz                      NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id          uuid                             NOT NULL,
    address_type        d_company_addresses_address_type NOT NULL,
    postal_code         text                             NULL,
    region_name         text                             NULL,
    is_headquarters     boolean                          NULL,
    valid_from          date                             NULL,
    valid_to            date                             NULL,
    source_type         d_company_addresses_source_type  NOT NULL,
    verification_status d_verification_status            NOT NULL,
    api_call_id         uuid                             NOT NULL,
    record_locator      text                             NOT NULL,
    source_ref_json     jsonb                            NOT NULL,
    CONSTRAINT pk_company_addresses PRIMARY KEY (id),
    CONSTRAINT uq_company_addresses UNIQUE (api_call_id, record_locator, address_type),
    CONSTRAINT ck_addresses_record_locator CHECK (btrim(record_locator) <> ''),
    CONSTRAINT ck_addresses_source_ref_object CHECK (jsonb_typeof(source_ref_json) = 'object'),
    CONSTRAINT ck_addresses_source_ref CHECK (fn_check_source_ref_json(source_ref_json) IS TRUE)
);

CREATE INDEX ix_company_addresses_company ON company_addresses (company_id);


-- 084 상장 정보. 추가 전용 관측.
CREATE TABLE company_listings
(
    id                  uuid                           NOT NULL,
    created_at          timestamptz                    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id          uuid                           NOT NULL,
    market_type         d_company_listings_market_type NOT NULL,
    listed_date         date                           NULL,
    delisted_date       date                           NULL,
    stock_code          text                           NULL,
    stock_name          text                           NULL,
    basis_date          date                           NULL,
    verification_status d_verification_status          NOT NULL,
    api_call_id         uuid                           NOT NULL,
    record_locator      text                           NOT NULL,
    source_ref_json     jsonb                          NOT NULL,
    CONSTRAINT pk_company_listings PRIMARY KEY (id),
    CONSTRAINT uq_company_listings UNIQUE (api_call_id, record_locator, market_type),
    CONSTRAINT ck_listings_record_locator CHECK (btrim(record_locator) <> ''),
    CONSTRAINT ck_listings_source_ref_object CHECK (jsonb_typeof(source_ref_json) = 'object'),
    CONSTRAINT ck_listings_source_ref CHECK (fn_check_source_ref_json(source_ref_json) IS TRUE)
);

CREATE INDEX ix_company_listings_company ON company_listings (company_id);


-- 085 DART 직원 현황. 추가 전용 관측.
CREATE TABLE dart_employee_statuses
(
    id                        uuid           NOT NULL,
    created_at                timestamptz    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id                uuid           NOT NULL,
    business_year             integer        NOT NULL,
    report_code               text           NOT NULL,
    receipt_no                text           NULL,
    department_name           text           NULL,
    gender_code               text           NULL,
    regular_count             bigint         NULL,
    contract_count            bigint         NULL,
    total_count               bigint         NULL,
    pre_reform_regular_count  bigint         NULL,
    pre_reform_contract_count bigint         NULL,
    pre_reform_other_count    bigint         NULL,
    regular_part_time_count   bigint         NULL,
    contract_part_time_count  bigint         NULL,
    annual_salary_total       numeric(24, 4) NULL,
    average_salary            numeric(24, 4) NULL,
    currency                  text           NULL,
    amount_unit               text           NULL,
    settlement_date           date           NULL,
    remarks                   text           NULL,
    source_order              integer        NOT NULL,
    raw_values_json           jsonb          NOT NULL,
    api_call_id               uuid           NOT NULL,
    record_locator            text           NOT NULL,
    source_ref_json           jsonb          NOT NULL,
    CONSTRAINT pk_dart_employee_statuses PRIMARY KEY (id),
    CONSTRAINT uq_dart_employee_statuses UNIQUE (api_call_id, record_locator, source_order),
    CONSTRAINT ck_dart_emp_business_year CHECK (business_year BETWEEN 1900 AND 2200),
    CONSTRAINT ck_dart_emp_report_code CHECK (btrim(report_code) <> ''),
    CONSTRAINT ck_dart_emp_regular_count CHECK (regular_count >= 0),
    CONSTRAINT ck_dart_emp_contract_count CHECK (contract_count >= 0),
    CONSTRAINT ck_dart_emp_total_count CHECK (total_count >= 0),
    CONSTRAINT ck_dart_emp_pre_reform_regular CHECK (pre_reform_regular_count >= 0),
    CONSTRAINT ck_dart_emp_pre_reform_contract CHECK (pre_reform_contract_count >= 0),
    CONSTRAINT ck_dart_emp_pre_reform_other CHECK (pre_reform_other_count >= 0),
    CONSTRAINT ck_dart_emp_regular_part_time CHECK (regular_part_time_count >= 0),
    CONSTRAINT ck_dart_emp_contract_part_time CHECK (contract_part_time_count >= 0),
    CONSTRAINT ck_dart_emp_salary_total CHECK (annual_salary_total >= 0),
    CONSTRAINT ck_dart_emp_average_salary CHECK (average_salary >= 0),
    CONSTRAINT ck_dart_emp_currency CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT ck_dart_emp_source_order CHECK (source_order >= 0),
    CONSTRAINT ck_dart_emp_raw_values_object CHECK (jsonb_typeof(raw_values_json) = 'object'),
    CONSTRAINT ck_dart_emp_raw_values CHECK (fn_check_raw_values_json(raw_values_json) IS TRUE),
    CONSTRAINT ck_dart_emp_record_locator CHECK (btrim(record_locator) <> ''),
    CONSTRAINT ck_dart_emp_source_ref_object CHECK (jsonb_typeof(source_ref_json) = 'object'),
    CONSTRAINT ck_dart_emp_source_ref CHECK (fn_check_source_ref_json(source_ref_json) IS TRUE)
);

CREATE INDEX ix_dart_employee_statuses_company ON dart_employee_statuses (company_id);


-- 086 DART 감사 의견. 추가 전용 관측.
CREATE TABLE dart_audits
(
    id                uuid        NOT NULL,
    created_at        timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id        uuid        NOT NULL,
    business_year     integer     NOT NULL,
    report_code       text        NOT NULL,
    receipt_no        text        NULL,
    auditor_name      text        NULL,
    opinion_text      text        NULL,
    special_matters   text        NULL,
    emphasis_matters  text        NULL,
    key_audit_matters text        NULL,
    settlement_date   date        NULL,
    source_order      integer     NOT NULL,
    api_call_id       uuid        NOT NULL,
    record_locator    text        NOT NULL,
    source_ref_json   jsonb       NOT NULL,
    CONSTRAINT pk_dart_audits PRIMARY KEY (id),
    CONSTRAINT uq_dart_audits UNIQUE (api_call_id, record_locator, source_order),
    CONSTRAINT ck_dart_audits_business_year CHECK (business_year BETWEEN 1900 AND 2200),
    CONSTRAINT ck_dart_audits_report_code CHECK (btrim(report_code) <> ''),
    CONSTRAINT ck_dart_audits_source_order CHECK (source_order >= 0),
    CONSTRAINT ck_dart_audits_record_locator CHECK (btrim(record_locator) <> ''),
    CONSTRAINT ck_dart_audits_source_ref_object CHECK (jsonb_typeof(source_ref_json) = 'object'),
    CONSTRAINT ck_dart_audits_source_ref CHECK (fn_check_source_ref_json(source_ref_json) IS TRUE)
);

CREATE INDEX ix_dart_audits_company ON dart_audits (company_id);


-- 087 업종 등록(나라장터). 추가 전용 관측.
CREATE TABLE company_industry_registrations
(
    id                      uuid                  NOT NULL,
    created_at              timestamptz           NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id              uuid                  NOT NULL,
    industry_code           text                  NOT NULL,
    industry_name           text                  NULL,
    registration_status_raw text                  NOT NULL,
    is_representative       boolean               NULL,
    valid_until             date                  NULL,
    basis_at                timestamptz           NOT NULL,
    verification_status     d_verification_status NOT NULL,
    api_call_id             uuid                  NOT NULL,
    record_locator          text                  NOT NULL,
    source_ref_json         jsonb                 NOT NULL,
    CONSTRAINT pk_company_industry_registrations PRIMARY KEY (id),
    CONSTRAINT uq_industry_registrations UNIQUE (api_call_id, record_locator, industry_code),
    CONSTRAINT ck_industry_reg_code CHECK (btrim(industry_code) <> ''),
    CONSTRAINT ck_industry_reg_name CHECK (industry_name IS NULL OR btrim(industry_name) <> ''),
    CONSTRAINT ck_industry_reg_status_raw CHECK (btrim(registration_status_raw) <> ''),
    CONSTRAINT ck_industry_reg_record_locator CHECK (btrim(record_locator) <> ''),
    CONSTRAINT ck_industry_reg_source_ref_object CHECK (jsonb_typeof(source_ref_json) = 'object'),
    CONSTRAINT ck_industry_reg_source_ref CHECK (fn_check_source_ref_json(source_ref_json) IS TRUE)
);

CREATE INDEX ix_company_industry_registrations_company ON company_industry_registrations (company_id);


-- 088 공급 물품(나라장터). 추가 전용 관측.
CREATE TABLE company_supply_products
(
    id                  uuid                  NOT NULL,
    created_at          timestamptz           NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id          uuid                  NOT NULL,
    detail_product_no   text                  NOT NULL,
    detail_product_name text                  NOT NULL,
    is_manufacturer     boolean               NULL,
    is_representative   boolean               NULL,
    basis_at            timestamptz           NOT NULL,
    verification_status d_verification_status NOT NULL,
    api_call_id         uuid                  NOT NULL,
    record_locator      text                  NOT NULL,
    source_ref_json     jsonb                 NOT NULL,
    CONSTRAINT pk_company_supply_products PRIMARY KEY (id),
    CONSTRAINT uq_supply_products UNIQUE (api_call_id, record_locator, detail_product_no),
    CONSTRAINT ck_supply_products_no CHECK (btrim(detail_product_no) <> ''),
    CONSTRAINT ck_supply_products_name CHECK (btrim(detail_product_name) <> ''),
    CONSTRAINT ck_supply_products_record_locator CHECK (btrim(record_locator) <> ''),
    CONSTRAINT ck_supply_products_source_ref_object CHECK (jsonb_typeof(source_ref_json) = 'object'),
    CONSTRAINT ck_supply_products_source_ref CHECK (fn_check_source_ref_json(source_ref_json) IS TRUE)
);

CREATE INDEX ix_company_supply_products_company ON company_supply_products (company_id);


-- 096 인력 지표. 추가 전용 관측.
CREATE TABLE company_workforce_indicators
(
    id                  uuid                  NOT NULL,
    created_at          timestamptz           NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id          uuid                  NOT NULL,
    api_call_id         uuid                  NOT NULL,
    metric_code         text                  NOT NULL,
    value_raw           text                  NOT NULL,
    value_numeric       numeric(24, 6)        NULL,
    unit                text                  NULL,
    scope_json          jsonb                 NOT NULL,
    basis_date          date                  NULL,
    report_key          text                  NULL,
    source_order        integer               NOT NULL,
    verification_status d_verification_status NOT NULL,
    record_locator      text                  NOT NULL,
    source_ref_json     jsonb                 NOT NULL,
    CONSTRAINT pk_company_workforce_indicators PRIMARY KEY (id),
    CONSTRAINT uq_workforce_indicators UNIQUE (api_call_id, record_locator, metric_code, source_order),
    CONSTRAINT ck_workforce_metric_code CHECK (btrim(metric_code) <> ''),
    CONSTRAINT ck_workforce_value_raw CHECK (btrim(value_raw) <> ''),
    CONSTRAINT ck_workforce_scope_object CHECK (jsonb_typeof(scope_json) = 'object'),
    CONSTRAINT ck_workforce_source_order CHECK (source_order >= 0),
    CONSTRAINT ck_workforce_record_locator CHECK (btrim(record_locator) <> ''),
    CONSTRAINT ck_workforce_source_ref_object CHECK (jsonb_typeof(source_ref_json) = 'object'),
    CONSTRAINT ck_workforce_source_ref CHECK (fn_check_source_ref_json(source_ref_json) IS TRUE)
);

CREATE INDEX ix_company_workforce_indicators_company ON company_workforce_indicators (company_id);


-- 097 감사 관측. 추가 전용 관측.
CREATE TABLE company_audit_observations
(
    id                  uuid                  NOT NULL,
    created_at          timestamptz           NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id          uuid                  NOT NULL,
    api_call_id         uuid                  NOT NULL,
    auditor_name        text                  NULL,
    opinion_text        text                  NULL,
    basis_date          date                  NULL,
    report_key          text                  NULL,
    source_order        integer               NOT NULL,
    verification_status d_verification_status NOT NULL,
    record_locator      text                  NOT NULL,
    source_ref_json     jsonb                 NOT NULL,
    CONSTRAINT pk_company_audit_observations PRIMARY KEY (id),
    CONSTRAINT uq_audit_observations UNIQUE (api_call_id, record_locator, source_order),
    CONSTRAINT ck_audit_obs_source_order CHECK (source_order >= 0),
    CONSTRAINT ck_audit_obs_record_locator CHECK (btrim(record_locator) <> ''),
    CONSTRAINT ck_audit_obs_source_ref_object CHECK (jsonb_typeof(source_ref_json) = 'object'),
    CONSTRAINT ck_audit_obs_source_ref CHECK (fn_check_source_ref_json(source_ref_json) IS TRUE)
);

CREATE INDEX ix_company_audit_observations_company ON company_audit_observations (company_id);


-- 098 사업자 상태 상세(국세청). 044 확인 결과 1건당 하나, 같은 기업만.
CREATE TABLE company_business_status_details
(
    id                      uuid        NOT NULL,
    created_at              timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id              uuid        NOT NULL,
    company_verification_id uuid        NOT NULL,
    invoice_applied_date    date        NULL,
    previous_tax_type_name  text        NULL,
    previous_tax_type_code  text        NULL,
    utcc_flag_raw           text        NULL,
    checked_at              timestamptz NOT NULL,
    api_call_id             uuid        NOT NULL,
    record_locator          text        NOT NULL,
    source_ref_json         jsonb       NOT NULL,
    CONSTRAINT pk_company_business_status_details PRIMARY KEY (id),
    CONSTRAINT uq_business_status_details_verification UNIQUE (company_verification_id),
    CONSTRAINT ck_business_status_record_locator CHECK (btrim(record_locator) <> ''),
    CONSTRAINT ck_business_status_source_ref_object CHECK (jsonb_typeof(source_ref_json) = 'object'),
    CONSTRAINT ck_business_status_source_ref CHECK (fn_check_source_ref_json(source_ref_json) IS TRUE)
);

CREATE INDEX ix_company_business_status_details_company ON company_business_status_details (company_id);


-- FK(ERD 6.1: 테이블을 먼저 만든 뒤 등록). 모두 ON DELETE/UPDATE RESTRICT.
ALTER TABLE company_workplaces
    ADD CONSTRAINT fk_workplaces_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_employment_snapshots
    ADD CONSTRAINT fk_employment_workplace FOREIGN KEY (company_workplace_id)
        REFERENCES company_workplaces (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_employment_candidate FOREIGN KEY (company_match_candidate_id)
        REFERENCES company_match_candidates (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_employment_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_financial_statements
    ADD CONSTRAINT fk_fin_statements_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_fin_statements_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_financial_accounts
    ADD CONSTRAINT fk_fin_accounts_statement FOREIGN KEY (company_financial_statement_id)
        REFERENCES company_financial_statements (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_fin_accounts_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_disclosures
    ADD CONSTRAINT fk_disclosures_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_disclosures_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_procurement_registrations
    ADD CONSTRAINT fk_proc_reg_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_proc_reg_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_sanction_checks
    ADD CONSTRAINT fk_sanction_checks_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_sanction_checks_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_sanction_records
    ADD CONSTRAINT fk_sanction_records_check FOREIGN KEY (company_sanction_check_id)
        REFERENCES company_sanction_checks (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_addresses
    ADD CONSTRAINT fk_addresses_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_addresses_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_listings
    ADD CONSTRAINT fk_listings_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_listings_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE dart_employee_statuses
    ADD CONSTRAINT fk_dart_emp_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_dart_emp_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE dart_audits
    ADD CONSTRAINT fk_dart_audits_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_dart_audits_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_industry_registrations
    ADD CONSTRAINT fk_industry_reg_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_industry_reg_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_supply_products
    ADD CONSTRAINT fk_supply_products_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_supply_products_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_workforce_indicators
    ADD CONSTRAINT fk_workforce_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_workforce_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_audit_observations
    ADD CONSTRAINT fk_audit_obs_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_audit_obs_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 사업자 상태 상세는 같은 기업의 확인 결과만 가리킨다(복합 FK). 단일 FK는 두지 않는다.
ALTER TABLE company_business_status_details
    ADD CONSTRAINT fk_business_status_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_business_status_verification FOREIGN KEY (company_verification_id, company_id)
        REFERENCES company_verifications (id, company_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_business_status_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

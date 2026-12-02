-- ERD 2026-10-28의 034·039. 기존 d_organization_role과 공통 JSON 함수를 재사용한다.
-- 원천별 role 매핑은 수집 서비스에서 확인한다. 미확인 역할을 기존 값으로 임의 치환하지 않는다.
-- 034→016 FK만 order_plan 생성 후 추가한다. api_call 역조회 인덱스는 ERD의 초기 보류를 유지한다.
CREATE TABLE order_plan_organization (
    id uuid NOT NULL PRIMARY KEY,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    order_plan_id uuid NOT NULL,
    public_organization_id uuid NULL,
    role d_organization_role NOT NULL,
    source_organization_code text NULL,
    source_organization_name text NOT NULL CHECK (btrim(source_organization_name) <> ''),
    jurisdiction_code text NULL,
    jurisdiction_name text NULL,
    department_name text NULL,
    contact_name text NULL,
    contact_tel text NULL,
    observation_version bigint NOT NULL CHECK (observation_version > 0),
    api_call_id uuid NOT NULL,
    record_locator text NOT NULL CHECK (btrim(record_locator) <> ''),
    source_ref_json jsonb NOT NULL
        CHECK (jsonb_typeof(source_ref_json) = 'object')
        CHECK (fn_check_source_ref_json(source_ref_json) IS TRUE),
    source_field_path text NOT NULL CHECK (btrim(source_field_path) <> ''),
    UNIQUE (order_plan_id, observation_version, api_call_id, record_locator, source_field_path, role)
);
CREATE INDEX ix_order_plan_organization_public_organization
    ON order_plan_organization (public_organization_id) WHERE public_organization_id IS NOT NULL;

CREATE TABLE pre_spec_organization (
    id uuid NOT NULL PRIMARY KEY,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    pre_spec_id uuid NOT NULL,
    public_organization_id uuid NULL,
    role d_organization_role NOT NULL,
    source_organization_name text NULL,
    contact_name text NULL,
    contact_tel text NULL,
    observation_version bigint NOT NULL CHECK (observation_version > 0),
    api_call_id uuid NOT NULL,
    record_locator text NOT NULL CHECK (btrim(record_locator) <> ''),
    source_ref_json jsonb NOT NULL
        CHECK (jsonb_typeof(source_ref_json) = 'object')
        CHECK (fn_check_source_ref_json(source_ref_json) IS TRUE),
    source_field_path text NOT NULL CHECK (btrim(source_field_path) <> ''),
    UNIQUE (pre_spec_id, observation_version, api_call_id, record_locator, source_field_path, role)
);
CREATE INDEX ix_pre_spec_organization_public_organization
    ON pre_spec_organization (public_organization_id) WHERE public_organization_id IS NOT NULL;

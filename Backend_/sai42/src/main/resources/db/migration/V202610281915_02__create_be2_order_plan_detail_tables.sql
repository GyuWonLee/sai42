-- 036 order_plan_product·037 order_plan_spec_item·038 order_plan_construction_detail — 발주계획 하위 원천 관측(ERD v4 6.1 2단계)
--
-- 기준: 통합 ERD 최종 v4(2026-10-28 개정본) 036~038.
-- - source_ref_json·raw_values_json 구조 검사는 공통 함수 fn_check_source_ref_json·fn_check_raw_values_json
--   (BE1 공통 V202610271650_00, V202610281800_00에서 완화)을 재사용한다. BE2에서 다시 만들지 않는다. CHECK는 IS TRUE로 닫는다.
-- - api_call_id 실제 존재는 FK(V202610281916_02)로, JSON 안 api_call_id와 컬럼 값의 일치는 서비스에서 확인한다.
-- - order_plan_id FK는 보류다. 016 order_plan이 d_order_plan_procurement_method 값 미정으로 아직 없다.
--   016을 만들 때 036~038 → 016 FK를 별도 마이그레이션으로 등록한다.
-- - api_call_id 역조회 인덱스(ix_*_api_call)는 ERD가 "GC 활성화 시 생성, 초기 보류"로 정해 만들지 않는다.
-- - id는 앱이 발급한다(DEFAULT 없음).

-- ---------------------------------------------------------------------------
-- 036 order_plan_product — 발주계획 품목
-- ---------------------------------------------------------------------------
CREATE TABLE order_plan_product (
    id                           uuid           NOT NULL,
    created_at                   timestamptz    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    order_plan_id                uuid           NOT NULL,
    product_classification_no    text           NULL,
    product_classification_name  text           NULL,
    detail_product_no            text           NULL,
    detail_product_name          text           NULL,
    quantity_numeric             numeric(24, 6) NULL CHECK (quantity_numeric >= 0),
    quantity_text                text           NULL,
    unit                         text           NULL,
    usage_text                   text           NULL,
    item_order                   integer        NOT NULL CHECK (item_order >= 0),
    observation_version          bigint         NOT NULL CHECK (observation_version > 0),
    api_call_id                  uuid           NOT NULL,
    record_locator               text           NOT NULL CHECK (btrim(record_locator) <> ''),
    source_ref_json              jsonb          NOT NULL
        CHECK (jsonb_typeof(source_ref_json) = 'object')
        CHECK (fn_check_source_ref_json(source_ref_json) IS TRUE),
    source_field_path            text           NOT NULL CHECK (btrim(source_field_path) <> ''),
    CONSTRAINT pk_order_plan_product PRIMARY KEY (id),
    UNIQUE (order_plan_id, observation_version, api_call_id, record_locator, source_field_path, item_order)
);

-- ---------------------------------------------------------------------------
-- 037 order_plan_spec_item — 발주계획 규격 항목
-- ---------------------------------------------------------------------------
CREATE TABLE order_plan_spec_item (
    id                     uuid        NOT NULL,
    created_at             timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    order_plan_id          uuid        NOT NULL,
    item_order             integer     NOT NULL CHECK (item_order >= 0),
    item_name              text        NOT NULL CHECK (btrim(item_name) <> ''),
    item_contents          text        NULL,
    source_name_field      text        NOT NULL CHECK (btrim(source_name_field) <> ''),
    source_contents_field  text        NOT NULL CHECK (btrim(source_contents_field) <> ''),
    observation_version    bigint      NOT NULL CHECK (observation_version > 0),
    api_call_id            uuid        NOT NULL,
    record_locator         text        NOT NULL CHECK (btrim(record_locator) <> ''),
    source_ref_json        jsonb       NOT NULL
        CHECK (jsonb_typeof(source_ref_json) = 'object')
        CHECK (fn_check_source_ref_json(source_ref_json) IS TRUE),
    source_field_path      text        NOT NULL CHECK (btrim(source_field_path) <> ''),
    CONSTRAINT pk_order_plan_spec_item PRIMARY KEY (id),
    UNIQUE (order_plan_id, observation_version, api_call_id, record_locator, source_field_path, item_order)
);

-- ---------------------------------------------------------------------------
-- 038 order_plan_construction_detail — 발주계획 공사 상세(발주계획당 1행)
-- ---------------------------------------------------------------------------
CREATE TABLE order_plan_construction_detail (
    id                        uuid        NOT NULL,
    created_at                timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    order_plan_id             uuid        NOT NULL,
    construction_region_name  text        NULL,
    construction_type_name    text        NULL,
    budget_division_code      text        NULL,
    design_reading_place      text        NULL,
    recruit_registration_no   text        NULL,
    observation_refs_json     jsonb       NOT NULL CHECK (jsonb_typeof(observation_refs_json) = 'array'),
    api_call_id               uuid        NOT NULL,
    record_locator            text        NOT NULL CHECK (btrim(record_locator) <> ''),
    source_ref_json           jsonb       NOT NULL
        CHECK (jsonb_typeof(source_ref_json) = 'object')
        CHECK (fn_check_source_ref_json(source_ref_json) IS TRUE),
    raw_values_json           jsonb       NULL
        CHECK (jsonb_typeof(raw_values_json) = 'object')
        CHECK (raw_values_json IS NULL OR (fn_check_raw_values_json(raw_values_json) IS TRUE)),
    CONSTRAINT pk_order_plan_construction_detail PRIMARY KEY (id),
    UNIQUE (order_plan_id)
);

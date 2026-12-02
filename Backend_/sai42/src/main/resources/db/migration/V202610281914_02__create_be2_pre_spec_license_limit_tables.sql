-- 018 pre_spec·029 notice_license_limit — 원천 원본 값(raw_values_json)을 보존하는 BE2 테이블(ERD v4 6.1 2단계)
--
-- 기준: 통합 ERD 최종 v4(2026-10-28 개정본) 018·029.
-- - raw_values_json 구조 검사는 공통 함수 fn_check_raw_values_json(BE1 공통 V202610271650_00, V202610281800_00에서 완화)을
--   재사용한다. BE2에서 다시 만들지 않는다. 함수는 STRICT라 SQL NULL에 NULL을 돌려주므로 CHECK는 IS TRUE로 닫는다.
-- - 저장 전 인증키 마스킹·제거는 서비스(SensitiveDataMasker)에서 한다. 함수는 남은 인증키 이름을 거절하는 마지막 방어선이다.
-- - FK(029 → 028, 021 → 018, 030 → 029)는 V202610281916_02에서 등록한다.
-- - id는 앱이 발급한다(DEFAULT 없음).

-- ---------------------------------------------------------------------------
-- 018 pre_spec — 사전규격(원천 등록번호 단위)
-- ---------------------------------------------------------------------------
CREATE TABLE pre_spec (
    id                           uuid           NOT NULL,
    created_at                   timestamptz    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    source_system                text           NOT NULL CHECK (btrim(source_system) <> ''),
    registration_no              text           NOT NULL CHECK (btrim(registration_no) <> ''),
    business_division_name       text           NULL,
    reference_no                 text           NULL,
    product_classification_name  text           NULL,
    assigned_budget              numeric(24, 4) NULL,
    received_at                  timestamptz    NULL,
    opinion_deadline_at          timestamptz    NULL,
    is_software_business         boolean        NULL,
    source_registered_at         timestamptz    NULL,
    source_changed_at            timestamptz    NULL,
    product_details_json         jsonb          NULL CHECK (jsonb_typeof(product_details_json) = 'object'),
    observation_version          bigint         NOT NULL CHECK (observation_version > 0),
    source_refs_json             jsonb          NOT NULL CHECK (jsonb_typeof(source_refs_json) = 'array'),
    raw_values_json              jsonb          NULL
        CHECK (jsonb_typeof(raw_values_json) = 'object')
        CHECK (raw_values_json IS NULL OR (fn_check_raw_values_json(raw_values_json) IS TRUE)),
    CONSTRAINT pk_pre_spec PRIMARY KEY (id),
    UNIQUE (source_system, registration_no)
);

-- ---------------------------------------------------------------------------
-- 029 notice_license_limit — 업종·면허 제한 그룹 안의 제한 항목
-- ---------------------------------------------------------------------------
CREATE TABLE notice_license_limit (
    id                             uuid        NOT NULL,
    created_at                     timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    notice_license_limit_group_id  uuid        NOT NULL,
    source_limit_no                text        NOT NULL CHECK (btrim(source_limit_no) <> ''),
    license_limit_name             text        NOT NULL CHECK (btrim(license_limit_name) <> ''),
    source_registered_at           timestamptz NULL,
    canonical_item_id              text        NOT NULL CHECK (btrim(canonical_item_id) <> ''),
    raw_values_json                jsonb       NULL
        CHECK (jsonb_typeof(raw_values_json) = 'object')
        CHECK (raw_values_json IS NULL OR (fn_check_raw_values_json(raw_values_json) IS TRUE)),
    CONSTRAINT pk_notice_license_limit PRIMARY KEY (id),
    UNIQUE (notice_license_limit_group_id, canonical_item_id)
);

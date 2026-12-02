-- 024 공고 기관·025 공고 금액 보완(ERD 담당 수용, 2026-11-03)
--
-- 1) 024 notice_organization
--    - 기관 원장(023) 참조를 NULL 허용으로 바꾼다. 원천에 기관 코드가 없고 이름만 있어도 공고별 원문 이름을 저장한다.
--    - 원천 기관 코드 원문을 source_organization_code에 보존한다.
--    - 코드가 있으면 반드시 023에 연결한다(코드 있는데 원장 없음 금지). 023에 임의 기관 코드를 만들지 않는다.
--    - 기존 FK(fk_notice_organization_public_organization)·UNIQUE(opportunity_revision_id, canonical_item_id)는 그대로다.
-- 2) 025 notice_amount
--    - 금액 종류에 VAT(원천 VAT, 부가가치세)를 추가해 별도 행으로 보존한다.
--      추정가격(ESTIMATED_PRICE)·배정예산(ALLOCATED_BUDGET)과 합치거나 대체하지 않는다.
--
-- 기존 마이그레이션(V202610281918_02·V202610281919_02)은 수정하지 않는다. 기존 행은 영향이 없다
-- (기존 024 행은 모두 원장 연결이 있고 source_organization_code는 NULL로 남아 제약을 만족한다).

ALTER TABLE notice_organization
    ALTER COLUMN public_organization_id DROP NOT NULL;

ALTER TABLE notice_organization
    ADD COLUMN source_organization_code text NULL;

ALTER TABLE notice_organization
    ADD CONSTRAINT ck_notice_organization_source_code_not_blank
        CHECK (source_organization_code IS NULL OR btrim(source_organization_code) <> '');

ALTER TABLE notice_organization
    ADD CONSTRAINT ck_notice_organization_code_requires_registry
        CHECK (public_organization_id IS NOT NULL OR source_organization_code IS NULL);

-- CREATE DOMAIN의 이름 없는 CHECK는 PostgreSQL이 d_notice_amount_amount_type_check로 이름 붙인다.
ALTER DOMAIN d_notice_amount_amount_type
    DROP CONSTRAINT d_notice_amount_amount_type_check;

ALTER DOMAIN d_notice_amount_amount_type
    ADD CONSTRAINT d_notice_amount_amount_type_check
        CHECK (VALUE IN ('ESTIMATED_PRICE', 'ALLOCATED_BUDGET', 'VAT'));

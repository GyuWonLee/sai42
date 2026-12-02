-- 059 관심 분야 코드에 그룹·구분을, 058 기업 관심 분야에 변경자를 추가(68번 티켓, 2026-11-01).
-- 관심 분야는 그룹+세부 2단계이고 기업은 그룹·세부 중 자유롭게 고른다(10/31 회의). 그룹도 코드 한 행이며
-- 세부는 parent_field_id로 그룹을 가리킨다. 2단계 제한은 코드를 마이그레이션으로만 넣으므로 DB 제약 대신 데이터로 지킨다.
-- 코드 값은 BE2 협의 후 별도 마이그레이션으로 넣는다.

-- BE1 업무 사전(ERD 2.4.6)
CREATE DOMAIN d_business_fields_field_kind AS text
    CHECK (VALUE IN ('TECH', 'INDUSTRY'));

-- 059: 기존 행이 있으면 기술(TECH) 그룹으로 둔다(운영은 코드 미입력 상태).
ALTER TABLE business_fields
    ADD COLUMN parent_field_id uuid NULL,
    ADD COLUMN field_kind      d_business_fields_field_kind NULL;

UPDATE business_fields
SET field_kind = 'TECH'
WHERE field_kind IS NULL;

ALTER TABLE business_fields
    ALTER COLUMN field_kind SET NOT NULL,
    ADD CONSTRAINT uq_business_fields_id_field_kind UNIQUE (id, field_kind),
    ADD CONSTRAINT ck_business_fields_parent_not_self CHECK (parent_field_id IS NULL OR parent_field_id <> id),
    -- 세부는 같은 구분의 그룹 아래에만 둔다. 그룹(parent_field_id NULL)은 검사하지 않는다(MATCH SIMPLE).
    ADD CONSTRAINT fk_business_fields_parent FOREIGN KEY (parent_field_id, field_kind)
        REFERENCES business_fields (id, field_kind) ON DELETE RESTRICT ON UPDATE RESTRICT;

CREATE INDEX ix_business_fields_parent ON business_fields (parent_field_id) WHERE parent_field_id IS NOT NULL;

-- 058: 변경자. 변경은 목록 전체를 같은 변경자·시각으로 다시 넣으므로 어느 행이든 마지막 변경자·시각이다.
-- 기존 행이 있으면 그 기업에 가장 먼저 연결된 회원(처음 관심 분야를 고른 가입자)으로 채운다.
ALTER TABLE company_interest_fields
    ADD COLUMN selected_by_user_id uuid NULL;

UPDATE company_interest_fields i
SET selected_by_user_id = (SELECT m.user_id
                           FROM company_members m
                           WHERE m.company_id = i.company_id
                           ORDER BY m.created_at, m.id
                           LIMIT 1)
WHERE i.selected_by_user_id IS NULL;

ALTER TABLE company_interest_fields
    ALTER COLUMN selected_by_user_id SET NOT NULL,
    ADD CONSTRAINT fk_company_interest_fields_selected_by FOREIGN KEY (selected_by_user_id)
        REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

CREATE INDEX ix_company_interest_fields_selected_by ON company_interest_fields (selected_by_user_id);

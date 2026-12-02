-- 124 opportunity_classifications — 공고 버전별 서비스 범위·TECH 관심 분야 분류(ERD 최종 v4 124, NTC-002 v1)
--
-- - 공고 버전(003, 신청 단위 버전 포함)마다 한 행(UNIQUE). 행이 없으면 "분류 미실행·실패"(분류 미준비)이고,
--   IN_SERVICE_SCOPE + 코드 [] 는 "범위 안·코드 없음(정상 미매칭)"이다. 둘을 섞지 않는다.
-- - scope_status 값은 ERD에 "팀 확정 사전"으로만 있어 BE2 v1 제안 값을 둔다(API 7.1 scope 필터 값과 같음):
--   IN_SERVICE_SCOPE / OUT_OF_SERVICE_SCOPE / REVIEW_REQUIRED(경계 사례, 추천 제외·내부 검토).
-- - business_field_codes_json: [{"code","parentCode","level":"DETAIL|GROUP_ONLY","matched":[...]}] — TECH만(v1).
--   코드는 059 business_fields.field_code(코드표 v1 = V202611031500_02). 유도 부모 그룹은 따로 넣지 않는다.
-- - rules_version: BE2 분류 규칙 버전(코드표 버전 포함). model_version: AI 분류가 붙을 때만(규칙 분류는 NULL).
-- - 재분류·채택 이력(B안 R/S0)은 별도 협의. v1은 버전당 한 번 기록하고 바꾸지 않는다.
CREATE DOMAIN d_opportunity_classifications_scope_status AS text
    CHECK (VALUE IN ('IN_SERVICE_SCOPE', 'OUT_OF_SERVICE_SCOPE', 'REVIEW_REQUIRED'));

CREATE TABLE opportunity_classifications (
    id                        uuid        NOT NULL,
    created_at                timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    opportunity_revision_id   uuid        NOT NULL,
    scope_status              d_opportunity_classifications_scope_status NOT NULL,
    business_field_codes_json jsonb       NOT NULL CHECK (jsonb_typeof(business_field_codes_json) = 'array'),
    classification_reason     text        NOT NULL CHECK (btrim(classification_reason) <> ''),
    basis_refs_json           jsonb       NOT NULL CHECK (jsonb_typeof(basis_refs_json) = 'array'),
    model_version             text        NULL,
    rules_version             text        NOT NULL CHECK (btrim(rules_version) <> ''),
    canonical_path            text        NOT NULL CHECK (btrim(canonical_path) <> ''),
    CONSTRAINT pk_opportunity_classifications PRIMARY KEY (id),
    CONSTRAINT uq_opportunity_classifications_revision UNIQUE (opportunity_revision_id),
    CONSTRAINT fk_opportunity_classifications_revision FOREIGN KEY (opportunity_revision_id)
        REFERENCES opportunity_revision (id) ON DELETE RESTRICT ON UPDATE RESTRICT
);

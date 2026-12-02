-- 010 eligibility_rule — 공고 버전의 자격 조건 트리(ERD v4 6.1 2단계)
--
-- 기준: 통합 ERD 최종 v4(2026-10-28 개정본) 010, rule_kind는 V202610291911_02.
-- - application_scope·subject_role·logical_operator는 기존 DOMAIN(d_application_scope·d_subject_role·d_logical_operator)을
--   그대로 쓴다. AI 예시 값을 사전에 추가하지 않는다. 대응 값이 없으면 review_required로 남긴다(서비스 규칙).
-- - 적용 문맥(application_scope·subject_role)은 노드마다 NOT NULL로 명시하며 상위 노드에서 상속하지 않는다.
-- - basis_date는 기준일을 확정할 수 없으면 NULL이고 원문은 predicate_json에 보존한다(구조는 제안 단계).
-- - 상위 체인 순환 금지, 확정 버전 쓰기 거절, NOT 자식 1개·AND/OR 최소 자식 수(판정정책 버전), 공고 버전 소속 일치는
--   합의 3번에 따라 서비스 코드로 구현한다(docs/backend/service-rules.md BE2 14절).
-- - FK(010 → 003, 상위 항목 복합 FK)는 V202610291913_02에서 등록한다.
-- - id는 앱이 발급한다(DEFAULT 없음).

CREATE TABLE eligibility_rule (
    id                      uuid                         NOT NULL,
    created_at              timestamptz                  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    opportunity_revision_id uuid                         NOT NULL,
    parent_rule_id          uuid                         NULL,
    item_id                 text                         NOT NULL CHECK (btrim(item_id) <> ''),
    rule_kind               d_eligibility_rule_rule_kind NOT NULL,
    logical_operator        d_logical_operator           NULL,
    rule_order              integer                      NOT NULL CHECK (rule_order >= 0),
    title                   text                         NOT NULL CHECK (btrim(title) <> ''),
    description             text                         NULL,
    predicate_json          jsonb                        NULL CHECK (jsonb_typeof(predicate_json) = 'object'),
    -- 값 컬럼: 스칼라·배열·객체 허용, JSON null만 거절
    required_value_json     jsonb                        NULL CHECK (jsonb_typeof(required_value_json) <> 'null'),
    application_scope       d_application_scope          NOT NULL,
    is_mandatory            boolean                      NOT NULL,
    review_required         boolean                      NOT NULL,
    canonical_path          text                         NOT NULL CHECK (btrim(canonical_path) <> ''),
    subject_role            d_subject_role               NOT NULL,
    basis_date              date                         NULL,
    CONSTRAINT pk_eligibility_rule PRIMARY KEY (id),
    UNIQUE (opportunity_revision_id, item_id),
    CHECK (parent_rule_id IS NULL OR parent_rule_id <> id),
    CHECK (rule_kind <> 'LOGICAL' OR logical_operator IS NOT NULL),
    -- 상위 항목 복합 FK(같은 공고 버전 보장)의 참조 대상
    CONSTRAINT uq_eligibility_rule_id_revision UNIQUE (id, opportunity_revision_id)
);

CREATE INDEX ix_eligibility_rule_parent
    ON eligibility_rule (parent_rule_id) WHERE parent_rule_id IS NOT NULL;

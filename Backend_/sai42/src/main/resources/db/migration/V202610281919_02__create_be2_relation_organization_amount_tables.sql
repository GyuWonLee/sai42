-- 004 opportunity_relation·024 notice_organization·025 notice_amount(ERD v4 6.1 2단계)
--
-- 기준: 통합 ERD 최종 v4(2026-10-28 개정본) 004·024·025, DOMAIN은 V202610281918_02.
-- - 004 트리거·지연 검증(대상 공고 튜플 일치, HAS_APPLICATION_UNIT 방향, 자식 버전 부모와 관계 1:1)은
--   합의 3번에 따라 서비스 코드로 구현한다(docs/backend/service-rules.md BE2 절). 관계를 만드는 업무 로직은 이 범위가 아니다.
-- - 025 amount는 원천 금액을 해석한 값이고 amount_raw는 원문이다. 부가세 기준은 별도 확인 사항이다.
-- - FK는 V202610281920_02에서 등록한다.
-- - id는 앱이 발급한다(DEFAULT 없음).

-- ---------------------------------------------------------------------------
-- 004 opportunity_relation — 공고 버전에서 다른 공고로 향하는 관계
-- ---------------------------------------------------------------------------
CREATE TABLE opportunity_relation (
    id                        uuid                  NOT NULL,
    created_at                timestamptz           NOT NULL DEFAULT CURRENT_TIMESTAMP,
    opportunity_revision_id   uuid                  NOT NULL,
    target_opportunity_id     uuid                  NULL,
    relation_type             d_relation_type       NOT NULL,
    target_source_system      text                  NOT NULL CHECK (btrim(target_source_system) <> ''),
    target_notice_no          text                  NULL,
    target_source_record_key  text                  NOT NULL CHECK (btrim(target_source_record_key) <> ''),
    target_source_unit_key    text                  NOT NULL DEFAULT '',
    target_notice_order       text                  NULL,
    source_refs_json          jsonb                 NOT NULL CHECK (jsonb_typeof(source_refs_json) = 'array'),
    verification_status       d_verification_status NOT NULL,
    CONSTRAINT pk_opportunity_relation PRIMARY KEY (id),
    UNIQUE (opportunity_revision_id, relation_type, target_source_system, target_source_record_key,
            target_source_unit_key)
);

CREATE INDEX ix_opp_relation_target
    ON opportunity_relation (target_opportunity_id, relation_type) WHERE target_opportunity_id IS NOT NULL;
CREATE INDEX ix_opp_relation_target_key
    ON opportunity_relation (target_source_system, target_source_record_key, target_source_unit_key);

-- ---------------------------------------------------------------------------
-- 024 notice_organization — 공고 버전의 기관과 역할
-- ---------------------------------------------------------------------------
CREATE TABLE notice_organization (
    id                        uuid                NOT NULL,
    created_at                timestamptz         NOT NULL DEFAULT CURRENT_TIMESTAMP,
    public_organization_id    uuid                NOT NULL,
    opportunity_revision_id   uuid                NOT NULL,
    role                      d_organization_role NOT NULL,
    source_organization_name  text                NOT NULL CHECK (btrim(source_organization_name) <> ''),
    contact_name              text                NULL,
    contact_tel               text                NULL,
    contact_email             text                NULL,
    canonical_item_id         text                NOT NULL CHECK (btrim(canonical_item_id) <> ''),
    CONSTRAINT pk_notice_organization PRIMARY KEY (id),
    UNIQUE (opportunity_revision_id, canonical_item_id)
);

CREATE INDEX ix_notice_org_public_org
    ON notice_organization (public_organization_id);

-- ---------------------------------------------------------------------------
-- 025 notice_amount — 공고 버전의 원천 금액
-- ---------------------------------------------------------------------------
CREATE TABLE notice_amount (
    id                       uuid                        NOT NULL,
    created_at               timestamptz                 NOT NULL DEFAULT CURRENT_TIMESTAMP,
    opportunity_revision_id  uuid                        NOT NULL,
    amount_type              d_notice_amount_amount_type NOT NULL,
    amount                   numeric(24, 4)              NULL CHECK (amount >= 0),
    amount_raw               text                        NOT NULL CHECK (btrim(amount_raw) <> ''),
    currency                 text                        NULL CHECK (currency ~ '^[A-Z]{3}$'),
    canonical_item_id        text                        NOT NULL CHECK (btrim(canonical_item_id) <> ''),
    CONSTRAINT pk_notice_amount PRIMARY KEY (id),
    UNIQUE (opportunity_revision_id, canonical_item_id)
);

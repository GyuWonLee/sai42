-- NTC-009 발주계획·사전규격 연계 — 016 order_plan, 035 order_plan_amount, 040 procurement_notice_link_evidence,
-- 017 order_plan_pre_spec_link, 019 pre_spec_notice_link, 020 order_plan_notice_link (ERD 최종 v4 2026-11-03)
--
-- - ERD에 "팀 확정 사전"으로만 있던 DOMAIN 6개는 2026-11-06 실호출(발주계획현황서비스 getOrderPlanSttusListServc,
--   사전규격정보서비스 getPublicPrcureThngInfoServc) 응답 값을 기준으로 BE2 잠정 값을 둔다. ERD 담당(BE3)에 공유하고
--   확정 값이 다르면 후속 마이그레이션으로 바꾼다.
--   * 조달 방식(prcrmntMethd): 원천 값 "중앙조달"·"자체조달" → CENTRAL·SELF, 그 밖·빈 값 → UNKNOWN
--   * 금액 종류: 발주계획 금액 필드 7개를 그대로 나눈다(합산·추정하지 않는다)
--   * 연결 방법: 원천이 공고번호 목록(bidNtceNoList)으로 명시한 경우(SOURCE_NOTICE_NO_LIST)와 수동(MANUAL)뿐이다.
--     기능명세 NTC-009 "연결 기준이 불명확한 건은 자동 연결하지 않는다"에 따라 이름·금액·기관 유사도로 추정 연결하지 않는다.
--   * 근거 매칭 방법: 공고번호 정확 일치(EXACT_NOTICE_NO), 목록 해석 실패(NONE)
-- - 016·035·036~038 원천 FK: 036~038의 order_plan_id FK는 V202610281915_02에서 016이 없어 보류했던 것을 여기서 건다.
-- - 019·020의 근거 일치(근거의 pre_spec_id/order_plan_id = 연결 행의 값)는 ERD "트리거·지연 검증"대로 트리거로 막는다.
-- - id는 앱이 발급한다(DEFAULT 없음).

CREATE DOMAIN d_order_plan_procurement_method AS text
    CHECK (VALUE IN ('CENTRAL', 'SELF', 'UNKNOWN'));

CREATE DOMAIN d_order_plan_amount_amount_type AS text
    CHECK (VALUE IN ('SUM_ORDER', 'CONTRACT', 'GOVERNMENT_SUPPLY_MATERIAL', 'ETC', 'THIS_YEAR_CONTRACT',
                     'NATIONAL_SUBSIDY', 'SUM_ORDER_USD'));

CREATE DOMAIN d_order_plan_pre_spec_link_link_method AS text
    CHECK (VALUE IN ('SOURCE_NOTICE_NO_LIST', 'MANUAL'));

CREATE DOMAIN d_pre_spec_notice_link_link_method AS text
    CHECK (VALUE IN ('SOURCE_NOTICE_NO_LIST', 'MANUAL'));

CREATE DOMAIN d_order_plan_notice_link_link_method AS text
    CHECK (VALUE IN ('SOURCE_NOTICE_NO_LIST', 'MANUAL'));

CREATE DOMAIN d_procurement_notice_link_evidence_match_method AS text
    CHECK (VALUE IN ('EXACT_NOTICE_NO', 'NONE'));

-- ---------------------------------------------------------------------------
-- 016 order_plan — 발주계획(통합번호·순번 단위)
-- ---------------------------------------------------------------------------
CREATE TABLE order_plan (
    id                      uuid           NOT NULL,
    created_at              timestamptz    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    source_system           text           NOT NULL CHECK (btrim(source_system) <> ''),
    plan_unified_no         text           NOT NULL CHECK (btrim(plan_unified_no) <> ''),
    plan_sequence           text           NOT NULL CHECK (btrim(plan_sequence) <> ''),
    business_name           text           NOT NULL CHECK (btrim(business_name) <> ''),
    business_division_code  text           NULL,
    business_division_name  text           NULL,
    business_type_code      text           NULL,
    business_type_name      text           NULL,
    plan_year               integer        NULL CHECK (plan_year BETWEEN 1900 AND 2200),
    plan_month              integer        NULL CHECK (plan_month BETWEEN 1 AND 12),
    published_at            timestamptz    NULL,
    source_changed_at       timestamptz    NULL,
    procurement_method      d_order_plan_procurement_method NULL,
    contract_method_name    text           NULL,
    specification_text      text           NULL,
    usage_text              text           NULL,
    remarks                 text           NULL,
    detail_url              text           NULL,
    is_notice_published     boolean        NULL,
    has_attachment          boolean        NULL,
    notice_no_list_raw      text           NULL,
    observation_version     bigint         NOT NULL CHECK (observation_version > 0),
    source_refs_json        jsonb          NOT NULL CHECK (jsonb_typeof(source_refs_json) = 'array'),
    CONSTRAINT pk_order_plan PRIMARY KEY (id),
    CONSTRAINT uq_order_plan_source UNIQUE (source_system, plan_unified_no, plan_sequence)
);

-- ---------------------------------------------------------------------------
-- 035 order_plan_amount — 발주계획 금액(종류별, 관측 버전별)
-- ---------------------------------------------------------------------------
CREATE TABLE order_plan_amount (
    id                   uuid           NOT NULL,
    created_at           timestamptz    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    order_plan_id        uuid           NOT NULL,
    amount_type          d_order_plan_amount_amount_type NOT NULL,
    amount               numeric(24, 4) NULL CHECK (amount >= 0),
    amount_raw           text           NOT NULL CHECK (btrim(amount_raw) <> ''),
    currency             text           NULL CHECK (currency ~ '^[A-Z]{3}$'),
    observation_version  bigint         NOT NULL CHECK (observation_version > 0),
    api_call_id          uuid           NOT NULL,
    record_locator       text           NOT NULL CHECK (btrim(record_locator) <> ''),
    source_ref_json      jsonb          NOT NULL
        CHECK (jsonb_typeof(source_ref_json) = 'object')
        CHECK (fn_check_source_ref_json(source_ref_json) IS TRUE),
    source_field_path    text           NOT NULL CHECK (btrim(source_field_path) <> ''),
    CONSTRAINT pk_order_plan_amount PRIMARY KEY (id),
    UNIQUE (order_plan_id, observation_version, api_call_id, record_locator, source_field_path, amount_type),
    CONSTRAINT fk_order_plan_amount_order_plan FOREIGN KEY (order_plan_id)
        REFERENCES order_plan (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_order_plan_amount_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call (id) ON DELETE RESTRICT ON UPDATE RESTRICT
);

-- ---------------------------------------------------------------------------
-- 040 procurement_notice_link_evidence — 원천 공고번호 목록 한 칸(발주계획 또는 사전규격 한쪽)
-- ---------------------------------------------------------------------------
CREATE TABLE procurement_notice_link_evidence (
    id                 uuid          NOT NULL,
    created_at         timestamptz   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    order_plan_id      uuid          NULL,
    pre_spec_id        uuid          NULL,
    api_call_id        uuid          NOT NULL,
    source_list_index  integer       NULL CHECK (source_list_index >= 0),
    parse_status       d_parse_status NOT NULL,
    match_method       d_procurement_notice_link_evidence_match_method NOT NULL,
    confidence         numeric(6, 5) NULL CHECK (confidence BETWEEN 0 AND 1),
    match_basis_json   jsonb         NULL CHECK (jsonb_typeof(match_basis_json) = 'object'),
    record_locator     text          NOT NULL CHECK (btrim(record_locator) <> ''),
    source_ref_json    jsonb         NOT NULL
        CHECK (jsonb_typeof(source_ref_json) = 'object')
        CHECK (fn_check_source_ref_json(source_ref_json) IS TRUE),
    raw_values_json    jsonb         NOT NULL
        CHECK (jsonb_typeof(raw_values_json) = 'object')
        CHECK (fn_check_raw_values_json(raw_values_json) IS TRUE),
    CONSTRAINT pk_procurement_notice_link_evidence PRIMARY KEY (id),
    CONSTRAINT ck_procurement_notice_link_evidence_one_parent CHECK (num_nonnulls(order_plan_id, pre_spec_id) = 1),
    CONSTRAINT fk_procurement_notice_link_evidence_order_plan FOREIGN KEY (order_plan_id)
        REFERENCES order_plan (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_procurement_notice_link_evidence_pre_spec FOREIGN KEY (pre_spec_id)
        REFERENCES pre_spec (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_procurement_notice_link_evidence_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call (id) ON DELETE RESTRICT ON UPDATE RESTRICT
);

CREATE INDEX ix_procurement_notice_link_evidence_order_plan
    ON procurement_notice_link_evidence (order_plan_id) WHERE order_plan_id IS NOT NULL;
CREATE INDEX ix_procurement_notice_link_evidence_pre_spec
    ON procurement_notice_link_evidence (pre_spec_id) WHERE pre_spec_id IS NOT NULL;

-- ---------------------------------------------------------------------------
-- 017 order_plan_pre_spec_link
-- ---------------------------------------------------------------------------
CREATE TABLE order_plan_pre_spec_link (
    id                   uuid          NOT NULL,
    created_at           timestamptz   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    order_plan_id        uuid          NOT NULL,
    pre_spec_id          uuid          NOT NULL,
    link_method          d_order_plan_pre_spec_link_link_method NOT NULL,
    confidence           numeric(6, 5) NULL CHECK (confidence BETWEEN 0 AND 1),
    verification_status  d_verification_status NOT NULL,
    linked_at            timestamptz   NOT NULL,
    is_active            boolean       NOT NULL,
    basis_refs_json      jsonb         NOT NULL CHECK (jsonb_typeof(basis_refs_json) = 'array'),
    CONSTRAINT pk_order_plan_pre_spec_link PRIMARY KEY (id),
    CONSTRAINT fk_order_plan_pre_spec_link_order_plan FOREIGN KEY (order_plan_id)
        REFERENCES order_plan (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_order_plan_pre_spec_link_pre_spec FOREIGN KEY (pre_spec_id)
        REFERENCES pre_spec (id) ON DELETE RESTRICT ON UPDATE RESTRICT
);

CREATE UNIQUE INDEX uqx_order_plan_pre_spec_link_active
    ON order_plan_pre_spec_link (order_plan_id, pre_spec_id) WHERE is_active;
CREATE INDEX ix_order_plan_pre_spec_link_order_plan ON order_plan_pre_spec_link (order_plan_id);
CREATE INDEX ix_order_plan_pre_spec_link_pre_spec ON order_plan_pre_spec_link (pre_spec_id);

-- ---------------------------------------------------------------------------
-- 019 pre_spec_notice_link
-- ---------------------------------------------------------------------------
CREATE TABLE pre_spec_notice_link (
    id                                   uuid          NOT NULL,
    created_at                           timestamptz   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    pre_spec_id                          uuid          NOT NULL,
    opportunity_id                       uuid          NOT NULL,
    procurement_notice_link_evidence_id  uuid          NULL,
    link_method                          d_pre_spec_notice_link_link_method NOT NULL,
    confidence                           numeric(6, 5) NULL CHECK (confidence BETWEEN 0 AND 1),
    verification_status                  d_verification_status NOT NULL,
    linked_at                            timestamptz   NOT NULL,
    is_active                            boolean       NOT NULL,
    basis_refs_json                      jsonb         NOT NULL CHECK (jsonb_typeof(basis_refs_json) = 'array'),
    CONSTRAINT pk_pre_spec_notice_link PRIMARY KEY (id),
    CONSTRAINT fk_pre_spec_notice_link_pre_spec FOREIGN KEY (pre_spec_id)
        REFERENCES pre_spec (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_pre_spec_notice_link_opportunity FOREIGN KEY (opportunity_id)
        REFERENCES opportunity (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_pre_spec_notice_link_evidence FOREIGN KEY (procurement_notice_link_evidence_id)
        REFERENCES procurement_notice_link_evidence (id) ON DELETE RESTRICT ON UPDATE RESTRICT
);

CREATE UNIQUE INDEX uqx_pre_spec_notice_link_active
    ON pre_spec_notice_link (pre_spec_id, opportunity_id) WHERE is_active;
CREATE INDEX ix_pre_spec_notice_link_pre_spec ON pre_spec_notice_link (pre_spec_id);
CREATE INDEX ix_pre_spec_notice_link_opportunity ON pre_spec_notice_link (opportunity_id);
CREATE INDEX ix_pre_spec_notice_link_procurement_notice_link_evidence
    ON pre_spec_notice_link (procurement_notice_link_evidence_id)
    WHERE procurement_notice_link_evidence_id IS NOT NULL;

-- ---------------------------------------------------------------------------
-- 020 order_plan_notice_link
-- ---------------------------------------------------------------------------
CREATE TABLE order_plan_notice_link (
    id                                   uuid          NOT NULL,
    created_at                           timestamptz   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    order_plan_id                        uuid          NOT NULL,
    opportunity_id                       uuid          NOT NULL,
    procurement_notice_link_evidence_id  uuid          NULL,
    link_method                          d_order_plan_notice_link_link_method NOT NULL,
    confidence                           numeric(6, 5) NULL CHECK (confidence BETWEEN 0 AND 1),
    verification_status                  d_verification_status NOT NULL,
    linked_at                            timestamptz   NOT NULL,
    is_active                            boolean       NOT NULL,
    basis_refs_json                      jsonb         NOT NULL CHECK (jsonb_typeof(basis_refs_json) = 'array'),
    CONSTRAINT pk_order_plan_notice_link PRIMARY KEY (id),
    CONSTRAINT fk_order_plan_notice_link_order_plan FOREIGN KEY (order_plan_id)
        REFERENCES order_plan (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_order_plan_notice_link_opportunity FOREIGN KEY (opportunity_id)
        REFERENCES opportunity (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_order_plan_notice_link_evidence FOREIGN KEY (procurement_notice_link_evidence_id)
        REFERENCES procurement_notice_link_evidence (id) ON DELETE RESTRICT ON UPDATE RESTRICT
);

CREATE UNIQUE INDEX uqx_order_plan_notice_link_active
    ON order_plan_notice_link (order_plan_id, opportunity_id) WHERE is_active;
CREATE INDEX ix_order_plan_notice_link_order_plan ON order_plan_notice_link (order_plan_id);
CREATE INDEX ix_order_plan_notice_link_opportunity ON order_plan_notice_link (opportunity_id);
CREATE INDEX ix_order_plan_notice_link_procurement_notice_link_evidence
    ON order_plan_notice_link (procurement_notice_link_evidence_id)
    WHERE procurement_notice_link_evidence_id IS NOT NULL;

-- 019·020: 근거가 있으면 근거의 부모(사전규격·발주계획)가 연결 행과 같아야 한다(ERD 트리거·지연 검증)
CREATE FUNCTION fn_be2_check_notice_link_evidence() RETURNS trigger
    LANGUAGE plpgsql
AS
$$
DECLARE
    parent uuid;
BEGIN
    IF NEW.procurement_notice_link_evidence_id IS NULL THEN
        RETURN NEW;
    END IF;
    IF TG_TABLE_NAME = 'pre_spec_notice_link' THEN
        SELECT pre_spec_id INTO parent FROM procurement_notice_link_evidence
        WHERE id = NEW.procurement_notice_link_evidence_id;
        IF parent IS DISTINCT FROM NEW.pre_spec_id THEN
            RAISE EXCEPTION 'pre_spec_notice_link 근거의 pre_spec_id가 연결 행과 다릅니다'
                USING ERRCODE = 'check_violation';
        END IF;
    ELSE
        SELECT order_plan_id INTO parent FROM procurement_notice_link_evidence
        WHERE id = NEW.procurement_notice_link_evidence_id;
        IF parent IS DISTINCT FROM NEW.order_plan_id THEN
            RAISE EXCEPTION 'order_plan_notice_link 근거의 order_plan_id가 연결 행과 다릅니다'
                USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_pre_spec_notice_link_evidence
    BEFORE INSERT OR UPDATE OF pre_spec_id, procurement_notice_link_evidence_id ON pre_spec_notice_link
    FOR EACH ROW EXECUTE FUNCTION fn_be2_check_notice_link_evidence();

CREATE TRIGGER trg_order_plan_notice_link_evidence
    BEFORE INSERT OR UPDATE OF order_plan_id, procurement_notice_link_evidence_id ON order_plan_notice_link
    FOR EACH ROW EXECUTE FUNCTION fn_be2_check_notice_link_evidence();

-- ---------------------------------------------------------------------------
-- 036~038 → 016 FK(V202610281915_02에서 보류)
-- ---------------------------------------------------------------------------
ALTER TABLE order_plan_product
    ADD CONSTRAINT fk_order_plan_product_order_plan FOREIGN KEY (order_plan_id)
        REFERENCES order_plan (id) ON DELETE RESTRICT ON UPDATE RESTRICT;
ALTER TABLE order_plan_spec_item
    ADD CONSTRAINT fk_order_plan_spec_item_order_plan FOREIGN KEY (order_plan_id)
        REFERENCES order_plan (id) ON DELETE RESTRICT ON UPDATE RESTRICT;
ALTER TABLE order_plan_construction_detail
    ADD CONSTRAINT fk_order_plan_construction_detail_order_plan FOREIGN KEY (order_plan_id)
        REFERENCES order_plan (id) ON DELETE RESTRICT ON UPDATE RESTRICT;
-- 034도 016 생성 뒤로 미뤄 둔 FK(V202610291901_02)
ALTER TABLE order_plan_organization
    ADD CONSTRAINT fk_order_plan_organization_order_plan FOREIGN KEY (order_plan_id)
        REFERENCES order_plan (id) ON DELETE RESTRICT ON UPDATE RESTRICT;
-- 034·036·037 FK 조회는 UNIQUE(order_plan_id, ...) 선두 열 인덱스가, 038은 UNIQUE(order_plan_id)가 맡는다.

-- 018·029·036~038 관련 FK 등록(ERD v4 6.1 3단계)
--
-- 양쪽 테이블이 모두 있는 FK만 등록한다. 모두 ERD 정의 그대로 ON DELETE/UPDATE RESTRICT다.
-- 등록 보류(참조 대상 미생성)
--   - 036·037·038 → 016 order_plan(d_order_plan_procurement_method 값 미정)

-- 021 사전규격 첨부 → 018 사전규격
ALTER TABLE pre_spec_attachment
    ADD CONSTRAINT fk_pre_spec_attachment_pre_spec
        FOREIGN KEY (pre_spec_id)
        REFERENCES pre_spec (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 029 제한 항목 → 028 제한 그룹
ALTER TABLE notice_license_limit
    ADD CONSTRAINT fk_notice_license_limit_group
        FOREIGN KEY (notice_license_limit_group_id)
        REFERENCES notice_license_limit_group (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 030 허용 업종 → 029 제한 항목
ALTER TABLE notice_allowed_industry
    ADD CONSTRAINT fk_notice_allowed_industry_license_limit
        FOREIGN KEY (notice_license_limit_id)
        REFERENCES notice_license_limit (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 036~038 → 041 외부 API 호출 기록(BE1 공통 V202610261531_01)
ALTER TABLE order_plan_product
    ADD CONSTRAINT fk_order_plan_product_api_call
        FOREIGN KEY (api_call_id)
        REFERENCES api_call (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE order_plan_spec_item
    ADD CONSTRAINT fk_order_plan_spec_item_api_call
        FOREIGN KEY (api_call_id)
        REFERENCES api_call (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE order_plan_construction_detail
    ADD CONSTRAINT fk_order_plan_construction_detail_api_call
        FOREIGN KEY (api_call_id)
        REFERENCES api_call (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

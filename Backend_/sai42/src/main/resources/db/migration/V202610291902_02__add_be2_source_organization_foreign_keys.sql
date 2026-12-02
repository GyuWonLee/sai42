-- 034·039: 생성된 대상만 FK 연결. 034→016은 별도 후속 마이그레이션으로 추가한다.
ALTER TABLE order_plan_organization
    ADD CONSTRAINT fk_order_plan_organization_public_org FOREIGN KEY (public_organization_id)
        REFERENCES public_organization(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_order_plan_organization_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE pre_spec_organization
    ADD CONSTRAINT fk_pre_spec_organization_pre_spec FOREIGN KEY (pre_spec_id)
        REFERENCES pre_spec(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_pre_spec_organization_public_org FOREIGN KEY (public_organization_id)
        REFERENCES public_organization(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_pre_spec_organization_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 004·024·025 FK 등록(ERD v4 6.1 3단계)
--
-- 참조 대상이 모두 있으므로 ERD 정의 그대로 ON DELETE/UPDATE RESTRICT로 등록한다. 보류 FK 없음.

-- 004 공고 관계 → 003 출발 공고 버전, 002 대상 공고(미수집 상대는 NULL)
ALTER TABLE opportunity_relation
    ADD CONSTRAINT fk_opportunity_relation_revision
        FOREIGN KEY (opportunity_revision_id)
        REFERENCES opportunity_revision (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_opportunity_relation_target_opportunity
        FOREIGN KEY (target_opportunity_id)
        REFERENCES opportunity (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 024 공고 기관 → 023 공공기관, 003 공고 버전
ALTER TABLE notice_organization
    ADD CONSTRAINT fk_notice_organization_public_organization
        FOREIGN KEY (public_organization_id)
        REFERENCES public_organization (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_notice_organization_revision
        FOREIGN KEY (opportunity_revision_id)
        REFERENCES opportunity_revision (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 025 공고 금액 → 003 공고 버전
ALTER TABLE notice_amount
    ADD CONSTRAINT fk_notice_amount_revision
        FOREIGN KEY (opportunity_revision_id)
        REFERENCES opportunity_revision (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

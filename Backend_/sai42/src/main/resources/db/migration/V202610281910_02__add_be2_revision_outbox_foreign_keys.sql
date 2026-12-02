-- 003 opportunity_revision·139 notice_outbox_events 관련 BE2 FK 등록(ERD v4 6.1 3단계)
--
-- 이미 만든 BE2 테이블 사이의 FK만 등록한다. 모두 ERD 정의 그대로 ON DELETE/UPDATE RESTRICT다.
-- 아직 없는 테이블이 필요한 FK는 등록 보류다(참조 대상이 병합된 뒤 별도 마이그레이션으로 추가).
--   - 139 → BE1 companies(company_id)·users(requested_by_user_id)
--   - 003을 참조하는 BE2 미생성 테이블: 004·005·006·010·011·013·014·015·024·025·027·032·109·124
--   - 003을 참조하는 다른 담당 테이블: 101(BE3), 116(BE1), 147(담당 미정)

-- 003 공고 버전 → 002 공고
ALTER TABLE opportunity_revision
    ADD CONSTRAINT fk_opportunity_revision_opportunity
        FOREIGN KEY (opportunity_id)
        REFERENCES opportunity (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_opportunity_revision_parent
        FOREIGN KEY (parent_opportunity_revision_id)
        REFERENCES opportunity_revision (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 139 outbox → 002 공고
ALTER TABLE notice_outbox_events
    ADD CONSTRAINT fk_notice_outbox_events_opportunity
        FOREIGN KEY (opportunity_id)
        REFERENCES opportunity (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 012 평가 항목
ALTER TABLE evaluation_criterion
    ADD CONSTRAINT fk_evaluation_criterion_revision
        FOREIGN KEY (opportunity_revision_id)
        REFERENCES opportunity_revision (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 026 기초금액
ALTER TABLE notice_base_amount
    ADD CONSTRAINT fk_notice_base_amount_revision
        FOREIGN KEY (opportunity_revision_id)
        REFERENCES opportunity_revision (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 028 면허 제한 그룹
ALTER TABLE notice_license_limit_group
    ADD CONSTRAINT fk_notice_license_limit_group_revision
        FOREIGN KEY (opportunity_revision_id)
        REFERENCES opportunity_revision (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 031 지역 제한
ALTER TABLE notice_region_limit
    ADD CONSTRAINT fk_notice_region_limit_revision
        FOREIGN KEY (opportunity_revision_id)
        REFERENCES opportunity_revision (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 033 변경 이력
ALTER TABLE notice_change_history
    ADD CONSTRAINT fk_notice_change_history_revision
        FOREIGN KEY (opportunity_revision_id)
        REFERENCES opportunity_revision (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 106 제출 요구사항
ALTER TABLE submission_requirements
    ADD CONSTRAINT fk_submission_requirements_revision
        FOREIGN KEY (opportunity_revision_id)
        REFERENCES opportunity_revision (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 107 기업 공용 준비: 현재 기준 버전
ALTER TABLE application_checklists
    ADD CONSTRAINT fk_application_checklists_current_revision
        FOREIGN KEY (current_opportunity_revision_id)
        REFERENCES opportunity_revision (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 108 준비 항목: 최초 생성 버전
ALTER TABLE application_checklist_items
    ADD CONSTRAINT fk_acl_items_origin_revision
        FOREIGN KEY (origin_opportunity_revision_id)
        REFERENCES opportunity_revision (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 123 공고 일정
ALTER TABLE opportunity_deadlines
    ADD CONSTRAINT fk_opportunity_deadlines_revision
        FOREIGN KEY (opportunity_revision_id)
        REFERENCES opportunity_revision (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 143 전체 제출 항목 확인
ALTER TABLE application_checklist_verifications
    ADD CONSTRAINT fk_acl_verifications_revision
        FOREIGN KEY (opportunity_revision_id)
        REFERENCES opportunity_revision (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 150 준비 상태 이력
ALTER TABLE preparation_status_events
    ADD CONSTRAINT fk_preparation_status_events_revision
        FOREIGN KEY (opportunity_revision_id)
        REFERENCES opportunity_revision (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

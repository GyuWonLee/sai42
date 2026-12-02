-- BE2 테이블 사이 FK 등록(ERD v4 6.1 3단계)
--
-- V202610281901_02에서 만든 BE2 테이블끼리의 FK만 등록한다. 모두 ERD 정의 그대로 ON DELETE/UPDATE RESTRICT다.
-- 아직 없는 테이블을 참조하는 FK는 빠뜨린 것이 아니라 등록 보류다. 참조 대상이 병합된 뒤 별도 마이그레이션으로 추가한다.
--   - 003 opportunity_revision: 012·026·028·031·033·106·107·108·123·143·150
--   - 002 opportunity: 107·120 / 009 evidence_span: 123 / 018 pre_spec: 021 / 029 notice_license_limit: 030
--   - BE1 companies: 107·120·125 / users: 108(2)·120·121·122·125·143·150
--     company_evidence: 110 / company_documents: 121
--   - BE3 company_opportunity_analyses: 108

-- 012 상위 평가 항목: 같은 공고 버전 안에서만 참조(복합 FK)
ALTER TABLE evaluation_criterion
    ADD CONSTRAINT fk_evaluation_criterion_parent
        FOREIGN KEY (parent_criterion_id, opportunity_revision_id)
        REFERENCES evaluation_criterion (id, opportunity_revision_id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 108 준비 항목
ALTER TABLE application_checklist_items
    ADD CONSTRAINT fk_acl_items_checklist
        FOREIGN KEY (application_checklist_id)
        REFERENCES application_checklists (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_acl_items_submission_requirement
        FOREIGN KEY (submission_requirement_id)
        REFERENCES submission_requirements (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 110 준비 항목 근거
ALTER TABLE application_checklist_item_evidence
    ADD CONSTRAINT fk_acl_item_evidence_item
        FOREIGN KEY (application_checklist_item_id)
        REFERENCES application_checklist_items (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 121 준비 항목 문서 연결
ALTER TABLE checklist_document_links
    ADD CONSTRAINT fk_checklist_document_links_item
        FOREIGN KEY (application_checklist_item_id)
        REFERENCES application_checklist_items (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 122 준비 항목 상태 이력
ALTER TABLE checklist_item_status_events
    ADD CONSTRAINT fk_checklist_item_status_events_item
        FOREIGN KEY (application_checklist_item_id)
        REFERENCES application_checklist_items (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 125 기업별 일정 완료 상태
ALTER TABLE company_deadline_states
    ADD CONSTRAINT fk_company_deadline_states_deadline
        FOREIGN KEY (opportunity_deadline_id)
        REFERENCES opportunity_deadlines (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_company_deadline_states_checklist_item
        FOREIGN KEY (application_checklist_item_id)
        REFERENCES application_checklist_items (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 143 전체 제출 항목 확인
ALTER TABLE application_checklist_verifications
    ADD CONSTRAINT fk_acl_verifications_checklist
        FOREIGN KEY (application_checklist_id)
        REFERENCES application_checklists (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 150 준비 상태 이력
ALTER TABLE preparation_status_events
    ADD CONSTRAINT fk_preparation_status_events_checklist
        FOREIGN KEY (application_checklist_id)
        REFERENCES application_checklists (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

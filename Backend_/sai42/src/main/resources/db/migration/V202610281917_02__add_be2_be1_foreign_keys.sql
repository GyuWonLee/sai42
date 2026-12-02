-- BE2 테이블 → BE1 테이블 FK 등록(ERD v4 6.1 3단계, 합의 2번: FK는 참조하는 쪽 담당이 작성)
--
-- 참조 대상은 BE1 공통 마이그레이션의 테이블이며 모두 PK(id)를 참조한다. ERD 정의 그대로 ON DELETE/UPDATE RESTRICT다.
--   - companies·users: V202610271515_01 / company_evidence: V202610281000_01 / company_documents: V202610281400_01
-- 회원 상태(같은 기업 CONNECTED 등)는 FK로 표현할 수 없어 서비스에서 검사한다(service-rules.md BE2 절).
-- 등록 보류
--   - 108 created_from_analysis_id → BE3 company_opportunity_analyses(BE3 SQL이 db/be3 초안으로 Flyway 경로 밖)

-- 107 기업 공용 준비
ALTER TABLE application_checklists
    ADD CONSTRAINT fk_application_checklists_company
        FOREIGN KEY (company_id)
        REFERENCES companies (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 108 준비 항목
ALTER TABLE application_checklist_items
    ADD CONSTRAINT fk_acl_items_assignee_user
        FOREIGN KEY (assignee_user_id)
        REFERENCES users (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_acl_items_created_by_user
        FOREIGN KEY (created_by_user_id)
        REFERENCES users (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 110 준비 항목 근거 → 기업 근거
ALTER TABLE application_checklist_item_evidence
    ADD CONSTRAINT fk_acl_item_evidence_company_evidence
        FOREIGN KEY (company_evidence_id)
        REFERENCES company_evidence (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 120 개인 저장 공고
ALTER TABLE saved_opportunities
    ADD CONSTRAINT fk_saved_opportunities_company
        FOREIGN KEY (company_id)
        REFERENCES companies (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_saved_opportunities_saved_by_user
        FOREIGN KEY (saved_by_user_id)
        REFERENCES users (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 121 준비 항목 연결 문서 → 기업 문서
ALTER TABLE checklist_document_links
    ADD CONSTRAINT fk_checklist_document_links_company_document
        FOREIGN KEY (company_document_id)
        REFERENCES company_documents (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_checklist_document_links_confirmed_by_user
        FOREIGN KEY (confirmed_by_user_id)
        REFERENCES users (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 122 준비 항목 상태 이력
ALTER TABLE checklist_item_status_events
    ADD CONSTRAINT fk_checklist_item_status_events_changed_by_user
        FOREIGN KEY (changed_by_user_id)
        REFERENCES users (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 125 기업별 일정 완료
ALTER TABLE company_deadline_states
    ADD CONSTRAINT fk_company_deadline_states_company
        FOREIGN KEY (company_id)
        REFERENCES companies (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_company_deadline_states_completed_by_user
        FOREIGN KEY (completed_by_user_id)
        REFERENCES users (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 139 공고 outbox
ALTER TABLE notice_outbox_events
    ADD CONSTRAINT fk_notice_outbox_events_company
        FOREIGN KEY (company_id)
        REFERENCES companies (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_notice_outbox_events_requested_by_user
        FOREIGN KEY (requested_by_user_id)
        REFERENCES users (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 143 전체 제출 확인
ALTER TABLE application_checklist_verifications
    ADD CONSTRAINT fk_acl_verifications_verified_by_user
        FOREIGN KEY (verified_by_user_id)
        REFERENCES users (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 150 준비 상태 이력
ALTER TABLE preparation_status_events
    ADD CONSTRAINT fk_preparation_status_events_changed_by_user
        FOREIGN KEY (changed_by_user_id)
        REFERENCES users (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

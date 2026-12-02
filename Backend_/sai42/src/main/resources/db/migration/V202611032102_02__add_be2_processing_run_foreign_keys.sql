-- 015 processing_run FK 등록 (ERD v4 015)
-- - 003 공고 버전 단일 FK
-- - 006 문서 복합 FK(document_id, opportunity_revision_id) → document(id, opportunity_revision_id): 문서가 같은 공고 버전 소속
ALTER TABLE processing_run
    ADD CONSTRAINT fk_processing_run_revision
        FOREIGN KEY (opportunity_revision_id)
        REFERENCES opportunity_revision (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_processing_run_document
        FOREIGN KEY (document_id, opportunity_revision_id)
        REFERENCES document (id, opportunity_revision_id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

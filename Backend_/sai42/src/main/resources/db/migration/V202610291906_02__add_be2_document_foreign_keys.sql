-- 006 document와 009 → 006 FK 등록(ERD v4 6.1 3단계)
--
-- ERD 정의 그대로 ON DELETE/UPDATE RESTRICT다.
-- 등록 보류
--   - 009 (document_section_id, document_id) → 008 document_section(id, document_id): 008 section_type 미정으로 테이블 없음
--   - 006을 참조하는 미생성 테이블(015 복합 FK, 032)은 해당 테이블을 만들 때 등록한다.

-- 006 문서 → 003 공고 버전, 007 원본 파일(다운로드 전 NULL), 006 이전 버전 문서
ALTER TABLE document
    ADD CONSTRAINT fk_document_revision
        FOREIGN KEY (opportunity_revision_id)
        REFERENCES opportunity_revision (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_document_stored_object
        FOREIGN KEY (stored_object_id)
        REFERENCES stored_object (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_document_previous_document
        FOREIGN KEY (previous_document_id)
        REFERENCES document (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 009 근거 구간 → 006 문서
ALTER TABLE evidence_span
    ADD CONSTRAINT fk_evidence_span_document
        FOREIGN KEY (document_id)
        REFERENCES document (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

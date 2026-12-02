-- 022 pre_spec_documents FK 등록(ERD v4 6.1 3단계)
--
-- 참조 대상이 모두 있으므로 ERD 정의 그대로 ON DELETE/UPDATE RESTRICT로 등록한다. 보류 FK 없음.

-- 022 사전규격 문서 → 021 사전규격 첨부, 007 원본 파일(다운로드 전 NULL)
ALTER TABLE pre_spec_documents
    ADD CONSTRAINT fk_pre_spec_documents_attachment
        FOREIGN KEY (pre_spec_attachment_id)
        REFERENCES pre_spec_attachment (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_pre_spec_documents_stored_object
        FOREIGN KEY (stored_object_id)
        REFERENCES stored_object (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

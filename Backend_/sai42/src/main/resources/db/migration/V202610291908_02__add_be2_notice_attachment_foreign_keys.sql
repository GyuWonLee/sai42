-- 032 → 003·006. 공고 버전 소속 일치는 별도 서비스 규칙(기존 합의 3번)이다.
ALTER TABLE notice_attachment
    ADD CONSTRAINT fk_notice_attachment_revision FOREIGN KEY (opportunity_revision_id)
        REFERENCES opportunity_revision(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_notice_attachment_document FOREIGN KEY (document_id)
        REFERENCES document(id) ON DELETE RESTRICT ON UPDATE RESTRICT;

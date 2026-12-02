-- 9.5 기업 원문 청크는 공고 span/확정 프로필 근거와 다른 출처다. 기존 두 출처 규칙을 보존하며 하나만 선택한다.
ALTER TABLE ai_message_evidence_links ADD COLUMN company_document_id uuid NULL
    REFERENCES company_documents(id) ON DELETE CASCADE;
ALTER TABLE ai_message_evidence_links DROP CONSTRAINT ck_ai_citation_one_source;
ALTER TABLE ai_message_evidence_links ADD CONSTRAINT ck_ai_citation_one_source
    CHECK (num_nonnulls(evidence_span_id, company_profile_revision_evidence_id, company_document_id) = 1);
CREATE INDEX ix_ai_message_evidence_links_company_document ON ai_message_evidence_links(company_document_id)
    WHERE company_document_id IS NOT NULL;

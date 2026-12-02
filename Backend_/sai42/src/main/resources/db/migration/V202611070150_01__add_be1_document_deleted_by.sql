-- 075 기업 문서를 지운 회원(변경자 기록). 연결 회원 누구나 지울 수 있게 되어 누가 지웠는지 남긴다.
-- 시스템 정리(마지막 회원 탈퇴 뒤 정리 등)로 지운 문서와 이전에 지운 문서는 NULL이다.
ALTER TABLE company_documents
    ADD COLUMN deleted_by_user_id uuid NULL;

ALTER TABLE company_documents
    ADD CONSTRAINT fk_company_documents_deleted_by_user FOREIGN KEY (deleted_by_user_id)
        REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

CREATE INDEX ix_company_documents_deleted_by_user ON company_documents (deleted_by_user_id)
    WHERE deleted_by_user_id IS NOT NULL;

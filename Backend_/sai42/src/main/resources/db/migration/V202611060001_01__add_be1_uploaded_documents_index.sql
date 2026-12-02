-- 075 기업 문서 처리 작업이 2초마다 "업로드됐고 아직 처리하지 않은 문서"를 찾는다. document_status 인덱스가 없어 표 전체를 읽지 않게 한다.
CREATE INDEX ix_co_documents_uploaded ON company_documents (uploaded_at, id) WHERE document_status = 'UPLOADED';

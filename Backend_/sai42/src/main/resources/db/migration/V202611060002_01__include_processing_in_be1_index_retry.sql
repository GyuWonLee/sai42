-- 075 색인 재시도 인덱스에 PROCESSING을 더한다. 색인 등록 중인 문서는 index_next_retry_at이 점유 만료 시각이라,
-- 처리 작업이 대기·실패·점유 만료 문서를 한 조건으로 찾을 때 이 인덱스를 쓰게 한다.
DROP INDEX ix_co_doc_index_retry;
CREATE INDEX ix_co_doc_index_retry ON company_documents (index_next_retry_at)
    WHERE index_status IN ('QUEUED', 'PROCESSING', 'DELETE_PENDING', 'FAILED');

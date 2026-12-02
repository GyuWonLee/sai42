-- 기업 문서 AI 색인 만료 전 자동 재등록(API 9.7, AI 합의 2026-11-11). AI 파싱 결과는 7일 뒤 만료되고 색인은 그 결과를 참조한다.
-- 만료 전에 077 시도를 만들지 않는 "색인 전용 재파싱"으로 새 파싱 결과를 받아 다시 등록한다(GMS 호출·처리 상태 변화 없음).
--
-- AI attemptNo 규칙: 같은 문서·내용 버전에서 이미 받은 최댓값보다 커야 한다. 일반 처리(077)와 색인 재파싱이 번호가 겹치지 않게
-- 075 문서별 칸 하나(ai_attempt_seq)에서 함께 발급한다. 077 attempt_no(재시도 횟수 상한에 씀)는 그대로 두고, AI에 실제로 보낸
-- 번호는 077 ai_attempt_no에 따로 남긴다.

-- 075: AI 번호, 색인 대상 파싱 작업, 만료 시각, 색인 전용 재파싱 상태
ALTER TABLE company_documents
    ADD COLUMN ai_attempt_seq               integer     NOT NULL DEFAULT 0,
    ADD COLUMN index_source_ai_job_id       text        NULL,
    ADD COLUMN index_source_attempt_no      integer     NULL,
    ADD COLUMN index_expires_at             timestamptz NULL,
    ADD COLUMN index_refresh_service_job_id uuid        NULL,
    ADD COLUMN index_refresh_attempt_no     integer     NULL,
    ADD COLUMN index_refresh_ai_job_id      text        NULL,
    ADD COLUMN index_refresh_started_at     timestamptz NULL,
    ADD COLUMN index_refresh_failures       integer     NOT NULL DEFAULT 0,
    ADD CONSTRAINT ck_documents_ai_attempt_seq CHECK (ai_attempt_seq >= 0),
    -- 색인 대상은 작업 ID와 번호를 함께 둔다
    ADD CONSTRAINT ck_documents_index_source CHECK ((index_source_ai_job_id IS NULL) = (index_source_attempt_no IS NULL)
        AND (index_source_attempt_no IS NULL OR index_source_attempt_no > 0)),
    -- 재파싱 중(REFRESHING)일 때만 재파싱 작업·번호·시작 시각이 있다. AI 작업 ID는 접수한 뒤에 생긴다
    ADD CONSTRAINT ck_documents_index_refresh CHECK (
        (index_status = 'REFRESHING') = (index_refresh_service_job_id IS NOT NULL)
        AND (index_refresh_service_job_id IS NULL) = (index_refresh_attempt_no IS NULL)
        AND (index_refresh_service_job_id IS NULL) = (index_refresh_started_at IS NULL)
        AND (index_refresh_ai_job_id IS NULL OR index_refresh_service_job_id IS NOT NULL)
        AND (index_refresh_attempt_no IS NULL OR index_refresh_attempt_no > 0)),
    ADD CONSTRAINT ck_documents_index_refresh_failures CHECK (index_refresh_failures >= 0);

-- 색인 상태에 REFRESHING(색인 전용 재파싱 중, 기존 색인은 만료 전까지 그대로 쓴다)을 더한다
ALTER TABLE company_documents DROP CONSTRAINT ck_documents_index_status;
ALTER TABLE company_documents ADD CONSTRAINT ck_documents_index_status CHECK (index_status IN ('NOT_REQUESTED', 'QUEUED',
    'PROCESSING', 'READY', 'REFRESHING', 'DELETE_PENDING', 'DELETED', 'FAILED'));

-- 재파싱 중인 문서도 다음 확인 시각(index_next_retry_at)으로 찾는다
DROP INDEX ix_co_doc_index_retry;
CREATE INDEX ix_co_doc_index_retry ON company_documents (index_next_retry_at)
    WHERE index_status IN ('QUEUED', 'PROCESSING', 'REFRESHING', 'DELETE_PENDING', 'FAILED');
-- 만료가 다가온 등록 완료 문서를 찾는다
CREATE INDEX ix_co_doc_index_expires ON company_documents (index_expires_at)
    WHERE index_status = 'READY';

-- 077: 일반 시도가 AI에 실제로 보낸 attemptNo(접수 직전에 075에서 발급). 같은 문서 안에서 겹치지 않는다
ALTER TABLE company_document_extraction_runs
    ADD COLUMN ai_attempt_no integer NULL,
    ADD CONSTRAINT ck_extraction_runs_ai_attempt_no CHECK (ai_attempt_no IS NULL OR ai_attempt_no > 0);
CREATE UNIQUE INDEX uqx_extraction_runs_ai_attempt ON company_document_extraction_runs (company_document_id, ai_attempt_no)
    WHERE ai_attempt_no IS NOT NULL;

-- 기존 데이터: 지금까지는 attempt_no를 그대로 AI에 보냈다. 접수된 시도는 그 번호를 남기고, 문서 번호는 그보다 작아지지 않게 한다
UPDATE company_document_extraction_runs SET ai_attempt_no = attempt_no WHERE ai_job_id IS NOT NULL;
UPDATE company_documents d SET ai_attempt_seq = r.max_attempt
FROM (SELECT company_document_id, max(attempt_no) AS max_attempt FROM company_document_extraction_runs
      GROUP BY company_document_id) r
WHERE r.company_document_id = d.id;

-- 기존 데이터: 색인 대기·진행·실패·완료 문서의 색인 대상은 지금까지와 같은 기준(현재 내용 버전에서 파싱 결과가 있는 가장 최근 시도)
UPDATE company_documents d SET index_source_ai_job_id = r.ai_job_id, index_source_attempt_no = r.attempt_no
FROM (SELECT DISTINCT ON (x.company_document_id) x.company_document_id, x.content_version, x.ai_job_id, x.attempt_no
      FROM company_document_extraction_runs x
      WHERE x.parse_result_id IS NOT NULL AND x.ai_job_id IS NOT NULL
      ORDER BY x.company_document_id, x.content_version DESC, x.attempt_no DESC) r
WHERE r.company_document_id = d.id AND r.content_version = d.content_version
  AND d.index_status IN ('QUEUED', 'PROCESSING', 'READY', 'FAILED');

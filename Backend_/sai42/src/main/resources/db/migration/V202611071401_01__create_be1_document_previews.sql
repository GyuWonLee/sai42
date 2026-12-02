-- 157 기업 문서 원본 보기용 PDF 변환 상태. 브라우저가 바로 보여주지 못하는 HWPX·DOCX를 업로드 직후 변환해 저장해 두고
-- 원본 보기(API 6.12A)에서 그 변환본을 보여준다. 문서당 한 행이고 시도 이력은 남기지 않는다(마지막 실패 사유만).
-- 변환 작업은 서버 여러 대에서 선점(lease)으로 한 번만 돈다. 변환본 PDF는 076 파일 행 하나이고, 삭제·정리는 076 흐름을 따른다.
CREATE TABLE company_document_previews
(
    company_document_id    uuid        NOT NULL,
    created_at             timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at             timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    preview_status         text        NOT NULL,
    -- 변환본 PDF(076). READY일 때만 있다
    company_file_object_id uuid        NULL,
    -- 선점할 때마다 1 늘린다(재시도 상한 판단). 변환기 설정 오류·동시 실행 대기는 세지 않는다
    attempt_count          integer     NOT NULL DEFAULT 0,
    next_attempt_at        timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    lease_token            uuid        NULL,
    lease_expires_at       timestamptz NULL,
    -- 마지막 실패 사유(운영 확인용, 화면에는 보이지 않음)
    last_error_code        text        NULL,
    CONSTRAINT pk_company_document_previews PRIMARY KEY (company_document_id),
    CONSTRAINT fk_document_previews_document FOREIGN KEY (company_document_id)
        REFERENCES company_documents (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_document_previews_file FOREIGN KEY (company_file_object_id)
        REFERENCES company_file_objects (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT ck_document_previews_status CHECK (preview_status IN ('PENDING', 'PROCESSING', 'READY', 'FAILED')),
    CONSTRAINT ck_document_previews_ready_file CHECK ((preview_status = 'READY') = (company_file_object_id IS NOT NULL)),
    CONSTRAINT ck_document_previews_attempts CHECK (attempt_count >= 0),
    CONSTRAINT ck_document_previews_lease CHECK ((lease_token IS NULL) = (lease_expires_at IS NULL))
);

-- 변환 작업이 차례가 된 대기·진행 중(선점 만료) 행을 찾는다
CREATE INDEX ix_document_previews_due ON company_document_previews (next_attempt_at)
    WHERE preview_status IN ('PENDING', 'PROCESSING');

CREATE TRIGGER tg_touch_updated_at BEFORE UPDATE ON company_document_previews
    FOR EACH ROW EXECUTE FUNCTION fn_touch_updated_at();

-- backfill: 이 변경 전에 올린 HWPX·DOCX(삭제 안 됨, 파일 저장 완료)를 변환 대기로 넣는다
INSERT INTO company_document_previews (company_document_id, preview_status)
SELECT d.id, 'PENDING'
FROM company_documents d
JOIN company_file_objects f ON f.id = d.company_file_object_id
WHERE d.document_status <> 'DELETED' AND f.storage_status = 'STORED' AND f.file_format IN ('HWPX', 'DOCX')
ON CONFLICT (company_document_id) DO NOTHING;

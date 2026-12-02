-- 공고 첨부(006) 원본 보기 상태(BE2, ERD 외 신규 — ERD 반영 요청 대상). BE1 157 company_document_previews와 같은 모양이다.
-- - 지연 변환: 사용자가 첨부 보기를 처음 누를 때 내용으로 형식을 판별해 한 행을 만든다(모든 공고 첨부를 미리 바꾸지 않음).
-- - PDF·PNG·JPEG는 원본을 그대로 보여준다(ORIGINAL). HWPX·DOCX는 PDF로 바꿔 007(notice-attachments/)에 저장한다.
-- - HWP(바이너리)·그 밖의 형식은 NOT_SUPPORTED(변환기 지원이 확인되면 PENDING으로 되돌린다).
-- - 변환 작업은 서버 여러 대에서 선점(lease)으로 한 번만 돈다. 시도 이력은 남기지 않는다(마지막 실패 사유만).
CREATE TABLE notice_document_preview
(
    document_id      uuid        NOT NULL,
    created_at       timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at       timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    -- 서버가 내용으로 판별한 형식. 판별할 수 없으면 NULL(NOT_SUPPORTED)
    source_format    text        NULL,
    preview_status   text        NOT NULL,
    -- 변환본 PDF(007). READY일 때만 있다
    stored_object_id uuid        NULL,
    -- 선점할 때마다 1 늘린다. 변환기 설정 오류·동시 실행 대기는 세지 않는다
    attempt_count    integer     NOT NULL DEFAULT 0,
    next_attempt_at  timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    lease_token      uuid        NULL,
    lease_expires_at timestamptz NULL,
    -- 마지막 실패 사유(운영 확인용, 화면에는 보이지 않음)
    last_error_code  text        NULL,
    CONSTRAINT pk_notice_document_preview PRIMARY KEY (document_id),
    CONSTRAINT fk_notice_document_preview_document FOREIGN KEY (document_id)
        REFERENCES document (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_notice_document_preview_stored_object FOREIGN KEY (stored_object_id)
        REFERENCES stored_object (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT ck_notice_document_preview_format
        CHECK (source_format IS NULL OR source_format IN ('PDF', 'PNG', 'JPEG', 'HWPX', 'DOCX')),
    CONSTRAINT ck_notice_document_preview_status
        CHECK (preview_status IN ('ORIGINAL', 'PENDING', 'PROCESSING', 'READY', 'FAILED', 'NOT_SUPPORTED')),
    -- 원본 보기는 PDF·이미지만, 변환 상태는 HWPX·DOCX만
    CONSTRAINT ck_notice_document_preview_status_format CHECK (COALESCE(CASE preview_status
        WHEN 'ORIGINAL' THEN source_format IN ('PDF', 'PNG', 'JPEG')
        WHEN 'NOT_SUPPORTED' THEN true
        ELSE source_format IN ('HWPX', 'DOCX') END, false)),
    CONSTRAINT ck_notice_document_preview_ready_file
        CHECK ((preview_status = 'READY') = (stored_object_id IS NOT NULL)),
    CONSTRAINT ck_notice_document_preview_attempts CHECK (attempt_count >= 0),
    CONSTRAINT ck_notice_document_preview_lease CHECK ((lease_token IS NULL) = (lease_expires_at IS NULL))
);

-- 변환 작업이 차례가 된 대기·진행 중(선점 만료) 행을 찾는다
CREATE INDEX ix_notice_document_preview_due ON notice_document_preview (next_attempt_at)
    WHERE preview_status IN ('PENDING', 'PROCESSING');

CREATE TRIGGER tg_touch_updated_at BEFORE UPDATE ON notice_document_preview
    FOR EACH ROW EXECUTE FUNCTION fn_touch_updated_at();

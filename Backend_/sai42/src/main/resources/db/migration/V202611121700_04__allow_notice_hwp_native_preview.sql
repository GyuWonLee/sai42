-- HWP5 공고 첨부의 원본 SDK PDF. 기존 판정/원문을 일괄 변경하지 않는다.
ALTER TABLE notice_document_preview
    DROP CONSTRAINT ck_notice_document_preview_format,
    DROP CONSTRAINT ck_notice_document_preview_status_format,
    ADD COLUMN native_request_id uuid NOT NULL DEFAULT gen_random_uuid(),
    ADD COLUMN native_ai_job_id text NULL,
    ADD CONSTRAINT ck_notice_document_preview_format
        CHECK (source_format IS NULL OR source_format IN ('PDF','PNG','JPEG','HWP','HWPX','DOCX')),
    ADD CONSTRAINT ck_notice_document_preview_status_format CHECK (COALESCE(CASE preview_status
        WHEN 'ORIGINAL' THEN source_format IN ('PDF','PNG','JPEG')
        WHEN 'NOT_SUPPORTED' THEN true
        ELSE source_format IN ('HWP','HWPX','DOCX') END,false));

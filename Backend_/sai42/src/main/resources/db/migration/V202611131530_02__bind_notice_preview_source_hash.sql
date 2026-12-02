-- Existing previews lack source identity: keep NULL rather than inventing provenance.
-- The extraction adapter only accepts a PDF bound by a successful current lease.
ALTER TABLE notice_document_preview
    ADD COLUMN source_sha256 text NULL,
    ADD CONSTRAINT ck_notice_document_preview_source_sha256
        CHECK (source_sha256 IS NULL OR source_sha256 ~ '^[0-9a-f]{64}$');

ALTER TABLE company_document_previews ADD COLUMN native_ai_job_id text;
ALTER TABLE company_document_previews ADD COLUMN native_request_id uuid NOT NULL DEFAULT gen_random_uuid();
INSERT INTO company_document_previews(company_document_id,preview_status)
SELECT d.id,'PENDING' FROM company_documents d
JOIN company_file_objects f ON f.id=d.company_file_object_id
WHERE d.document_status<>'DELETED' AND f.storage_status='STORED' AND f.file_format='HWP'
ON CONFLICT(company_document_id) DO NOTHING;

-- 006 document — 공고 버전의 첨부 문서 1건(ERD v4 6.1 2단계)
--
-- 기준: 통합 ERD 최종 v4(2026-10-28 개정본) 006, DOMAIN은 V202610291904_02.
-- - previous_document_id 체인 순환 금지(ERD 재귀 CTE 트리거)와 extraction_status 채택 결과 유지 규칙은
--   합의 3번에 따라 서비스 코드로 구현한다(docs/backend/service-rules.md BE2 11절).
-- - download_status = DOWNLOADED와 stored_object_id 존재의 일치는 ERD에 없는 제약이라 DB에 두지 않고 서비스에서 검사한다.
-- - FK(006 → 003·007·006, 009 → 006)는 V202610291906_02에서 등록한다.
-- - id는 앱이 발급한다(DEFAULT 없음).

CREATE TABLE document (
    id                      uuid                         NOT NULL,
    created_at              timestamptz                  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    opportunity_revision_id uuid                         NOT NULL,
    stored_object_id        uuid                         NULL,
    previous_document_id    uuid                         NULL,
    source_document_key     text                         NOT NULL CHECK (btrim(source_document_key) <> ''),
    document_role           d_document_document_role     NOT NULL,
    original_name           text                         NOT NULL CHECK (btrim(original_name) <> ''),
    source_url              text                         NULL,
    source_refs_json        jsonb                        NOT NULL CHECK (jsonb_typeof(source_refs_json) = 'array'),
    download_status         d_document_download_status   NOT NULL,
    extraction_status       d_document_extraction_status NOT NULL,
    content_hash            text                         NULL,
    extractor_version       text                         NULL,
    document_status         d_document_document_status   NOT NULL,
    deleted_at              timestamptz                  NULL,
    CONSTRAINT pk_document PRIMARY KEY (id),
    UNIQUE (opportunity_revision_id, source_document_key),
    CHECK (document_status <> 'DELETED' OR deleted_at IS NOT NULL),
    UNIQUE (id, opportunity_revision_id) -- 복합 FK 대상(015)
);

CREATE INDEX ix_document_revision_role
    ON document (opportunity_revision_id, document_role);
CREATE INDEX ix_document_stored_object
    ON document (stored_object_id) WHERE stored_object_id IS NOT NULL;
CREATE INDEX ix_document_previous_document
    ON document (previous_document_id) WHERE previous_document_id IS NOT NULL;

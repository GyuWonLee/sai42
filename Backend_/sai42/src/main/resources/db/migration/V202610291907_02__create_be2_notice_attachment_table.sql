-- 032 notice_attachment: ERD 2026-10-28의 컬럼·UNIQUE·인덱스를 따른다.
-- BE2 구현안: 최초 지원 원천인 stdNtceDocUrl/ntceSpecDocUrl의 역할은 006과 같으므로
-- d_document_document_role(STANDARD_NOTICE, SPECIFICATION_ATTACHMENT)을 재사용한다.
-- 별도 d_notice_attachment_attachment_role을 중복 생성하지 않는다. ERD 사전 표기 정정 대상이다.
-- 첨부와 문서의 공고 버전 일치 검증은 service-rules.md의 BE2 서비스 규칙으로 유지한다.
CREATE TABLE notice_attachment (
    id uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    opportunity_revision_id uuid NOT NULL,
    document_id uuid NULL,
    source_attachment_no text NOT NULL CHECK (btrim(source_attachment_no) <> ''),
    attachment_role d_document_document_role NOT NULL,
    source_document_division text NULL,
    original_name text NULL,
    source_url text NOT NULL CHECK (btrim(source_url) <> ''),
    canonical_item_id text NOT NULL CHECK (btrim(canonical_item_id) <> ''),
    CONSTRAINT pk_notice_attachment PRIMARY KEY (id),
    UNIQUE (opportunity_revision_id, canonical_item_id)
);

CREATE INDEX ix_notice_attachment_document
    ON notice_attachment (document_id) WHERE document_id IS NOT NULL;

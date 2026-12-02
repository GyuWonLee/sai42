-- BE1 기업 문서 테이블 (ERD v4 2026-10-27: 075~080)
-- 업로드·삭제 권한, 삭제와 분석 무효화·파기 intent의 원자성, 추출 최신 시도 검사, 검수 추가 전용·멱등,
-- 같은 기업 소속 검사는 합의 3번에 따라 서비스 코드로 구현한다(docs/backend/service-rules.md).
-- 076 저장 상태는 BE1 전용 사전(d_company_file_objects_storage_status)이다. BE2 007과 공유하지 않는다.
-- 077은 현재 ERD/API의 serviceJobId 규칙(행 id = serviceJobId, 재시도는 새 행 + attempt_no 증가)을 따른다.
-- BE2·AI 재시도 합의로 규칙이 바뀌면 후속 마이그레이션으로 제약을 조정한다.
-- 미뤄둔 FK 050 user_supplements → 079를 여기서 등록한다.

-- BE1 업무 사전(ERD 2.4.6)
CREATE DOMAIN d_company_documents_document_type AS text
    CHECK (VALUE IN ('PROJECT_EVIDENCE', 'CERTIFICATE', 'PORTFOLIO', 'FINANCIAL', 'OTHER'));

CREATE DOMAIN d_company_documents_document_status AS text
    CHECK (VALUE IN ('UPLOADED', 'PROCESSING', 'PROCESSED', 'PROCESSING_FAILED', 'DELETED'));

CREATE DOMAIN d_company_file_objects_storage_status AS text
    CHECK (VALUE IN ('STORED', 'DELETE_PENDING', 'DELETED', 'DELETE_FAILED'));

CREATE DOMAIN d_company_file_objects_file_format AS text
    CHECK (VALUE IN ('PDF', 'DOCX', 'HWPX', 'PNG', 'JPEG'));

CREATE DOMAIN d_company_document_extraction_runs_run_status AS text
    CHECK (VALUE IN ('QUEUED', 'PROCESSING', 'SUCCEEDED', 'FAILED', 'CANCELLED'));

CREATE DOMAIN d_company_document_extracted_values_proposal_status AS text
    CHECK (VALUE IN ('PROPOSED', 'INVALID'));

CREATE DOMAIN d_company_document_evidence_links_link_role AS text
    CHECK (VALUE IN ('SOURCE_DOCUMENT', 'SUPPORTING_DOCUMENT'));

-- 080 전용(121 체크리스트 문서 연결은 BE3 별도 사전)
CREATE DOMAIN d_link_status AS text
    CHECK (VALUE IN ('ACTIVE', 'INVALIDATED'));


-- 076 파일 객체. 형식은 서버가 내용으로 판정한다(mime_type은 클라이언트 제공값, 신뢰 판정에 쓰지 않음).
CREATE TABLE company_file_objects
(
    id                       uuid                                  NOT NULL,
    created_at               timestamptz                           NOT NULL DEFAULT CURRENT_TIMESTAMP,
    storage_uri              text                                  NULL,
    content_hash             text                                  NOT NULL,
    hash_algorithm           text                                  NOT NULL,
    byte_size                bigint                                NOT NULL,
    mime_type                text                                  NULL,
    storage_status           d_company_file_objects_storage_status NOT NULL,
    retention_policy_version text                                  NOT NULL,
    expires_at               timestamptz                           NULL,
    deleted_at               timestamptz                           NULL,
    deletion_reason          text                                  NULL,
    updated_at               timestamptz                           NOT NULL DEFAULT CURRENT_TIMESTAMP,
    file_format              d_company_file_objects_file_format    NULL,
    CONSTRAINT pk_company_file_objects PRIMARY KEY (id),
    CONSTRAINT ck_file_objects_content_hash CHECK (btrim(content_hash) <> ''),
    CONSTRAINT ck_file_objects_hash_algorithm CHECK (btrim(hash_algorithm) <> ''),
    -- 20MB 상한은 업로드 설정·프록시에서 적용
    CONSTRAINT ck_file_objects_byte_size CHECK (byte_size >= 0),
    CONSTRAINT ck_file_objects_retention_policy CHECK (btrim(retention_policy_version) <> ''),
    CONSTRAINT ck_file_objects_stored_has_format CHECK (storage_status <> 'STORED' OR file_format IS NOT NULL)
);


-- 075 기업 문서(자료함)
CREATE TABLE company_documents
(
    id                     uuid                                NOT NULL,
    created_at             timestamptz                         NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id             uuid                                NOT NULL,
    uploaded_by_user_id    uuid                                NOT NULL,
    company_file_object_id uuid                                NULL,
    document_type          d_company_documents_document_type   NOT NULL,
    original_name          text                                NOT NULL,
    uploaded_at            timestamptz                         NOT NULL,
    document_status        d_company_documents_document_status NOT NULL,
    deleted_at             timestamptz                         NULL,
    deletion_reason        text                                NULL,
    replacement_refs_json  jsonb                               NULL,
    updated_at             timestamptz                         NOT NULL DEFAULT CURRENT_TIMESTAMP,
    display_name           text                                NULL,
    content_version        bigint                              NOT NULL DEFAULT 1,
    version                bigint                              NOT NULL DEFAULT 0,
    index_status           text                                NOT NULL DEFAULT 'NOT_REQUESTED',
    index_version          text                                NULL,
    index_next_retry_at    timestamptz                         NULL,
    index_last_error       text                                NULL,
    CONSTRAINT pk_company_documents PRIMARY KEY (id),
    CONSTRAINT ck_documents_original_name CHECK (btrim(original_name) <> ''),
    CONSTRAINT ck_documents_replacement_refs_array CHECK (jsonb_typeof(replacement_refs_json) = 'array'),
    CONSTRAINT ck_documents_content_version CHECK (content_version > 0),
    CONSTRAINT ck_documents_version CHECK (version >= 0),
    CONSTRAINT ck_documents_index_status CHECK (index_status IN ('NOT_REQUESTED', 'QUEUED', 'PROCESSING', 'READY',
                                                                 'DELETE_PENDING', 'DELETED', 'FAILED')),
    -- 삭제 문서는 삭제 시각과 사유를 남긴다
    CONSTRAINT ck_documents_deleted CHECK (document_status <> 'DELETED'
        OR (deleted_at IS NOT NULL AND deletion_reason IS NOT NULL))
);

CREATE INDEX ix_company_documents_company ON company_documents (company_id, document_type)
    WHERE document_status <> 'DELETED';
CREATE INDEX ix_company_documents_uploaded_by_user ON company_documents (uploaded_by_user_id);
CREATE INDEX ix_company_documents_company_file_object ON company_documents (company_file_object_id)
    WHERE company_file_object_id IS NOT NULL;
CREATE INDEX ix_co_doc_index_retry ON company_documents (index_next_retry_at)
    WHERE index_status IN ('QUEUED', 'DELETE_PENDING', 'FAILED');


-- 077 AI 추출 실행. 행 id를 serviceJobId(extractionId)로 쓰고 재시도는 새 행 + attempt_no 증가.
CREATE TABLE company_document_extraction_runs
(
    id                  uuid                                           NOT NULL,
    created_at          timestamptz                                    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_document_id uuid                                           NOT NULL,
    run_status          d_company_document_extraction_runs_run_status NOT NULL,
    parser_version      text                                           NULL,
    model_version       text                                           NULL,
    prompt_version      text                                           NULL,
    policy_version      text                                           NULL,
    started_at          timestamptz                                    NULL,
    completed_at        timestamptz                                    NULL,
    error_code          text                                           NULL,
    error_message       text                                           NULL,
    ai_job_id           text                                           NULL,
    attempt_no          integer                                        NOT NULL,
    content_version     bigint                                         NOT NULL,
    file_hash           text                                           NOT NULL,
    extraction_version  bigint                                         NOT NULL,
    confirmation_status text                                           NOT NULL DEFAULT 'PENDING',
    next_poll_at        timestamptz                                    NULL,
    lease_token         uuid                                           NULL,
    lease_expires_at    timestamptz                                    NULL,
    CONSTRAINT pk_company_document_extraction_runs PRIMARY KEY (id),
    CONSTRAINT uq_extraction_runs_attempt UNIQUE (company_document_id, attempt_no),
    CONSTRAINT uq_extraction_runs_version UNIQUE (company_document_id, extraction_version),
    CONSTRAINT ck_extraction_runs_attempt_no CHECK (attempt_no > 0),
    CONSTRAINT ck_extraction_runs_content_version CHECK (content_version > 0),
    CONSTRAINT ck_extraction_runs_extraction_version CHECK (extraction_version > 0),
    CONSTRAINT ck_extraction_runs_confirmation_status CHECK (confirmation_status IN ('PENDING', 'PARTIALLY_CONFIRMED',
                                                                                     'CONFIRMED')),
    CONSTRAINT ck_extraction_runs_period CHECK (started_at IS NULL OR completed_at IS NULL OR started_at <= completed_at),
    CONSTRAINT ck_extraction_runs_lease CHECK ((lease_token IS NULL) = (lease_expires_at IS NULL))
);

CREATE UNIQUE INDEX uqx_extraction_ai_job ON company_document_extraction_runs (ai_job_id) WHERE ai_job_id IS NOT NULL;
CREATE INDEX ix_company_document_extraction_runs_company_document
    ON company_document_extraction_runs (company_document_id);
CREATE INDEX ix_extraction_poll ON company_document_extraction_runs (next_poll_at)
    WHERE run_status IN ('QUEUED', 'PROCESSING');


-- 078 추출 후보 값. candidate_id의 외부 유일 범위는 extractionId + candidateId.
CREATE TABLE company_document_extracted_values
(
    id                                 uuid                                                NOT NULL,
    created_at                         timestamptz                                         NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_document_extraction_run_id uuid                                                NOT NULL,
    field_code                         text                                                NOT NULL,
    item_order                         integer                                             NOT NULL,
    proposed_value_json                jsonb                                               NULL,
    raw_text                           text                                                NULL,
    location_json                      jsonb                                               NULL,
    confidence                         numeric(6, 5)                                       NULL,
    proposal_status                    d_company_document_extracted_values_proposal_status NOT NULL,
    candidate_id                       text                                                NOT NULL,
    CONSTRAINT pk_company_document_extracted_values PRIMARY KEY (id),
    CONSTRAINT uq_extracted_values_item UNIQUE (company_document_extraction_run_id, field_code, item_order),
    CONSTRAINT uq_extracted_values_candidate UNIQUE (company_document_extraction_run_id, candidate_id),
    CONSTRAINT ck_extracted_values_field_code CHECK (btrim(field_code) <> ''),
    CONSTRAINT ck_extracted_values_item_order CHECK (item_order >= 0),
    -- 값 컬럼: 스칼라·배열·객체 허용
    CONSTRAINT ck_extracted_values_proposed_value CHECK (jsonb_typeof(proposed_value_json) <> 'null'),
    CONSTRAINT ck_extracted_values_location_object CHECK (jsonb_typeof(location_json) = 'object'),
    CONSTRAINT ck_extracted_values_confidence CHECK (confidence BETWEEN 0 AND 1)
);


-- 079 추출값 검수 결과. 추가 전용(같은 후보의 최신 검수가 유효).
CREATE TABLE company_document_value_reviews
(
    id                                  uuid        NOT NULL,
    company_document_extracted_value_id uuid        NOT NULL,
    reviewer_user_id                    uuid        NOT NULL,
    created_at                          timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    review_result                       text        NULL,
    final_value_json                    jsonb       NULL,
    review_reason                       text        NULL,
    reviewed_at                         timestamptz NULL,
    CONSTRAINT pk_company_document_value_reviews PRIMARY KEY (id),
    CONSTRAINT ck_value_reviews_result CHECK (review_result IS NOT NULL
        AND review_result IN ('ACCEPT', 'CORRECT', 'REJECT')),
    CONSTRAINT ck_value_reviews_reviewed_at CHECK (reviewed_at IS NOT NULL),
    -- 값 컬럼: 스칼라·배열·객체 허용
    CONSTRAINT ck_value_reviews_final_value CHECK (jsonb_typeof(final_value_json) <> 'null'),
    -- 승인·수정 승인은 최종값이 있어야 한다
    CONSTRAINT ck_value_reviews_accept_has_value CHECK (review_result NOT IN ('ACCEPT', 'CORRECT')
        OR final_value_json IS NOT NULL)
);

CREATE INDEX ix_co_document_value_reviews_co_document_extracted_value
    ON company_document_value_reviews (company_document_extracted_value_id);
CREATE INDEX ix_company_document_value_reviews_reviewer_user ON company_document_value_reviews (reviewer_user_id);


-- 080 문서 ↔ 기업 근거 연결
CREATE TABLE company_document_evidence_links
(
    created_at          timestamptz                                  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_document_id uuid                                         NOT NULL,
    company_evidence_id uuid                                         NOT NULL,
    link_role           d_company_document_evidence_links_link_role NOT NULL,
    location_json       jsonb                                        NULL,
    link_status         d_link_status                                NOT NULL,
    linked_at           timestamptz                                  NOT NULL,
    CONSTRAINT pk_company_document_evidence_links PRIMARY KEY (company_document_id, company_evidence_id),
    CONSTRAINT ck_doc_evidence_links_location_object CHECK (jsonb_typeof(location_json) = 'object')
);

CREATE INDEX ix_company_document_evidence_links_company_evidence
    ON company_document_evidence_links (company_evidence_id);


-- FK(ERD 6.1: 테이블을 먼저 만든 뒤 등록). 모두 ON DELETE/UPDATE RESTRICT.
ALTER TABLE company_documents
    ADD CONSTRAINT fk_documents_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_documents_uploaded_by FOREIGN KEY (uploaded_by_user_id)
        REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_documents_file_object FOREIGN KEY (company_file_object_id)
        REFERENCES company_file_objects (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_document_extraction_runs
    ADD CONSTRAINT fk_extraction_runs_document FOREIGN KEY (company_document_id)
        REFERENCES company_documents (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_document_extracted_values
    ADD CONSTRAINT fk_extracted_values_run FOREIGN KEY (company_document_extraction_run_id)
        REFERENCES company_document_extraction_runs (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_document_value_reviews
    ADD CONSTRAINT fk_value_reviews_extracted_value FOREIGN KEY (company_document_extracted_value_id)
        REFERENCES company_document_extracted_values (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_value_reviews_reviewer FOREIGN KEY (reviewer_user_id)
        REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_document_evidence_links
    ADD CONSTRAINT fk_doc_evidence_links_document FOREIGN KEY (company_document_id)
        REFERENCES company_documents (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_doc_evidence_links_evidence FOREIGN KEY (company_evidence_id)
        REFERENCES company_evidence (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 미뤄둔 FK: 050 문서 검수 보완값 → 079 검수 결과
ALTER TABLE user_supplements
    ADD CONSTRAINT fk_user_supplements_value_review FOREIGN KEY (company_document_value_review_id)
        REFERENCES company_document_value_reviews (id) ON DELETE RESTRICT ON UPDATE RESTRICT;


-- updated_at 갱신 트리거(공통 함수 fn_touch_updated_at 재사용)
CREATE TRIGGER tg_touch_updated_at BEFORE UPDATE ON company_file_objects
    FOR EACH ROW EXECUTE FUNCTION fn_touch_updated_at();
CREATE TRIGGER tg_touch_updated_at BEFORE UPDATE ON company_documents
    FOR EACH ROW EXECUTE FUNCTION fn_touch_updated_at();

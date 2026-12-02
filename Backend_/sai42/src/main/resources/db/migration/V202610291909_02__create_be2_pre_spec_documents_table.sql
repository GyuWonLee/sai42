-- 022 pre_spec_documents — 사전규격 첨부 문서 1건(ERD v4 6.1 2단계)
--
-- 기준: 통합 ERD 최종 v4(2026-10-28 개정본) 022 + BE2 재사용 결정(2026-10-28, ERD 반영 전).
-- - ERD의 022 전용 사전 4개는 만들지 않는다. 같은 의미의 DOMAIN을 중복 생성하지 않는다.
--   · mime_type: 007과 같이 원천 Content-Type을 그대로 보존하는 text(d_pre_spec_documents_mime_type 폐기)
--   · download_status·extraction_status·document_status: 006 d_document_* DOMAIN(V202610291904_02) 재사용
--     (extraction_status는 BE3 최종 회신(2026-10-30)에 따라 V202610301000_02에서 022 전용 DOMAIN으로 바꾼다)
-- - 022에는 deleted_at이 없으므로 006의 "DELETED이면 deleted_at 필수" CHECK를 두지 않는다.
-- - extraction_status는 이 행의 extracted_text·extraction_metadata_json(현재 저장된 결과)의 상태다.
--   015는 006만 참조하므로 022의 재시도 이력 위치는 정해지지 않았다. 재시도·채택 서비스는 구현 전이다.
-- - 007 file_format 사전 결정은 이 테이블 생성 조건이 아니다.
-- - FK(022 → 021·007)는 V202610291910_02에서 등록한다.
-- - id는 앱이 발급한다(DEFAULT 없음).

CREATE TABLE pre_spec_documents (
    id                       uuid                         NOT NULL,
    created_at               timestamptz                  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    pre_spec_attachment_id   uuid                         NOT NULL,
    stored_object_id         uuid                         NULL,
    original_name            text                         NOT NULL CHECK (btrim(original_name) <> ''),
    mime_type                text                         NULL,
    download_status          d_document_download_status   NOT NULL,
    extraction_status        d_document_extraction_status NOT NULL,
    extracted_text           text                         NULL,
    extraction_metadata_json jsonb                        NULL
        CHECK (jsonb_typeof(extraction_metadata_json) = 'object'),
    document_status          d_document_document_status   NOT NULL,
    CONSTRAINT pk_pre_spec_documents PRIMARY KEY (id),
    UNIQUE (pre_spec_attachment_id)
);

CREATE INDEX ix_pre_spec_documents_stored_object
    ON pre_spec_documents (stored_object_id) WHERE stored_object_id IS NOT NULL;

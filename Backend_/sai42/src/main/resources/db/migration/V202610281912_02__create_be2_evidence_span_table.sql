-- 009 evidence_span — 공고 문서 근거 구간 테이블(ERD v4 6.1 2단계)
--
-- 기준: 통합 ERD 최종 v4(2026-10-27 반영본) 009.
-- - availability_status는 V202610281911_02의 d_evidence_span_availability_status(AVAILABLE·SOURCE_DELETED)를 쓴다.
-- - 참조 대상 006 document·008 document_section이 아직 없으므로 FK 2개는 등록 보류다(테이블 생성 뒤 별도 마이그레이션).
--   · document_id → document(id)
--   · (document_section_id, document_id) → document_section(id, document_id)  -- 구획이 같은 문서 소속
-- - availability_status 변경 경로 제한·과거 근거 유지는 합의 3번에 따라 서비스 코드로 구현한다.
-- - 123 opportunity_deadlines → 009 FK는 V202610281913_02에서 등록한다.
-- - id는 앱이 발급한다(DEFAULT 없음).
CREATE TABLE evidence_span (
    id                   uuid                                 NOT NULL,
    created_at           timestamptz                          NOT NULL DEFAULT CURRENT_TIMESTAMP,
    document_id          uuid                                 NOT NULL,
    document_section_id  uuid                                 NULL,
    span_key             text                                 NOT NULL CHECK (btrim(span_key) <> ''),
    quote_text           text                                 NOT NULL CHECK (btrim(quote_text) <> ''),
    page_no              integer                              NULL,
    start_offset         integer                              NULL,
    end_offset           integer                              NULL,
    location_json        jsonb                                NOT NULL CHECK (jsonb_typeof(location_json) = 'object'),
    content_hash         text                                 NOT NULL CHECK (btrim(content_hash) <> ''),
    availability_status  d_evidence_span_availability_status  NOT NULL,
    CONSTRAINT pk_evidence_span PRIMARY KEY (id),
    UNIQUE (document_id, span_key),
    CHECK (start_offset IS NULL OR end_offset IS NULL OR start_offset <= end_offset)
);

CREATE INDEX ix_evidence_span_section
    ON evidence_span (document_section_id) WHERE document_section_id IS NOT NULL;

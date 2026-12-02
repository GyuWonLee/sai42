-- 002 opportunity — 공고(원천 업무 키 단위) 테이블(ERD v4 6.1 2단계)
--
-- 기준: 통합 ERD 최종 v4(2026-10-27 반영본) 002.
-- - record_status는 DB DEFAULT 없이 앱이 최초 저장 때 ACTIVE(취소 근거가 있으면 CANCELLED)를 명시한다.
-- - opportunity_kind·unit_type·source_record_key·source_unit_key UPDATE 금지 트리거와 record_status 전환 규칙은
--   합의 3번에 따라 서비스 코드로 구현한다(docs/backend/service-rules.md BE2 7절).
-- - 002를 참조하는 BE2 FK(107·120)는 V202610281907_02에서 등록한다.

CREATE TABLE opportunity (
    id                uuid                        NOT NULL,
    created_at        timestamptz                 NOT NULL DEFAULT CURRENT_TIMESTAMP,
    source_system     text                        NOT NULL CHECK (btrim(source_system) <> ''),
    notice_no         text                        NULL,
    first_seen_at     timestamptz                 NOT NULL,
    last_seen_at      timestamptz                 NOT NULL,
    record_status     d_opportunity_record_status NOT NULL,
    updated_at        timestamptz                 NOT NULL DEFAULT CURRENT_TIMESTAMP,
    opportunity_kind  d_opportunity_kind          NOT NULL,
    unit_type         d_unit_type                 NOT NULL,
    source_record_key text                        NOT NULL CHECK (btrim(source_record_key) <> ''),
    source_unit_key   text                        NOT NULL DEFAULT '',
    CONSTRAINT pk_opportunity PRIMARY KEY (id),
    UNIQUE (source_system, source_record_key, source_unit_key),
    CHECK (unit_type <> 'ANNOUNCEMENT' OR source_unit_key = ''),
    CHECK (notice_no IS NULL OR btrim(notice_no) <> ''),
    CHECK (first_seen_at <= last_seen_at)
);

CREATE INDEX ix_opportunity_kind_unit
    ON opportunity (opportunity_kind, unit_type, record_status);
CREATE INDEX ix_opportunity_notice_no
    ON opportunity (source_system, notice_no) WHERE notice_no IS NOT NULL;

CREATE TRIGGER tg_touch_updated_at
    BEFORE UPDATE
    ON opportunity
    FOR EACH ROW
EXECUTE FUNCTION fn_touch_updated_at();

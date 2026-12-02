-- S15P31A509-102 보완: 공고 취소 사건 원장(BE3 11-05 DB-08 제안 반영, 형태는 BE2 초안 — 동일 사건 판별·복구 규칙은 BE3와 공동 확정)
-- - 취소 사건과 대상 신청 단위를 나눈다. 무효화 ID는 "사건 × 신청 단위"마다 따로 발급해 원장에 고정한다
--   (신청 단위 ID만으로 고정하면 별도 취소 사건에서 같은 invalidationId가 재사용돼 BE3 기존 처리 결과와 충돌).
-- - 같은 사건(같은 공고 + 같은 원천 취소 항목 지문)을 다시 처리하면 최초 사건 ID·최초 발생 시각·대상별 무효화 ID를 그대로 쓴다.
--   다른 지문이면 새 사건·새 무효화 ID다.
-- - 원장 기록·002 CANCELLED 전환·BE3 sp_invalidate_analyses 호출은 한 TX다. 하나라도 실패하면 원장도 남지 않는다.
-- - 두 테이블 모두 추가만 한다(UPDATE·DELETE 금지 트리거).
-- - 번호: backend 최신 V202611051815_02 뒤, 열린 브랜치(!101·BE1 V202611052000_01·BE3 V202611052100~2111_03)보다 앞.

CREATE TABLE notice_cancellation_events (
    id                   uuid        NOT NULL,
    created_at           timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    opportunity_id       uuid        NOT NULL,                        -- 취소된 공고(ANNOUNCEMENT) 002
    source_system        text        NOT NULL CHECK (btrim(source_system) <> ''),
    notice_no            text        NOT NULL CHECK (btrim(notice_no) <> ''),
    source_notice_order  text        NULL CHECK (source_notice_order IS NULL OR btrim(source_notice_order) <> ''),
    cancellation_basis   text        NOT NULL CHECK (btrim(cancellation_basis) <> ''),   -- 공식 취소 근거(예: ntceKindNm=취소공고)
    source_item_sha256   text        NOT NULL CHECK (source_item_sha256 ~ '^[0-9a-f]{64}$'),  -- 원천 목록 항목 지문
    source_api_call_id   uuid        NOT NULL,                        -- 취소 항목을 받은 041 호출
    source_item_index    integer     NOT NULL CHECK (source_item_index >= 0),
    first_occurred_at    timestamptz NOT NULL,                        -- 최초 관측 시각 = 무효화 occurred_at
    CONSTRAINT pk_notice_cancellation_events PRIMARY KEY (id),
    CONSTRAINT uq_notice_cancellation_events_source UNIQUE (opportunity_id, source_item_sha256),
    CONSTRAINT fk_notice_cancellation_events_opportunity FOREIGN KEY (opportunity_id)
        REFERENCES opportunity (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_notice_cancellation_events_api_call FOREIGN KEY (source_api_call_id)
        REFERENCES api_call (id) ON DELETE RESTRICT ON UPDATE RESTRICT
);

CREATE TABLE notice_cancellation_targets (
    cancellation_event_id  uuid        NOT NULL,
    application_unit_id    uuid        NOT NULL,                      -- 대상 신청 단위(APPLICATION_UNIT) 002
    invalidation_id        uuid        NOT NULL,                      -- BE3 sp_invalidate_analyses p_invalidation_id
    created_at             timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_notice_cancellation_targets PRIMARY KEY (cancellation_event_id, application_unit_id),
    CONSTRAINT uq_notice_cancellation_targets_invalidation UNIQUE (invalidation_id),
    CONSTRAINT fk_notice_cancellation_targets_event FOREIGN KEY (cancellation_event_id)
        REFERENCES notice_cancellation_events (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_notice_cancellation_targets_unit FOREIGN KEY (application_unit_id)
        REFERENCES opportunity (id) ON DELETE RESTRICT ON UPDATE RESTRICT
);

-- FK 조회 인덱스(BE1 규칙: FK마다 조회 인덱스). events.opportunity_id는 UNIQUE 선두 열이라 생략
CREATE INDEX ix_notice_cancellation_events_api_call ON notice_cancellation_events (source_api_call_id);
CREATE INDEX ix_notice_cancellation_targets_unit ON notice_cancellation_targets (application_unit_id);

-- 추가만 허용(원장 불변)
CREATE FUNCTION fn_be2_cancellation_ledger_append_only() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    RAISE EXCEPTION '공고 취소 원장(%)은 추가만 할 수 있습니다', TG_TABLE_NAME USING ERRCODE = '55000';
END;
$$;

CREATE TRIGGER tg_notice_cancellation_events_append_only
    BEFORE UPDATE OR DELETE ON notice_cancellation_events
    FOR EACH ROW EXECUTE FUNCTION fn_be2_cancellation_ledger_append_only();

CREATE TRIGGER tg_notice_cancellation_targets_append_only
    BEFORE UPDATE OR DELETE ON notice_cancellation_targets
    FOR EACH ROW EXECUTE FUNCTION fn_be2_cancellation_ledger_append_only();

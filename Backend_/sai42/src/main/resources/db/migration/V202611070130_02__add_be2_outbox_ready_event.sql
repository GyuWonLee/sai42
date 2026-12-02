-- DB-02 M5 — READY 이벤트(notice.version.ready.v1) 139 행 (READY 2판 2장 + 3판 확정 R1~R4)
--
-- - 공유 trigger 사전에 NOTICE_VERSION_READY 추가(BE1 은솔님 동의: DDL은 BE2 마이그레이션). change_type MODIFIED는 이미 있음.
-- - READY 근거 칸: source_transition_id(= READY 015 id = eventId), source_transition_seq(부모 003 READY 전이 seq).
--   READY 행만 값, 나머지 행은 NULL(기존 행 모두 통과).
-- - READY 전용 UNIQUE (단위 002, 단위 버전 번호, 전이 seq, basis): 같은 전이 재저장은 새 행 없음, 하향 후 다시 READY는 새 사건.
-- - 기존 uqx_ntc_outbox_revision_basis(VERSION_CREATED·CORRECTED 전용)와 ON CONFLICT 문장은 바꾸지 않는다.
-- - 채택 변경 이벤트(NOTICE_ANALYSIS_INPUT_CHANGED, source_pointer_seq)는 BE1 사전 값 합의 뒤 별도 마이그레이션.
ALTER DOMAIN d_reanalysis_trigger DROP CONSTRAINT d_reanalysis_trigger_check;
ALTER DOMAIN d_reanalysis_trigger ADD CONSTRAINT d_reanalysis_trigger_check
    CHECK (VALUE IN ('COMPANY_PROFILE_CHANGED', 'COMPANY_EVIDENCE_CONFIRMED', 'COMPANY_EVIDENCE_DELETED',
                     'COMPANY_INFO_RESPONSE_RECORDED', 'ADMIN_AUTHORITY_REVOKED', 'INTEREST_INDUSTRIES_CHANGED',
                     'NOTICE_VERSION_CREATED', 'NOTICE_CORRECTED', 'ON_DEMAND_REQUESTED', 'SCHEDULED_DAILY_REFRESH',
                     'NOTICE_VERSION_READY'));

ALTER TABLE notice_outbox_events
    ADD COLUMN source_transition_id  uuid   NULL,
    ADD COLUMN source_transition_seq bigint NULL CHECK (source_transition_seq IS NULL OR source_transition_seq > 0);

ALTER TABLE notice_outbox_events
    ADD CONSTRAINT ck_ntc_outbox_ready_required CHECK (trigger_type <> 'NOTICE_VERSION_READY' OR (
            event_type = 'notice.version.ready.v1' AND change_type = 'MODIFIED' AND company_id IS NULL
        AND source_notice_version_no IS NOT NULL
        AND source_transition_id IS NOT NULL AND source_transition_seq IS NOT NULL)),
    ADD CONSTRAINT ck_ntc_outbox_ready_only CHECK (trigger_type = 'NOTICE_VERSION_READY'
        OR (source_transition_id IS NULL AND source_transition_seq IS NULL)),
    ADD CONSTRAINT fk_ntc_outbox_source_transition FOREIGN KEY (source_transition_id)
        REFERENCES processing_run (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

CREATE UNIQUE INDEX uqx_ntc_outbox_ready_basis
    ON notice_outbox_events (opportunity_id, source_notice_version_no, source_transition_seq, data_basis)
    WHERE trigger_type = 'NOTICE_VERSION_READY' AND company_id IS NULL;

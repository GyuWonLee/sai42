-- DB-09 채택 변경 이벤트(notice.analysis-input.changed.v1) 139 행 (DB-03 2부 4.2·4.3 + BE3 11-06 확정 B4·B5)
--
-- - 공유 trigger 사전에 NOTICE_ANALYSIS_INPUT_CHANGED 추가(BE1 은솔님 11-06 동의: DDL은 BE2 마이그레이션, change_type MODIFIED).
-- - source_pointer_seq: 채택 변경 행만 값(새 pointerSeq), 나머지 행은 NULL(기존 행 모두 통과).
-- - 채택 변경 전용 UNIQUE (단위 002, 단위 버전 번호, pointerSeq, basis): 같은 채택 변경 재기록은 새 행 없음(B5 안정 사건 키).
-- - 부모 공고 overall이 READY일 때만 기록한다(B4, 서비스). READY가 아니면 다음 READY 이벤트가 그때의 묶음을 전달한다.
-- - 순서: V202611070130_02(READY) 뒤, BE1 122(V202611071000_01) 앞에 backend 반영.
ALTER DOMAIN d_reanalysis_trigger DROP CONSTRAINT d_reanalysis_trigger_check;
ALTER DOMAIN d_reanalysis_trigger ADD CONSTRAINT d_reanalysis_trigger_check
    CHECK (VALUE IN ('COMPANY_PROFILE_CHANGED', 'COMPANY_EVIDENCE_CONFIRMED', 'COMPANY_EVIDENCE_DELETED',
                     'COMPANY_INFO_RESPONSE_RECORDED', 'ADMIN_AUTHORITY_REVOKED', 'INTEREST_INDUSTRIES_CHANGED',
                     'NOTICE_VERSION_CREATED', 'NOTICE_CORRECTED', 'ON_DEMAND_REQUESTED', 'SCHEDULED_DAILY_REFRESH',
                     'NOTICE_VERSION_READY', 'NOTICE_ANALYSIS_INPUT_CHANGED'));

ALTER TABLE notice_outbox_events
    ADD COLUMN source_pointer_seq bigint NULL CHECK (source_pointer_seq IS NULL OR source_pointer_seq > 0);

ALTER TABLE notice_outbox_events
    ADD CONSTRAINT ck_ntc_outbox_input_change_required CHECK (trigger_type <> 'NOTICE_ANALYSIS_INPUT_CHANGED' OR (
            event_type = 'notice.analysis-input.changed.v1' AND change_type = 'MODIFIED' AND company_id IS NULL
        AND source_notice_version_no IS NOT NULL AND source_pointer_seq IS NOT NULL)),
    ADD CONSTRAINT ck_ntc_outbox_pointer_seq_only CHECK (trigger_type = 'NOTICE_ANALYSIS_INPUT_CHANGED'
        OR source_pointer_seq IS NULL);

CREATE UNIQUE INDEX uqx_ntc_outbox_input_change_basis
    ON notice_outbox_events (opportunity_id, source_notice_version_no, source_pointer_seq, data_basis)
    WHERE trigger_type = 'NOTICE_ANALYSIS_INPUT_CHANGED' AND company_id IS NULL;

-- 139 notice_outbox_events: 정정 DRAFT 관측 이벤트(NOTICE_CORRECTION_DRAFTED)와 OBSERVED 전달 완료(BE3 은찬님 11-07 합의)
--
-- - 선행: BE3 V202611072400_03(공용 도메인 d_dispatch_disposition OBSERVED, d_reanalysis_trigger NOTICE_CORRECTION_DRAFTED).
--   이 파일은 그 뒤 번호로 backend에 들어간다(Flyway outOfOrder false).
-- - 언제: 공개(FINALIZED) 버전이 있는 공고에 정정 DRAFT가 처음 생길 때 1회, 같은 DRAFT의 입력(input_hash)이 다시 바뀔 때 1회.
--   basis별 두 행(PUBLIC_ONLY·COMPANY_SHARED), companyId 없음, changeType MODIFIED, changedResource = DRAFT 003.
-- - source_input_hash: 그때의 DRAFT input_hash. 같은 DRAFT라도 입력이 바뀌면 새 사건이라 기존 UNIQUE(공고·차수·이벤트·basis)로는
--   구분이 안 되므로 전용 칸·전용 UNIQUE(DRAFT 003, input_hash, basis)를 둔다.
-- - BE3 응답 OBSERVED는 작업을 만들지 않으므로 analysis_job_id 없이 DELIVERED로 닫을 수 있게 한다(V202611070001_02와 같은 방식).

ALTER TABLE notice_outbox_events
    ADD COLUMN source_input_hash text NULL CHECK (source_input_hash IS NULL OR btrim(source_input_hash) <> '');

ALTER TABLE notice_outbox_events
    ADD CONSTRAINT ck_ntc_outbox_correction_drafted_required CHECK (trigger_type <> 'NOTICE_CORRECTION_DRAFTED' OR (
        source_input_hash IS NOT NULL AND source_notice_version_no IS NOT NULL AND change_type = 'MODIFIED'
        AND company_id IS NULL)),
    ADD CONSTRAINT ck_ntc_outbox_input_hash_only CHECK (trigger_type = 'NOTICE_CORRECTION_DRAFTED'
        OR source_input_hash IS NULL),
    ADD CONSTRAINT ck_ntc_outbox_observed_only_correction CHECK (disposition IS DISTINCT FROM 'OBSERVED'
        OR trigger_type = 'NOTICE_CORRECTION_DRAFTED');

ALTER TABLE notice_outbox_events DROP CONSTRAINT ck_ntc_outbox_delivered_required;
ALTER TABLE notice_outbox_events
    ADD CONSTRAINT ck_ntc_outbox_delivered_required CHECK (delivery_status <> 'DELIVERED'
        OR (disposition IS NOT NULL AND delivered_at IS NOT NULL
            AND (analysis_job_id IS NOT NULL OR disposition IN ('STALE_IGNORED', 'OBSERVED'))));

CREATE UNIQUE INDEX uqx_ntc_outbox_correction_drafted_basis
    ON notice_outbox_events (aggregate_id, source_input_hash, data_basis)
    WHERE trigger_type = 'NOTICE_CORRECTION_DRAFTED';

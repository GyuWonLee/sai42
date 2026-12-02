-- 138 BE3 재분석 접수가 STALE_IGNORED(최신 상태로 대체되어 무시)로 닫을 때, 연결된 기존 분석 작업이 없으면
-- analysisJobId가 없다(BE3 READY 확정 R3). 그 밖의 처리 방식은 지금처럼 작업 ID가 있어야 한다.
ALTER TABLE company_outbox_events
    DROP CONSTRAINT ck_co_outbox_delivered;

ALTER TABLE company_outbox_events
    ADD CONSTRAINT ck_co_outbox_delivered CHECK (delivery_status <> 'DELIVERED'
        OR (disposition IS NOT NULL AND delivered_at IS NOT NULL
            AND (analysis_job_id IS NOT NULL OR disposition = 'STALE_IGNORED')));

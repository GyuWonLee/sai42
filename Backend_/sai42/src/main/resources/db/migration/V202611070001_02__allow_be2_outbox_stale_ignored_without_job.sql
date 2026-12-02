-- 139 notice_outbox_events: STALE_IGNORED 응답은 analysis_job_id 없이도 DELIVERED로 닫을 수 있게 한다
-- (READY 3판 R3, BE3 은찬님 11-06 확정: 기존 작업이 확인될 때만 analysisJobId, 없으면 null).
--
-- - 바꾸는 것: "DELIVERED면 job id·disposition·delivered_at 필수" → job id는 disposition이 STALE_IGNORED가 아닐 때만 필수.
--   disposition·delivered_at 필수는 그대로.
-- - BE1 138은 같은 규칙을 V202611070000_01에서 바꾸고, 공통 OutboxDelivery도 같은 반영 묶음에서 바뀐다(은솔님 11-06 합의).
--   병합 순서: BE1 V202611070000_01 → 이 파일.
-- - 원래 CHECK는 이름 없이 만들어져 자동 이름이므로 정의로 찾아 지운다. 기존 행은 새 조건이 더 넓어 모두 통과한다.
DO $$
DECLARE
    v_name text;
BEGIN
    SELECT c.conname INTO v_name
    FROM pg_constraint c
    WHERE c.conrelid = 'notice_outbox_events'::regclass AND c.contype = 'c'
      AND pg_get_constraintdef(c.oid) LIKE '%analysis_job_id IS NOT NULL%'
      AND pg_get_constraintdef(c.oid) LIKE '%disposition IS NOT NULL%';
    IF v_name IS NULL THEN
        RAISE EXCEPTION '139 DELIVERED 필수 CHECK를 찾지 못했습니다';
    END IF;
    EXECUTE format('ALTER TABLE notice_outbox_events DROP CONSTRAINT %I', v_name);
END $$;

ALTER TABLE notice_outbox_events
    ADD CONSTRAINT ck_ntc_outbox_delivered_required CHECK (delivery_status <> 'DELIVERED'
        OR (disposition IS NOT NULL AND delivered_at IS NOT NULL
            AND (analysis_job_id IS NOT NULL OR disposition = 'STALE_IGNORED')));

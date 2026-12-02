-- 119번 티켓: 대표값 충돌(CONFLICT) 사유 코드(ERD 11-02판 051 보완).
-- 회원 입력값과 공공 값이 다를 때 왜 확인이 필요한지 조회가 그대로 읽는다(설명 문장에서 잘라 읽지 않음).
--   PUBLIC_REQUIRED: 판정 직결 항목이라 공공 값을 대표로 둠(기업명·사업 상태·부정당 제재·조달 등록)
--   PUBLIC_CHANGED_AFTER_CONFIRM: 회원이 확인한 뒤 공공 값이 바뀌었거나 확인 기록이 없음(회원 값 유지)
-- 이전 확정본에는 CONFLICT가 없으므로(72번은 공공 값끼리 우선순위로 RESOLVED) 기존 행은 모두 NULL이다.
ALTER TABLE resolved_profile_values
    ADD COLUMN conflict_code text NULL;

ALTER TABLE resolved_profile_values
    ADD CONSTRAINT ck_resolved_values_conflict_code
        CHECK (conflict_code IS NULL OR conflict_code IN ('PUBLIC_REQUIRED', 'PUBLIC_CHANGED_AFTER_CONFIRM')),
    ADD CONSTRAINT ck_resolved_values_conflict_has_code
        CHECK ((resolution_status = 'CONFLICT') = (conflict_code IS NOT NULL));

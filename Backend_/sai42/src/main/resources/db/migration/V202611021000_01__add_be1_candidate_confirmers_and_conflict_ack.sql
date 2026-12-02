-- 119번 티켓: 후보 확인자와 공공 값 충돌 확인 기록(ERD 11-02판 048·050·074 보완).
-- 사용자가 입력·확인한 기업 정보는 변경자와 시각을 남기고 조회에 이름을 준다(HANDOFF 4장 변경자 원칙).

-- 074 특허 후보 확인(맞음 → VERIFIED·MANUAL, 아님 → REJECTED). 결과는 다시 바꿀 수 있고 바꿀 때마다 확인자·시각을 갱신한다.
ALTER TABLE company_patent_relations
    ADD COLUMN confirmed_by_user_id uuid NULL;

ALTER TABLE company_patent_relations
    ADD CONSTRAINT fk_patent_rel_confirmed_by FOREIGN KEY (confirmed_by_user_id)
        REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT ck_patent_rel_confirmed_at CHECK (confirmed_by_user_id IS NULL OR confirmed_at IS NOT NULL);

CREATE INDEX ix_company_patent_relations_confirmed_by ON company_patent_relations (confirmed_by_user_id)
    WHERE confirmed_by_user_id IS NOT NULL;

-- 048 후보를 사람이 확인하면 회원 ID를 남긴다. reviewed_by_ref는 'user', 자동 승인은 기존처럼 'system:...'이고 이 칸은 비운다.
ALTER TABLE company_match_candidates
    ADD COLUMN reviewed_by_user_id uuid NULL;

ALTER TABLE company_match_candidates
    ADD CONSTRAINT fk_match_cand_reviewed_by FOREIGN KEY (reviewed_by_user_id)
        REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT ck_match_cand_reviewed_by_user CHECK (reviewed_by_user_id IS NULL
        OR (reviewed_by_ref = 'user' AND reviewed_at IS NOT NULL));

CREATE INDEX ix_match_cand_reviewed_by ON company_match_candidates (reviewed_by_user_id)
    WHERE reviewed_by_user_id IS NOT NULL;

-- 050 직접 입력값이 공공 값과 달라 회원이 "그래도 이 값"으로 확인했을 때 본 공공 관측. 확정은 이 관측이 지금 공공 값과 같으면
-- 회원 값을 대표값으로, 그 뒤 공공 값이 바뀌었으면 CONFLICT(확인 필요)로 둔다. 같은 기업 관측인지는 서비스가 검사한다.
ALTER TABLE user_supplements
    ADD COLUMN conflict_acknowledged_observation_id uuid NULL;

ALTER TABLE user_supplements
    ADD CONSTRAINT fk_user_supplements_conflict_ack FOREIGN KEY (conflict_acknowledged_observation_id)
        REFERENCES source_observations (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

CREATE INDEX ix_user_supplements_conflict_ack ON user_supplements (conflict_acknowledged_observation_id)
    WHERE conflict_acknowledged_observation_id IS NOT NULL;

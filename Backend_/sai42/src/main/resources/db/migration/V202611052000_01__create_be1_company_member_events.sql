-- 155 기업 회원 변경 이력(추가 전용, 코드는 INSERT만). 관리자 이전(API 6.8)·회원 내보내기·7일 되돌리기를 처리자·시각과 남긴다.
--   ADMIN_TRANSFERRED: member_id = 새 관리자 연결(140), related_member_id = 이전 관리자 연결, reason = 이전 사유(선택)
--   MEMBER_REMOVED: member_id = 내보낸 연결(종료됨). related_member_id 없음
--   MEMBER_RESTORED: member_id = 되돌려 새로 만든 연결, related_member_id = 내보냈던 원래 연결
-- 운영자 처리는 141 operator_audit_logs에 남긴다.
CREATE TABLE company_member_events
(
    id                uuid        NOT NULL,
    created_at        timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id        uuid        NOT NULL,
    event_type        text        NOT NULL,
    member_id         uuid        NOT NULL,
    user_id           uuid        NOT NULL,
    related_member_id uuid        NULL,
    actor_user_id     uuid        NOT NULL,
    reason            text        NULL,
    occurred_at       timestamptz NOT NULL,
    CONSTRAINT pk_company_member_events PRIMARY KEY (id),
    CONSTRAINT fk_member_events_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_member_events_member FOREIGN KEY (member_id)
        REFERENCES company_members (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_member_events_user FOREIGN KEY (user_id)
        REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_member_events_related_member FOREIGN KEY (related_member_id)
        REFERENCES company_members (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_member_events_actor FOREIGN KEY (actor_user_id)
        REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT ck_member_events_type CHECK (event_type IN ('ADMIN_TRANSFERRED', 'MEMBER_REMOVED', 'MEMBER_RESTORED')),
    -- 내보내기만 상대 연결이 없다
    CONSTRAINT ck_member_events_related CHECK ((event_type = 'MEMBER_REMOVED') = (related_member_id IS NULL)),
    -- 사유는 관리자 이전에만, 있으면 공백이 아니어야 한다
    CONSTRAINT ck_member_events_reason CHECK (reason IS NULL
        OR (event_type = 'ADMIN_TRANSFERRED' AND btrim(reason) <> ''))
);

-- 기업별 최근 이력(회원 목록의 최근 7일 내보낸 회원)
CREATE INDEX ix_member_events_company ON company_member_events (company_id, event_type, occurred_at DESC);
-- 되돌리기 조건(그 연결의 내보내기 기록, 이미 되돌렸는지)
CREATE INDEX ix_member_events_member ON company_member_events (member_id, event_type);
CREATE INDEX ix_member_events_related ON company_member_events (related_member_id) WHERE related_member_id IS NOT NULL;
CREATE INDEX ix_member_events_user ON company_member_events (user_id);
CREATE INDEX ix_member_events_actor ON company_member_events (actor_user_id);

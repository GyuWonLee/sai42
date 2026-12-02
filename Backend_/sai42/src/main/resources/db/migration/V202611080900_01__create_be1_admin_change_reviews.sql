-- 158 관리자 변경 재확인 보류(관리자 이의제기 인정, ACC-010·OPS-003). 인정할 때 옛 관리자가 입력한 프로필 항목(050)과
-- 올린 문서(075)를 보류로 만들고, 새 관리자가 하나씩 유지(KEPT)·삭제(DELETED)를 정할 때까지 판정 근거에서 뺀다.
--   PROFILE_ITEM: target_id = 050 item_id(버전이 바뀌어도 같은 항목). 보류 중이면 프로필 확정·근거 유효성에서 빠진다
--   DOCUMENT:     target_id = 075 id. 그 문서에서 확인된 항목은 parent_review_id로 묶인 PROFILE_ITEM 보류가 따로 있다
-- 050은 덮어쓰지 않는 기록이라 칸을 더하지 않고 보류를 따로 둔다(누가 언제 정했는지도 여기 남는다).
CREATE TABLE company_admin_change_reviews
(
    id                      uuid        NOT NULL,
    created_at              timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id              uuid        NOT NULL,
    affiliation_request_id  uuid        NOT NULL,
    target_type             text        NOT NULL,
    target_id               uuid        NOT NULL,
    parent_review_id        uuid        NULL,
    previous_author_user_id uuid        NOT NULL,
    status                  text        NOT NULL,
    decided_by_user_id      uuid        NULL,
    decided_at              timestamptz NULL,
    updated_at              timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    version                 bigint      NOT NULL DEFAULT 0,
    CONSTRAINT pk_company_admin_change_reviews PRIMARY KEY (id),
    CONSTRAINT fk_admin_change_reviews_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_admin_change_reviews_request FOREIGN KEY (affiliation_request_id)
        REFERENCES company_affiliation_requests (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_admin_change_reviews_parent FOREIGN KEY (parent_review_id)
        REFERENCES company_admin_change_reviews (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_admin_change_reviews_previous_author FOREIGN KEY (previous_author_user_id)
        REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_admin_change_reviews_decided_by FOREIGN KEY (decided_by_user_id)
        REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT ck_admin_change_reviews_target_type CHECK (target_type IN ('PROFILE_ITEM', 'DOCUMENT')),
    CONSTRAINT ck_admin_change_reviews_status CHECK (status IN ('PENDING', 'KEPT', 'DELETED')),
    -- 문서에 묶인 보류는 프로필 항목만
    CONSTRAINT ck_admin_change_reviews_parent CHECK (parent_review_id IS NULL OR target_type = 'PROFILE_ITEM'),
    -- 정한 보류는 정한 시각이 있다(시스템 정리는 정한 사람 없이 DELETED가 될 수 있다)
    CONSTRAINT ck_admin_change_reviews_decided CHECK ((status = 'PENDING') = (decided_at IS NULL)
        AND (status <> 'KEPT' OR decided_by_user_id IS NOT NULL)),
    CONSTRAINT ck_admin_change_reviews_version CHECK (version >= 0)
);

-- 대상마다 보류 중은 하나
CREATE UNIQUE INDEX uqx_admin_change_reviews_pending ON company_admin_change_reviews (company_id, target_type, target_id)
    WHERE status = 'PENDING';
-- 새 관리자 목록(기업별 상태·생성 순)
CREATE INDEX ix_admin_change_reviews_company ON company_admin_change_reviews (company_id, status, id);
CREATE INDEX ix_admin_change_reviews_request ON company_admin_change_reviews (affiliation_request_id);
CREATE INDEX ix_admin_change_reviews_parent ON company_admin_change_reviews (parent_review_id)
    WHERE parent_review_id IS NOT NULL;

CREATE TRIGGER tg_touch_updated_at
    BEFORE UPDATE ON company_admin_change_reviews
    FOR EACH ROW EXECUTE FUNCTION fn_touch_updated_at();

-- 155 회원 이력: 관리자 이의제기 인정으로 관리자가 바뀜(member_id = 새 관리자 연결, related_member_id = 옛 관리자 연결,
-- actor = 처리 운영자)
ALTER TABLE company_member_events DROP CONSTRAINT ck_member_events_type;
ALTER TABLE company_member_events ADD CONSTRAINT ck_member_events_type
    CHECK (event_type IN ('ADMIN_TRANSFERRED', 'MEMBER_REMOVED', 'MEMBER_RESTORED', 'ADMIN_CLAIM_TRANSFERRED'));

-- 148 company_notice_memos — 공고별 기업 내부 팀 메모(ERD 최종 v4 148, Jira S15P31A509-107, API-TBD-020 MVP 포함 확정)
--
-- - 회사 MEMBER/ADMIN·CONNECTED만 조회/작성. 작성자 또는 같은 기업 ADMIN만 version 비교 후 수정/soft delete(서비스 규칙).
-- - 작성자 기업 연결 종료 후에도 author FK는 이력으로 유지한다. 삭제는 deleted_at(soft delete)만, DELETE는 하지 않는다.
-- - AI 검색·프로필·추천 근거에 포함하지 않는다. 입력 길이 제한·HTML 이스케이프는 API 계층.
CREATE TABLE company_notice_memos (
    id              uuid        NOT NULL,
    created_at      timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id      uuid        NOT NULL,
    opportunity_id  uuid        NOT NULL,
    author_user_id  uuid        NOT NULL,
    body            text        NOT NULL CHECK (btrim(body) <> ''),
    version         bigint      NOT NULL DEFAULT 0 CHECK (version >= 0),
    updated_at      timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at      timestamptz NULL,
    CONSTRAINT pk_company_notice_memos PRIMARY KEY (id),
    CONSTRAINT fk_company_notice_memos_company FOREIGN KEY (company_id) REFERENCES companies (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_company_notice_memos_opportunity FOREIGN KEY (opportunity_id) REFERENCES opportunity (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_company_notice_memos_author FOREIGN KEY (author_user_id) REFERENCES users (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT
);

CREATE INDEX ix_memo_company_notice
    ON company_notice_memos (company_id, opportunity_id, created_at DESC) WHERE deleted_at IS NULL;
CREATE INDEX ix_memo_author ON company_notice_memos (author_user_id);

CREATE TRIGGER tg_touch_updated_at
    BEFORE UPDATE ON company_notice_memos
    FOR EACH ROW EXECUTE FUNCTION fn_touch_updated_at();

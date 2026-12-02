-- S15P31A509-108 개인 숨김: ERD 149 user_notice_states (BE1 회신 2026-11-05: BE2가 _02로 생성)
-- - 개인·현재 기업 문맥별 공고 상태. 108 범위는 숨김·해제·숨긴 목록만이며, 열람 컬럼(last_opened_at·last_seen_revision_no)은
--   107 읽음 기록이 쓴다(이 마이그레이션은 ERD 컬럼을 그대로 만든다).
-- - 숨김은 홈 추천에서만 기본 제외하고 일반 공고 검색은 제외하지 않는다(ERD 149·8280행). 추천 결과·그룹은 바꾸지 않는다.
-- - 번호: backend 최신 V202611051810_02 바로 뒤, 열린 브랜치(!101 V202611051820_01·BE1 V202611052000_01·BE3 V202611052100~2111_03)보다 앞(outOfOrder=false, 먼저 배포해도 뒤 브랜치가 막히지 않게).
CREATE TABLE user_notice_states (
    user_id                uuid        NOT NULL,
    company_id             uuid        NOT NULL,
    opportunity_id         uuid        NOT NULL,
    created_at             timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    is_hidden              boolean     NOT NULL DEFAULT false,
    hidden_at              timestamptz NULL,
    last_opened_at         timestamptz NULL,
    last_seen_revision_no  bigint      NULL CHECK (last_seen_revision_no > 0),
    updated_at             timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_user_notice_states PRIMARY KEY (user_id, company_id, opportunity_id),
    CONSTRAINT fk_user_notice_states_user FOREIGN KEY (user_id) REFERENCES users (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_user_notice_states_company FOREIGN KEY (company_id) REFERENCES companies (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_user_notice_states_opportunity FOREIGN KEY (opportunity_id) REFERENCES opportunity (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT ck_user_notice_states_hidden_at CHECK (is_hidden = (hidden_at IS NOT NULL))
);

CREATE INDEX ix_notice_states_hidden ON user_notice_states (user_id, company_id, hidden_at DESC) WHERE is_hidden;
CREATE INDEX ix_notice_states_notice ON user_notice_states (opportunity_id, last_seen_revision_no);

CREATE TRIGGER tg_touch_updated_at
    BEFORE UPDATE ON user_notice_states
    FOR EACH ROW EXECUTE FUNCTION fn_touch_updated_at();

-- 156 마지막 연결 회원이 떠난 기업의 자료 정리 사건. 마지막 회원 탈퇴 트랜잭션에서 PENDING으로 남기고,
-- 보관 기간(설정값, 기본 30일)이 지나면 정리 작업이 회원 작성 기업 자료를 지운 뒤 DONE으로 닫는다.
-- 보관 기간 안에 다시 연결 회원이 생기면(최초 관리자 확정) CANCELLED. id는 BE2·BE3가 자기 정리를 붙이는 사건 ID다.
CREATE TABLE company_abandonment_cleanups
(
    id              uuid        NOT NULL,
    created_at      timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at      timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id      uuid        NOT NULL,
    -- 마지막 연결이 끝난 시각. 정리 시점은 실행 때 이 시각 + 보관 기간으로 계산한다(설정 변경이 대기 중인 건에도 적용)
    last_left_at    timestamptz NOT NULL,
    cleanup_status  text        NOT NULL,
    -- 정리 작업 재시도(실패한 것만 다음 주기에 다시)
    attempt_count   integer     NOT NULL DEFAULT 0,
    next_attempt_at timestamptz NULL,
    last_error      text        NULL,
    completed_at    timestamptz NULL,
    cancelled_at    timestamptz NULL,
    CONSTRAINT pk_company_abandonment_cleanups PRIMARY KEY (id),
    CONSTRAINT fk_abandonment_cleanups_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT ck_abandonment_cleanups_status CHECK (cleanup_status IN ('PENDING', 'DONE', 'CANCELLED')),
    CONSTRAINT ck_abandonment_cleanups_attempts CHECK (attempt_count >= 0),
    CONSTRAINT ck_abandonment_cleanups_completed CHECK ((cleanup_status = 'DONE') = (completed_at IS NOT NULL)),
    CONSTRAINT ck_abandonment_cleanups_cancelled CHECK ((cleanup_status = 'CANCELLED') = (cancelled_at IS NOT NULL))
);

-- 기업마다 대기 중인 정리는 하나
CREATE UNIQUE INDEX uqx_abandonment_cleanups_pending ON company_abandonment_cleanups (company_id)
    WHERE cleanup_status = 'PENDING';
-- 정리 작업이 기한 지난 대기 건을 찾는다
CREATE INDEX ix_abandonment_cleanups_due ON company_abandonment_cleanups (last_left_at)
    WHERE cleanup_status = 'PENDING';

CREATE TRIGGER tg_touch_updated_at BEFORE UPDATE ON company_abandonment_cleanups
    FOR EACH ROW EXECUTE FUNCTION fn_touch_updated_at();

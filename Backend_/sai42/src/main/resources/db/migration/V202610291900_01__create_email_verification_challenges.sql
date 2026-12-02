-- 151 가입 이메일 인증 challenge(ERD 151, 11.4를 Redis에서 RDB로 이전).
-- 가입 트랜잭션이 이 행을 잠그고 consumed_at을 기록해 계정 생성과 함께 커밋·롤백한다(Redis·RDB 분리 커밋 보완 규칙 불필요).
-- 이메일·코드·proof 원문은 저장하지 않고 EMAIL_VERIFICATION_SECRET HMAC만 둔다.
-- 상태 전이(발급·재발송·확인·소비)는 서비스가 행 잠금으로 처리한다(docs/backend/service-rules.md).
-- 버전은 BE2 1차 마이그레이션(V202610281920_02) 바로 뒤로 둔다.

CREATE TABLE email_verification_challenges
(
    id                  uuid        NOT NULL,
    created_at          timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    email_fp            text        NOT NULL,
    purpose             text        NOT NULL,
    state               text        NOT NULL,
    code_digest         text        NULL,
    code_version        bigint      NOT NULL,
    digest_key_version  text        NOT NULL,
    failure_count       integer     NOT NULL DEFAULT 0,
    code_expires_at     timestamptz NOT NULL,
    resend_available_at timestamptz NOT NULL,
    absolute_expires_at timestamptz NOT NULL,
    verified_at         timestamptz NULL,
    proof_digest        text        NULL,
    proof_expires_at    timestamptz NULL,
    consumed_at         timestamptz NULL,
    updated_at          timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    version             bigint      NOT NULL DEFAULT 0,
    CONSTRAINT pk_email_verification_challenges PRIMARY KEY (id),
    CONSTRAINT ck_email_challenges_email_fp CHECK (btrim(email_fp) <> ''),
    CONSTRAINT ck_email_challenges_purpose CHECK (purpose = 'SIGNUP_EMAIL'),
    CONSTRAINT ck_email_challenges_state CHECK (state IN ('ISSUED', 'VERIFIED', 'LOCKED')),
    CONSTRAINT ck_email_challenges_code_version CHECK (code_version > 0),
    CONSTRAINT ck_email_challenges_digest_key_version CHECK (btrim(digest_key_version) <> ''),
    CONSTRAINT ck_email_challenges_failure_count CHECK (failure_count BETWEEN 0 AND 5),
    CONSTRAINT ck_email_challenges_version CHECK (version >= 0),
    -- 확인 대기(ISSUED)만 코드가 있고, 5번째 실패에서 잠근다
    CONSTRAINT ck_email_challenges_issued_code CHECK (
        (state = 'ISSUED' AND code_digest IS NOT NULL AND btrim(code_digest) <> '' AND failure_count < 5)
        OR (state <> 'ISSUED' AND code_digest IS NULL)),
    CONSTRAINT ck_email_challenges_verified CHECK (
        (state = 'VERIFIED' AND verified_at IS NOT NULL AND proof_digest IS NOT NULL AND btrim(proof_digest) <> ''
            AND proof_expires_at IS NOT NULL)
        OR (state <> 'VERIFIED' AND num_nonnulls(verified_at, proof_digest, proof_expires_at) = 0)),
    CONSTRAINT ck_email_challenges_locked CHECK ((state = 'LOCKED') = (failure_count = 5)),
    -- 절대 수명(최초 발급 후 30분)은 재발송·확인으로 늘리지 않는다
    CONSTRAINT ck_email_challenges_expiry CHECK (created_at < absolute_expires_at
        AND code_expires_at <= absolute_expires_at),
    CONSTRAINT ck_email_challenges_proof_expiry CHECK (proof_expires_at IS NULL
        OR (proof_expires_at > verified_at AND proof_expires_at <= absolute_expires_at
            AND proof_expires_at <= verified_at + interval '10 minutes')),
    CONSTRAINT ck_email_challenges_consumed CHECK (consumed_at IS NULL
        OR (state = 'VERIFIED' AND consumed_at >= verified_at AND consumed_at < proof_expires_at
            AND consumed_at < absolute_expires_at))
);

-- 이메일·목적마다 소비되지 않은 challenge는 하나다(새 발급은 기존 행을 지우고 만든다).
CREATE UNIQUE INDEX uqx_email_challenges_pending ON email_verification_challenges (email_fp, purpose)
    WHERE consumed_at IS NULL;
-- 만료된 미소비 challenge 정리
CREATE INDEX ix_email_challenges_expiry ON email_verification_challenges (absolute_expires_at)
    WHERE consumed_at IS NULL;

CREATE TRIGGER tg_touch_updated_at BEFORE UPDATE ON email_verification_challenges
    FOR EACH ROW EXECUTE FUNCTION fn_touch_updated_at();

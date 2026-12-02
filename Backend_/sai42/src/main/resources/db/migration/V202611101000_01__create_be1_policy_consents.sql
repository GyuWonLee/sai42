-- 144 약관 버전·145 동의 이력(API 6.2 가입 동의, 6.23 약관 조회). ERD 설계의 content_url 대신 본문을 DB에 둔다:
-- 회원이 동의한 바로 그 버전의 전문을 바꿀 수 없게 보관하고 해시로 증명한다(별도 문서 호스팅 없음).
--   policy_type: TERMS(이용약관)·PRIVACY(개인정보 수집·이용)·COMPANY_DATA_AI(기업정보 활용·AI 안내)·EMAIL_NOTIFICATION(알림 메일, 206)
--   content:     마크다운 본문. content_hash = 본문 UTF-8 바이트의 SHA-256(16진 소문자)
--   게시한 버전은 고치거나 지울 수 없다. 개정은 새 버전 행이고, 은퇴 시각(retired_at)만 한 번 정할 수 있다.
--   본문은 이 파일에 넣지 않는다. 원문이 확정되면 별도 마이그레이션으로 넣는다.
CREATE TABLE policy_document_versions
(
    id           uuid        NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    policy_type  text        NOT NULL,
    version      text        NOT NULL,
    title        text        NOT NULL,
    content      text        NOT NULL,
    content_hash text        NOT NULL,
    is_required  boolean     NOT NULL,
    effective_at timestamptz NOT NULL,
    retired_at   timestamptz,
    CONSTRAINT pk_policy_document_versions PRIMARY KEY (id),
    CONSTRAINT uq_policy_document_versions_type_version UNIQUE (policy_type, version),
    CONSTRAINT ck_policy_type CHECK (policy_type IN ('TERMS', 'PRIVACY', 'COMPANY_DATA_AI', 'EMAIL_NOTIFICATION')),
    CONSTRAINT ck_policy_version CHECK (btrim(version) <> ''),
    CONSTRAINT ck_policy_title CHECK (btrim(title) <> ''),
    CONSTRAINT ck_policy_content CHECK (btrim(content) <> ''),
    CONSTRAINT ck_policy_content_hash CHECK (content_hash = encode(sha256(convert_to(content, 'UTF8')), 'hex')),
    CONSTRAINT ck_policy_retired CHECK (retired_at IS NULL OR effective_at <= retired_at)
);

CREATE INDEX ix_policy_effective ON policy_document_versions (policy_type, effective_at DESC);

-- 게시한 버전은 은퇴 시각을 한 번 정하는 것 말고는 바꿀 수 없고 지울 수 없다(동의 증빙)
CREATE FUNCTION fn_be1_policy_version_guard() RETURNS trigger
    LANGUAGE plpgsql
AS
$$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'policy_version_immutable: published policy versions cannot be deleted'
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    IF (NEW.id, NEW.created_at, NEW.policy_type, NEW.version, NEW.title, NEW.content, NEW.content_hash,
        NEW.is_required, NEW.effective_at)
        IS DISTINCT FROM
       (OLD.id, OLD.created_at, OLD.policy_type, OLD.version, OLD.title, OLD.content, OLD.content_hash,
        OLD.is_required, OLD.effective_at)
       OR (OLD.retired_at IS NOT NULL AND NEW.retired_at IS DISTINCT FROM OLD.retired_at) THEN
        RAISE EXCEPTION 'policy_version_immutable: only retired_at can be set once'
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER tg_policy_document_versions_guard
    BEFORE UPDATE OR DELETE ON policy_document_versions
    FOR EACH ROW EXECUTE FUNCTION fn_be1_policy_version_guard();

-- 145 동의 이력. 추가만 한다(동의·철회·확인 모두 새 행). event_sequence는 사용자별 1부터 늘어나는 순번이다.
--   request_id: 동의를 남긴 요청(같은 요청의 같은 버전은 한 번만)
CREATE TABLE user_consent_events
(
    id                         uuid        NOT NULL,
    user_id                    uuid        NOT NULL,
    policy_document_version_id uuid        NOT NULL,
    decision                   text        NOT NULL,
    occurred_at                timestamptz NOT NULL,
    request_id                 text        NOT NULL,
    event_sequence             bigint      NOT NULL,
    CONSTRAINT pk_user_consent_events PRIMARY KEY (id),
    CONSTRAINT fk_consent_events_user FOREIGN KEY (user_id)
        REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_consent_events_policy FOREIGN KEY (policy_document_version_id)
        REFERENCES policy_document_versions (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT ck_consent_decision CHECK (decision IN ('AGREED', 'WITHDRAWN', 'ACKNOWLEDGED')),
    CONSTRAINT ck_consent_request_id CHECK (btrim(request_id) <> ''),
    CONSTRAINT ck_consent_sequence CHECK (event_sequence > 0),
    CONSTRAINT uq_consent_events_sequence UNIQUE (user_id, event_sequence),
    CONSTRAINT uq_consent_events_request UNIQUE (user_id, policy_document_version_id, request_id)
);

CREATE INDEX ix_consent_events_policy ON user_consent_events (policy_document_version_id);

CREATE TRIGGER tg_user_consent_events_append_only
    BEFORE UPDATE OR DELETE ON user_consent_events
    FOR EACH ROW EXECUTE FUNCTION fn_be1_append_only();

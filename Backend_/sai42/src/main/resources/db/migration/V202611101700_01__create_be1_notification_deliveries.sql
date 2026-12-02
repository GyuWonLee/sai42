-- 147 알림 메일 발송 기록(NTF-002, API 6.22). 예약 작업이 대상마다 한 행을 QUEUED로 만들고, 발송 작업이 가져가 보낸다.
-- 같은 사용자·같은 종류의 행은 한 번 발송할 때 한 통으로 묶는다. 수신 동의(145)·설정(146)·계정·기업·공고 상태는 발송 직전에 다시 보고
-- 맞지 않으면 CANCELLED로 남긴다. 외부 메일 전송은 DB와 함께 커밋되지 않으므로, 보냈는지 모르면 UNKNOWN으로 두고 다시 보내지 않는다.
--   deduplication_key: 같은 알림은 한 번만. 아침 요약은 사용자+서울 날짜, 마감 임박은 사용자+공고+마감 시각, 정정은 사용자+공고 버전
--   payload_json:      공고·버전 ID 위주(메일 본문은 발송할 때 다시 읽어 만든다). 인증 코드 등 비밀값은 넣지 않는다
--   lease_token·lease_expires_at: 발송 작업 선점(SKIP LOCKED). 둘 다 있거나 둘 다 없다
CREATE TABLE notification_deliveries
(
    id                      uuid        NOT NULL,
    created_at              timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    user_id                 uuid        NOT NULL,
    company_id              uuid,
    opportunity_id          uuid,
    opportunity_revision_id uuid,
    notification_type       text        NOT NULL,
    scheduled_at            timestamptz NOT NULL,
    status                  text        NOT NULL,
    deduplication_key       text        NOT NULL,
    payload_json            jsonb       NOT NULL,
    attempt_count           integer     NOT NULL DEFAULT 0,
    next_retry_at           timestamptz,
    lease_token             uuid,
    lease_expires_at        timestamptz,
    provider_message_id     text,
    sent_at                 timestamptz,
    last_error              text,
    updated_at              timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_notification_deliveries PRIMARY KEY (id),
    CONSTRAINT fk_notification_deliveries_user FOREIGN KEY (user_id)
        REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_notification_deliveries_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_notification_deliveries_opportunity FOREIGN KEY (opportunity_id)
        REFERENCES opportunity (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_notification_deliveries_revision FOREIGN KEY (opportunity_revision_id)
        REFERENCES opportunity_revision (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT ck_notification_deliveries_type
        CHECK (notification_type IN ('MORNING_DIGEST', 'DEADLINE_ALERT', 'NOTICE_CORRECTION')),
    CONSTRAINT ck_notification_deliveries_status
        CHECK (status IN ('QUEUED', 'SENDING', 'SENT', 'FAILED', 'CANCELLED', 'UNKNOWN')),
    CONSTRAINT ck_notification_deliveries_dedup CHECK (btrim(deduplication_key) <> ''),
    CONSTRAINT ck_notification_deliveries_payload CHECK (jsonb_typeof(payload_json) = 'object'),
    CONSTRAINT ck_notification_deliveries_attempts CHECK (attempt_count >= 0),
    CONSTRAINT ck_notification_deliveries_lease CHECK ((lease_token IS NULL) = (lease_expires_at IS NULL)),
    CONSTRAINT ck_notification_deliveries_sent CHECK (status <> 'SENT' OR sent_at IS NOT NULL),
    CONSTRAINT uq_notification_deliveries_dedup UNIQUE (deduplication_key)
);

-- 발송 작업이 가져갈 행(대기 중, 예정·재시도 시각 순)
CREATE INDEX ix_notification_deliveries_queued ON notification_deliveries (scheduled_at)
    WHERE status = 'QUEUED';
-- 선점이 끝난 발송 중 행 정리
CREATE INDEX ix_notification_deliveries_sending ON notification_deliveries (lease_expires_at)
    WHERE status = 'SENDING';
-- 사용자별 조회·탈퇴 정리
CREATE INDEX ix_notification_deliveries_user ON notification_deliveries (user_id);

CREATE TRIGGER tg_touch_updated_at
    BEFORE UPDATE ON notification_deliveries
    FOR EACH ROW EXECUTE FUNCTION fn_touch_updated_at();

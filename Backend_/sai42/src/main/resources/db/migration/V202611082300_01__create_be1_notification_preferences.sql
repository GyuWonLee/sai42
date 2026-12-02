-- 146 알림 수신 설정(NTF-001, API 6.22). 사용자당 한 행이고 처음 바꿀 때 만든다(행이 없으면 모두 꺼짐 기본값).
-- 설정은 이메일 수신 동의를 대신하지 않는다(동의 145, 발송 147은 별도). 신규·기존 사용자 모두 자동으로 켜지 않는다.
--   morning_send_time: 아침 요약 발송 시각. 06:00~22:00, 30분 단위(발송 작업이 30분마다 묶어 보낸다)
--   timezone_name:     MVP는 Asia/Seoul만
CREATE TABLE user_notification_preferences
(
    user_id                   uuid        NOT NULL,
    created_at                timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    morning_digest_enabled    boolean     NOT NULL DEFAULT false,
    deadline_alert_enabled    boolean     NOT NULL DEFAULT false,
    notice_correction_enabled boolean     NOT NULL DEFAULT false,
    timezone_name             text        NOT NULL DEFAULT 'Asia/Seoul',
    morning_send_time         time        NOT NULL DEFAULT '09:00',
    deadline_days_before      integer     NOT NULL DEFAULT 3,
    version                   bigint      NOT NULL DEFAULT 0,
    updated_at                timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_user_notification_preferences PRIMARY KEY (user_id),
    CONSTRAINT fk_notification_preferences_user FOREIGN KEY (user_id)
        REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT ck_notification_preferences_timezone CHECK (timezone_name = 'Asia/Seoul'),
    CONSTRAINT ck_notification_preferences_send_time CHECK (
        morning_send_time BETWEEN '06:00' AND '22:00'
        AND EXTRACT(MINUTE FROM morning_send_time) IN (0, 30)
        AND EXTRACT(SECOND FROM morning_send_time) = 0),
    CONSTRAINT ck_notification_preferences_days CHECK (deadline_days_before BETWEEN 0 AND 30),
    CONSTRAINT ck_notification_preferences_version CHECK (version >= 0)
);

CREATE TRIGGER tg_touch_updated_at
    BEFORE UPDATE ON user_notification_preferences
    FOR EACH ROW EXECUTE FUNCTION fn_touch_updated_at();

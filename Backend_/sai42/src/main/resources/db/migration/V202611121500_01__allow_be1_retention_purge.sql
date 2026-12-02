-- 약관(2026-11-11 시행)·개인정보 처리방침에 적은 보유 기간 파기. 추가 전용 기록 두 표는 고치거나 지울 수 없게 막혀 있다.
--   145 user_consent_events(약관·알림 메일 수신 동의·철회 기록): 탈퇴 후 1년 보관 뒤 파기
--   141 operator_audit_logs(운영 처리 기록, 소속 확인·이의제기 처리 이력 포함): 1년
-- 막음은 그대로 두고, 아래 SECURITY DEFINER 함수 안에서 보유 기간이 지난 행만 지울 수 있게 예외를 연다.
-- 보호 트리거는 056 근거 비우기(V202611102300_01)처럼 "현재 사용자가 표 소유자인가"로 판단하므로 앱이 설정값 등으로 우회할 수 없다.
-- 소유자라도 기간이 안 지난 행은 지우지 못한다. 시각은 DB now() 하나로 판단한다.
-- 다른 표(054·161 등)가 함께 쓰는 fn_be1_append_only는 그대로 두고 두 표의 트리거만 바꾼다.

CREATE FUNCTION fn_be1_consent_events_retention_only() RETURNS trigger
    LANGUAGE plpgsql
AS
$$
BEGIN
    IF TG_OP = 'DELETE'
        AND (SELECT pg_get_userbyid(relowner) = current_user FROM pg_class WHERE oid = TG_RELID)
        AND EXISTS (SELECT 1 FROM users u
                    WHERE u.id = OLD.user_id AND u.withdrawn_at <= now() - interval '1 year') THEN
        RETURN OLD;
    END IF;
    RAISE EXCEPTION 'append_only_violation: % rows cannot be updated or deleted', TG_TABLE_NAME
        USING ERRCODE = 'integrity_constraint_violation';
END;
$$;

CREATE FUNCTION fn_be1_operator_audit_retention_only() RETURNS trigger
    LANGUAGE plpgsql
AS
$$
BEGIN
    IF TG_OP = 'DELETE'
        AND (SELECT pg_get_userbyid(relowner) = current_user FROM pg_class WHERE oid = TG_RELID)
        AND OLD.occurred_at <= now() - interval '1 year' THEN
        RETURN OLD;
    END IF;
    RAISE EXCEPTION 'append_only_violation: % rows cannot be updated or deleted', TG_TABLE_NAME
        USING ERRCODE = 'integrity_constraint_violation';
END;
$$;

DROP TRIGGER tg_user_consent_events_append_only ON user_consent_events;
CREATE TRIGGER tg_user_consent_events_append_only
    BEFORE UPDATE OR DELETE ON user_consent_events
    FOR EACH ROW EXECUTE FUNCTION fn_be1_consent_events_retention_only();

DROP TRIGGER tg_operator_audit_logs_append_only ON operator_audit_logs;
CREATE TRIGGER tg_operator_audit_logs_append_only
    BEFORE UPDATE OR DELETE ON operator_audit_logs
    FOR EACH ROW EXECUTE FUNCTION fn_be1_operator_audit_retention_only();

-- 1년이 지난 운영 처리 기록을 오래된 것부터 찾는다
CREATE INDEX ix_op_audit_occurred ON operator_audit_logs (occurred_at);

-- 보유 기간이 지난 행을 오래된 것부터 표마다 최대 p_limit개 지우고 지운 수를 돌려준다. 기간은 여기에 고정한다(앱이 넘기지 못함)
CREATE FUNCTION fn_be1_purge_expired_retention(p_limit integer)
    RETURNS TABLE (consent_events integer, audit_logs integer)
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp
AS
$$
BEGIN
    IF p_limit IS NULL OR p_limit < 1 THEN
        RAISE EXCEPTION 'retention_purge_limit_invalid: %', p_limit USING ERRCODE = 'invalid_parameter_value';
    END IF;
    DELETE FROM user_consent_events
    WHERE id IN (SELECT e.id FROM user_consent_events e JOIN users u ON u.id = e.user_id
                 WHERE u.withdrawn_at <= now() - interval '1 year'
                 ORDER BY u.withdrawn_at, e.id
                 LIMIT p_limit);
    GET DIAGNOSTICS consent_events = ROW_COUNT;
    DELETE FROM operator_audit_logs
    WHERE id IN (SELECT a.id FROM operator_audit_logs a
                 WHERE a.occurred_at <= now() - interval '1 year'
                 ORDER BY a.occurred_at, a.id
                 LIMIT p_limit);
    GET DIAGNOSTICS audit_logs = ROW_COUNT;
    RETURN NEXT;
END;
$$;

REVOKE ALL ON FUNCTION fn_be1_purge_expired_retention(integer) FROM PUBLIC;

-- 앱 역할이 이미 있는 환경이면 지금 실행 권한을 준다(없으면 운영 grants가 준다)
DO
$$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'sai42_app') AND current_user <> 'sai42_app' THEN
        GRANT EXECUTE ON FUNCTION fn_be1_purge_expired_retention(integer) TO sai42_app;
    END IF;
END
$$;

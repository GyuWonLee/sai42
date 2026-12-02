-- 159 원장 내부 잠금 도우미(fn_be2_lock_structuring_run)를 앱 역할에서 명시적으로 회수한다 (BE3 은찬님 제보, 2026-11-12)
--
-- 문제: V202611110910_02는 이 함수에 REVOKE ALL ... FROM PUBLIC만 했다. DB에 함수 기본 권한
--       (ALTER DEFAULT PRIVILEGES ... GRANT EXECUTE ON FUNCTIONS TO sai42_app)이 있으면 함수를 만들 때 sai42_app에 직접 들어간
--       실행 권한은 PUBLIC 회수로 사라지지 않고, 배포 뒤 권한 스크립트(after-migration-grants.sql) 검사에서 멈춘다
--       (보안 구멍이 아니라 배포 실패로 드러남). 재시도 승인 함수는 V202611111600_02가 sai42_app에서도 회수해 같은 조건에서 통과한다.
-- 조치: 재시도 승인 함수와 같은 방식으로
--       1) 앱 역할 권한 정리 함수가 잠금 도우미 실행 권한도 회수한다(설정기를 다시 돌려도 유지)
--       2) 앱 역할이 이미 있으면 지금 바로 회수한다(없으면 건너뜀)
-- 표·다른 함수 권한은 V202611111600_02와 같다.

CREATE OR REPLACE FUNCTION fn_be2_restrict_structuring_call_privileges(p_role name) RETURNS void
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
BEGIN
    IF p_role = pg_get_userbyid((SELECT relowner FROM pg_class WHERE oid = 'notice_structuring_call'::regclass)) THEN
        RAISE EXCEPTION '소유 역할에는 적용하지 않습니다: %', p_role;
    END IF;
    EXECUTE format('REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON notice_structuring_call FROM %I', p_role);
    EXECUTE format('GRANT SELECT ON notice_structuring_call TO %I', p_role);
    EXECUTE format('REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON notice_structuring_retry_approval FROM %I', p_role);
    EXECUTE format('GRANT SELECT ON notice_structuring_retry_approval TO %I', p_role);
    -- 승인 함수는 앱 역할에 주지 않는다(호출자와 운영자의 관계를 DB가 확인할 수 없다)
    EXECUTE format('REVOKE ALL ON FUNCTION fn_be2_approve_structuring_retry(uuid, uuid, text) FROM %I', p_role);
    -- 원장 함수 내부 잠금 도우미: 앱이 직접 부르지 않는다. 기본 권한(default ACL)으로 직접 들어간 실행 권한도 회수한다
    EXECUTE format('REVOKE ALL ON FUNCTION fn_be2_lock_structuring_run(uuid, uuid) FROM %I', p_role);
    EXECUTE format('GRANT EXECUTE ON FUNCTION fn_be2_prepare_structuring_call(uuid, uuid, text, text, text, text, bytea, text, '
                   'integer, integer), fn_be2_mark_structuring_call_sending(uuid, uuid), '
                   'fn_be2_close_structuring_call_not_sent(uuid, uuid, text), '
                   'fn_be2_record_structuring_call_result(uuid, uuid, text, integer, bytea, bigint, boolean, text, text, '
                   'boolean, text, text, integer, integer), fn_be2_reclaim_structuring_attempt(uuid), '
                   'fn_be2_purge_structuring_call_bodies(timestamptz) TO %I', p_role);
END $$;


DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'sai42_app') THEN
        REVOKE ALL ON FUNCTION fn_be2_lock_structuring_run(uuid, uuid) FROM sai42_app;
    END IF;
END $$;

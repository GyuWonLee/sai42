-- 구조화 재시도 승인 함수(fn_be2_approve_structuring_retry)를 앱 역할에서 뺀다 (BE3 은찬님 !390 리뷰 P1, 2026-11-11)
--
-- 문제: 승인 함수는 넘겨받은 운영자 UUID가 활성 OPERATOR인지만 확인하고, 호출자가 그 운영자인지는 확인하지 못한다.
--       공용 앱 역할(sai42_app)이 실행할 수 있으면 운영자 id만 알면 승인 행을 만들 수 있고, 실행기는 미소비 승인을 보면
--       유료 시도를 시작한다.
-- 조치: 앱 역할 권한 정리 함수가 승인 함수 EXECUTE를 더는 주지 않고 회수한다. 승인은 소유자(DB 관리) 계정으로만 실행한다.
--       검증된 운영자 승인 경로(인증된 운영자 API·전용 역할)가 정해지면 그 역할에만 다시 준다.
-- 표·다른 함수 권한은 V202611110910_02와 같다.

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
    EXECUTE format('GRANT EXECUTE ON FUNCTION fn_be2_prepare_structuring_call(uuid, uuid, text, text, text, text, bytea, text, '
                   'integer, integer), fn_be2_mark_structuring_call_sending(uuid, uuid), '
                   'fn_be2_close_structuring_call_not_sent(uuid, uuid, text), '
                   'fn_be2_record_structuring_call_result(uuid, uuid, text, integer, bytea, bigint, boolean, text, text, '
                   'boolean, text, text, integer, integer), fn_be2_reclaim_structuring_attempt(uuid), '
                   'fn_be2_purge_structuring_call_bodies(timestamptz) TO %I', p_role);
END $$;

-- 이미 권한 정리 함수가 적용된 환경: 앱 역할이 있으면 승인 함수 권한을 회수한다(없으면 건너뜀)
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'sai42_app') THEN
        REVOKE ALL ON FUNCTION fn_be2_approve_structuring_retry(uuid, uuid, text) FROM sai42_app;
    END IF;
END $$;

COMMENT ON FUNCTION fn_be2_approve_structuring_retry(uuid, uuid, text) IS
    '구조화 재시도 승인. 소유자(DB 관리) 계정 전용 — 앱 역할에는 실행 권한을 주지 않는다(2026-11-11).';

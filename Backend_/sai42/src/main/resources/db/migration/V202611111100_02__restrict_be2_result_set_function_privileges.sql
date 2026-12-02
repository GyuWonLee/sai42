-- BE2 — 결과 세트(R) 쓰기 함수의 PUBLIC 실행 권한 회수(AI 건우님 11-11 !368 재확인 지적)
--
-- fn_be2_store_entity_evidence·fn_be2_seal_result_set(3인자)는 이미 PUBLIC에서 회수했지만 아래 5개는 기본 PUBLIC 실행 권한이
-- 남아 있어, 기록용 역할 등 다른 역할도 SECURITY DEFINER로 R을 열고 쓸 수 있었다. 이 함수들은 NoticeResultSetStore만 부르고
-- 실행 역할은 앱 역할(sai42_app) 하나다. PUBLIC에서 회수하고 앱 역할에만 준다.
-- 운영 서버 고정 권한 스크립트도 같은 내용으로 교정한다(건우님). 앱 역할이 없는 환경(시험 등)에서는 회수만 한다.

REVOKE ALL ON FUNCTION fn_be2_open_result_set(uuid, uuid, jsonb, jsonb) FROM PUBLIC;
REVOKE ALL ON FUNCTION fn_be2_store_result_set_items(uuid, jsonb, jsonb, jsonb) FROM PUBLIC;
REVOKE ALL ON FUNCTION fn_be2_store_result_set_rows(uuid, text, jsonb) FROM PUBLIC;
REVOKE ALL ON FUNCTION fn_be2_seal_result_set(uuid, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION fn_be2_discard_result_set(uuid, text) FROM PUBLIC;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'sai42_app') AND current_user <> 'sai42_app' THEN
        GRANT EXECUTE ON FUNCTION fn_be2_open_result_set(uuid, uuid, jsonb, jsonb),
            fn_be2_store_result_set_items(uuid, jsonb, jsonb, jsonb), fn_be2_store_result_set_rows(uuid, text, jsonb),
            fn_be2_seal_result_set(uuid, text), fn_be2_discard_result_set(uuid, text) TO sai42_app;
    END IF;
END $$;

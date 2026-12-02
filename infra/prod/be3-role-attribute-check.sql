-- BE3 개방 2단계 검사: 원장 역할 3개의 속성·접속 조건(인프라 회신 반영)
-- 언제: 역할 생성·연결 변수 주입(2-1~2-4) 뒤, 설정기 실행(3단계) 전. 권한(표·함수)은 보지 않는다 — 그것은 3단계 뒤
--       be3_role_checks.sql app_stage=2가 본다.
-- 실행: DB 관리 계정(소유자) 세션. 읽기만 하고 아무것도 바꾸지 않는다.
--   psql -v worker=sai42_be3_llm_worker -v recovery=sai42_be3_llm_recovery -v cost=sai42_be3_llm_cost_approval \
--        -f be3_role_attribute_checks.sql
-- 판정: 결과 0행이면 통과. 나오는 행이 어긋난 조건이다.
-- 조건은 설정기(sp_configure_be3_llm_runtime_roles 등)가 실행 때 검사하는 것과 같다. 여기서 먼저 걸러 3단계 실패를 줄인다.
-- 접속 확인(실제 비밀번호로 로그인)은 SQL로 할 수 없으므로, 각 역할의 연결 변수로 앱 기동 또는 psql 접속을 따로 한 번 확인한다.

WITH params AS (
    SELECT 'sai42_be3_llm_worker'::name AS worker, 'sai42_be3_llm_recovery'::name AS recovery, 'sai42_be3_llm_cost_approval'::name AS cost
), owner AS (
    SELECT pg_get_userbyid(relowner) AS name FROM pg_class WHERE oid = 'public.company_opportunity_analyses'::regclass
), roles(who, role_name) AS (
    SELECT 'worker', worker FROM params
    UNION ALL SELECT 'recovery', recovery FROM params
    UNION ALL SELECT 'cost', cost FROM params
), facts AS (
    SELECT r.who, r.role_name, p.rolname IS NOT NULL AS exists_role, p.rolcanlogin, p.rolsuper, p.rolcreaterole, p.rolcreatedb,
           p.rolbypassrls,
           CASE WHEN p.rolname IS NULL THEN NULL ELSE has_schema_privilege(r.role_name, 'public', 'CREATE') END AS schema_create,
           CASE WHEN p.rolname IS NULL THEN NULL ELSE pg_has_role(r.role_name, (SELECT name FROM owner), 'MEMBER') END AS owner_member,
           CASE WHEN p.rolname IS NULL THEN NULL ELSE has_database_privilege(r.role_name, current_database(), 'CONNECT') END AS can_connect
    FROM roles r LEFT JOIN pg_roles p ON p.rolname = r.role_name
), expected(check_name, want) AS (
    VALUES ('역할 있음', true), ('LOGIN 가능', true), ('DB 접속 권한', true), ('슈퍼유저 아님', true), ('역할 생성 불가', true),
           ('DB 생성 불가', true), ('RLS 우회 불가', true), ('public 스키마 CREATE 불가', true), ('소유자 역할 구성원 아님', true)
), checked AS (
    SELECT f.who, f.role_name, e.check_name, e.want,
           CASE e.check_name
             WHEN '역할 있음' THEN f.exists_role
             WHEN 'LOGIN 가능' THEN f.rolcanlogin
             WHEN 'DB 접속 권한' THEN f.can_connect
             WHEN '슈퍼유저 아님' THEN NOT f.rolsuper
             WHEN '역할 생성 불가' THEN NOT f.rolcreaterole
             WHEN 'DB 생성 불가' THEN NOT f.rolcreatedb
             WHEN 'RLS 우회 불가' THEN NOT f.rolbypassrls
             WHEN 'public 스키마 CREATE 불가' THEN NOT f.schema_create
             WHEN '소유자 역할 구성원 아님' THEN NOT f.owner_member
           END AS actual
    FROM facts f CROSS JOIN expected e
    WHERE f.exists_role OR e.check_name = '역할 있음'
)
SELECT who AS 역할, role_name AS 실제_역할, check_name AS 조건,
       CASE WHEN actual IS NULL THEN '알 수 없음' WHEN actual THEN '맞음' ELSE '어긋남' END AS 결과
FROM checked
WHERE actual IS DISTINCT FROM want
ORDER BY 1, 3;

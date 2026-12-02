-- 003 opportunity_revision.input_components_json 추가(통합 ERD 최종 v4 2026-11-04 개정 "input_components_json 계약")
--
-- - 값: {schema, components}. components는 네 구성 요소(BE2 키: list_item·basis_amount·license_limit·participation_region)를
--   모두 가진 객체, 각 요소는 {status, content_sha256}.
-- - status: COLLECTED / EMPTY / NOT_COLLECTED / FAILED. COLLECTED만 content_sha256이 64자 16진 문자열이고 나머지는 JSON null.
-- - schema는 JSON 문자열이고 003 schema_version과 같아야 한다(NULL로 통과하지 않게 IS TRUE).
-- - 추가 키 허용/거절은 ERD가 정하지 않았으므로 제한하지 않는다(필수 키·타입·상태·상태별 해시/null만 검사).
-- - input_hash 재계산·일치 검증은 BE2 Java(NoticeInputComponents·NoticeCanonicalJson)가 한다. jsonb::text는 정규 JSON과 달라
--   DB가 해시를 재계산하지 않는다.
-- - FINALIZED 후 UPDATE 거절은 다른 003 입력 컬럼과 같이 서비스 규칙(service-rules BE2 9절)으로 둔다(DB 트리거 없음, 합의 3번).
-- - 기존 행: 기본값·백필을 두지 않는다(ERD: 빈 객체·가짜 해시·임의 COLLECTED 백필 금지). 003 행이 있으면 NOT NULL 추가가
--   실패하므로 배포 전 대상 DB의 003 행 수를 확인해야 한다(backend에는 003을 쓰는 운영 경로가 없었다).

CREATE FUNCTION fn_check_notice_input_component(component jsonb) RETURNS boolean
    LANGUAGE sql
    IMMUTABLE
    STRICT
AS
$$
SELECT CASE
           WHEN jsonb_typeof(component) <> 'object' THEN false
           WHEN NOT (component ? 'status' AND component ? 'content_sha256') THEN false
           WHEN jsonb_typeof(component -> 'status') <> 'string' THEN false
           WHEN component ->> 'status' = 'COLLECTED'
               THEN jsonb_typeof(component -> 'content_sha256') = 'string'
                        AND (component ->> 'content_sha256') ~ '^[0-9a-f]{64}$'
           WHEN component ->> 'status' IN ('EMPTY', 'NOT_COLLECTED', 'FAILED')
               THEN jsonb_typeof(component -> 'content_sha256') = 'null'
           ELSE false
           END
$$;

CREATE FUNCTION fn_check_notice_input_components_json(doc jsonb) RETURNS boolean
    LANGUAGE sql
    IMMUTABLE
    STRICT
AS
$$
SELECT CASE
           WHEN jsonb_typeof(doc) <> 'object' THEN false
           WHEN jsonb_typeof(doc -> 'schema') IS DISTINCT FROM 'string' THEN false
           WHEN btrim(doc ->> 'schema') = '' THEN false
           WHEN jsonb_typeof(doc -> 'components') IS DISTINCT FROM 'object' THEN false
           ELSE COALESCE(
                   fn_check_notice_input_component(doc -> 'components' -> 'list_item')
                   AND fn_check_notice_input_component(doc -> 'components' -> 'basis_amount')
                   AND fn_check_notice_input_component(doc -> 'components' -> 'license_limit')
                   AND fn_check_notice_input_component(doc -> 'components' -> 'participation_region'),
                   false)
           END
$$;

ALTER TABLE opportunity_revision
    ADD COLUMN input_components_json jsonb NOT NULL;

ALTER TABLE opportunity_revision
    ADD CONSTRAINT ck_opp_rev_input_components_object CHECK (jsonb_typeof(input_components_json) = 'object'),
    ADD CONSTRAINT ck_opp_rev_input_components_structure
        CHECK (fn_check_notice_input_components_json(input_components_json) IS TRUE),
    ADD CONSTRAINT ck_opp_rev_input_components_schema
        CHECK ((input_components_json ->> 'schema' = schema_version) IS TRUE);

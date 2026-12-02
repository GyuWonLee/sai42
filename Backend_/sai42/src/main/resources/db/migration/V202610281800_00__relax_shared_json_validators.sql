-- 공통 JSON 검증 함수를 계약 v3 원문(ERD 2026-10-28 7547행~)에 맞게 완화한다(BE3 리뷰 반영).
-- V202610271650_00은 이미 브랜치로 배포돼 로컬 DB에 적용됐을 수 있어 수정하지 않고 함수를 교체한다.
-- 제약 완화라 기존 행을 다시 검사하지 않아도 된다.
--   1. JSON Pointer: 빈 경로 구간 허용(RFC 6901의 빈 이름 키, 예: "/", "/a//b"). 빈 문자열 경로는 계속 거절.
--   2. source_system·operation_name: "존재하면 문자열"만 검사(공백 검사 제거).
--   3. raw_values error_code: "비어 있지 않은 문자열"은 빈 문자열만 거절(공백만 있는 값은 허용).

CREATE OR REPLACE FUNCTION fn_check_source_ref_json(doc jsonb) RETURNS boolean
    LANGUAGE plpgsql
    IMMUTABLE
    STRICT
    PARALLEL SAFE
AS
$$
DECLARE
    json_pointer CONSTANT text := '^(/([^/~]|~[01])*)+$';
    uuid_text    CONSTANT text := '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$';
BEGIN
    IF jsonb_typeof(doc) <> 'object' THEN
        RETURN false;
    END IF;
    IF jsonb_typeof(doc -> 'schema_version') IS DISTINCT FROM 'number' OR doc ->> 'schema_version' <> '1' THEN
        RETURN false;
    END IF;
    IF jsonb_typeof(doc -> 'api_call_id') IS DISTINCT FROM 'string' OR (doc ->> 'api_call_id') !~ uuid_text THEN
        RETURN false;
    END IF;
    IF jsonb_typeof(doc -> 'record_locator') IS DISTINCT FROM 'string'
        OR (doc ->> 'record_locator') !~ json_pointer THEN
        RETURN false;
    END IF;
    IF jsonb_typeof(doc -> 'source_field_path') IS DISTINCT FROM 'string'
        OR (doc ->> 'source_field_path') !~ json_pointer THEN
        RETURN false;
    END IF;
    IF doc ? 'source_system' AND jsonb_typeof(doc -> 'source_system') <> 'string' THEN
        RETURN false;
    END IF;
    IF doc ? 'operation_name' AND jsonb_typeof(doc -> 'operation_name') <> 'string' THEN
        RETURN false;
    END IF;
    -- 숫자 변환은 정수 형식을 확인한 뒤에만 한다(SQL의 OR는 평가 순서를 보장하지 않는다).
    IF doc ? 'page_no' THEN
        IF jsonb_typeof(doc -> 'page_no') <> 'number' OR (doc ->> 'page_no') !~ '^[0-9]+$' THEN
            RETURN false;
        END IF;
        IF (doc ->> 'page_no')::numeric < 1 THEN
            RETURN false;
        END IF;
    END IF;
    IF doc ? 'item_index'
        AND (jsonb_typeof(doc -> 'item_index') <> 'number' OR (doc ->> 'item_index') !~ '^[0-9]+$') THEN
        RETURN false;
    END IF;
    RETURN true;
END;
$$;


CREATE OR REPLACE FUNCTION fn_check_raw_values_json(doc jsonb) RETURNS boolean
    LANGUAGE plpgsql
    IMMUTABLE
    STRICT
    PARALLEL SAFE
AS
$$
DECLARE
    status text;
BEGIN
    IF jsonb_typeof(doc) <> 'object' THEN
        RETURN false;
    END IF;
    IF jsonb_typeof(doc -> 'schema_version') IS DISTINCT FROM 'number' OR doc ->> 'schema_version' <> '1' THEN
        RETURN false;
    END IF;
    IF jsonb_typeof(doc -> 'parse_status') IS DISTINCT FROM 'string' THEN
        RETURN false;
    END IF;
    status := doc ->> 'parse_status';
    IF status NOT IN ('SUCCEEDED', 'FAILED', 'NOT_COLLECTED', 'NOT_APPLICABLE') THEN
        RETURN false;
    END IF;
    IF jsonb_typeof(doc -> 'values') IS DISTINCT FROM 'object' THEN
        RETURN false;
    END IF;
    IF status IN ('NOT_COLLECTED', 'NOT_APPLICABLE') AND doc -> 'values' <> '{}'::jsonb THEN
        RETURN false;
    END IF;
    IF status = 'FAILED'
        AND (jsonb_typeof(doc -> 'error_code') IS DISTINCT FROM 'string' OR doc ->> 'error_code' = '') THEN
        RETURN false;
    END IF;
    IF doc ? 'error_code' AND jsonb_typeof(doc -> 'error_code') <> 'string' THEN
        RETURN false;
    END IF;
    IF doc ? 'error_message' AND jsonb_typeof(doc -> 'error_message') <> 'string' THEN
        RETURN false;
    END IF;
    IF doc ? 'source_format' AND jsonb_typeof(doc -> 'source_format') <> 'string' THEN
        RETURN false;
    END IF;
    -- 중첩 객체·배열 안의 객체 키까지 모두 검사한다.
    IF EXISTS (SELECT 1
               FROM jsonb_path_query(doc -> 'values', 'lax $.** ? (@.type() == "object").keyvalue().key') AS k(key)
               WHERE regexp_replace(lower(k.key #>> '{}'), '[_-]', '', 'g')
                         IN ('servicekey', 'apikey', 'crtfckey', 'accesskey', 'apprvkey', 'authorization',
                             'secretkey', 'token')) THEN
        RETURN false;
    END IF;
    RETURN true;
END;
$$;

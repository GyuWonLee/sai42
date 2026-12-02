-- 공통 JSON 구조 검증 함수 (BE1·BE2·BE3 계약 v3, 2026-10-27 확정)
-- CHECK에서 호출하는 순수 구조 검사다. 테이블을 조회하지 않으므로 IMMUTABLE STRICT로 둔다.
-- - 잘못된 비NULL 입력은 false를 반환한다. SQL NULL은 STRICT라 NULL이므로 호출 CHECK는 `fn(col) IS TRUE`로 쓴다.
-- - api_call_id가 실제로 있는지는 저장 시 트리거·서비스에서 따로 확인한다(구조 검사와 분리).
-- - 필수 키·타입만 검사하고 추가 키는 허용한다.


-- 공고·기업 관측값의 출처 위치. API 관측 전용(사용자 입력·기업 문서 출처는 별도 계약).
--   필수: schema_version(정수 1), api_call_id(UUID 문자열),
--         record_locator(원문 기준 JSON Pointer 절대 위치, 예: /response/body/items/0),
--         source_field_path(레코드 기준 JSON Pointer 상대 위치, 예: /ntceInsttNm)
--   선택: source_system·operation_name(비어 있지 않은 문자열), page_no(1 이상 정수), item_index(0 이상 정수)
--   JSON Pointer(RFC 6901): '/'로 시작하는 비어 있지 않은 구간들, 이스케이프는 ~0·~1만 허용.
--   XML 원천(KIPRIS·NTIS)은 요소 이름을 경로로 쓰고 반복 요소는 1건이어도 /0부터, 속성은 /@이름, 네임스페이스 접두사 제외.
CREATE FUNCTION fn_check_source_ref_json(doc jsonb) RETURNS boolean
    LANGUAGE plpgsql
    IMMUTABLE
    STRICT
    PARALLEL SAFE
AS
$$
DECLARE
    json_pointer CONSTANT text := '^(/([^/~]|~[01])+)+$';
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
    IF doc ? 'source_system'
        AND (jsonb_typeof(doc -> 'source_system') <> 'string' OR btrim(doc ->> 'source_system') = '') THEN
        RETURN false;
    END IF;
    IF doc ? 'operation_name'
        AND (jsonb_typeof(doc -> 'operation_name') <> 'string' OR btrim(doc ->> 'operation_name') = '') THEN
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


-- 정규화 전 원천 값과 해석 결과.
--   필수: schema_version(정수 1), parse_status(SUCCEEDED·FAILED·NOT_COLLECTED·NOT_APPLICABLE = d_parse_status),
--         values(객체: 원천 필드명 → 받은 값 그대로. 빈 문자열·JSON null도 원문대로 보존)
--   FAILED면 error_code(비어 있지 않은 문자열, 값 목록 제한 없음) 필수. error_message·source_format은 선택 문자열.
--   NOT_COLLECTED·NOT_APPLICABLE이면 values는 빈 객체.
--   values 안 모든 깊이의 키를 소문자로 바꾸고 '_'·'-'를 지워 비교해, 인증키 이름이 있으면 false.
CREATE FUNCTION fn_check_raw_values_json(doc jsonb) RETURNS boolean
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
        AND (jsonb_typeof(doc -> 'error_code') IS DISTINCT FROM 'string' OR btrim(doc ->> 'error_code') = '') THEN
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

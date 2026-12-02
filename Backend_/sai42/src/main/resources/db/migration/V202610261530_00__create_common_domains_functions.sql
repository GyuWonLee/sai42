-- 공통 DOMAIN·함수 (ERD v4 2.4, 합의 2번: 공통 DOMAIN·공통 함수는 BE1이 첫 마이그레이션으로 만든다)
-- 다른 파트 전용 DOMAIN은 각 담당 마이그레이션에서 만든다.

-- updated_at 갱신 트리거 함수. ERD의 tg_touch_updated_at 트리거가 이 함수를 쓴다.
CREATE FUNCTION fn_touch_updated_at() RETURNS trigger
    LANGUAGE plpgsql
AS
$$
BEGIN
    NEW.updated_at := CURRENT_TIMESTAMP;
    RETURN NEW;
END;
$$;

-- 041 api_call
CREATE DOMAIN d_call_status AS text
    CHECK (VALUE IN ('IN_PROGRESS', 'SUCCESS_WITH_DATA', 'SUCCESS_EMPTY', 'PROVIDER_ERROR', 'HTTP_ERROR',
                     'PARSING_ERROR', 'TRANSPORT_ERROR'));

CREATE DOMAIN d_response_availability AS text
    CHECK (VALUE IN ('AVAILABLE', 'NOT_STORED', 'DELETED'));

-- BE2 DOMAIN·순수 검증 함수(ERD v4 6.1 1단계)
--
-- 기준: 통합 ERD 최종 v4(2026-10-27 반영본) 2.4.1, 002 record_status 계약, 4장 "품질 상태 JSON 구조 검증 계약".
-- 공유 DOMAIN 7개(d_revision_status 등)는 BE1 공통 마이그레이션 담당이라 여기서 만들지 않는다.

-- 2.4.1 — 002 record_status. 공고 레코드의 업무 유효 상태이며 마감(OPEN/CLOSED)·API UNKNOWN과 별개다.
CREATE DOMAIN d_opportunity_record_status AS text
    CHECK (VALUE IN ('ACTIVE', 'CANCELLED'));

-- 003 quality_state_json, 015 previous/next_quality_json의 구조 검증. 테이블을 조회하지 않는다.
-- - JSON 객체에 네 키가 모두 문자열로 있어야 한다. 단계 상태 3개는 d_stage_status 값, review_status는 d_review_status 값.
-- - JSON null·객체 이외·키 누락·문자열 이외·허용값 위반은 false. SQL NULL 입력은 STRICT라 NULL을 반환하므로
--   호출하는 CHECK는 결과를 IS TRUE로 검사한다.
-- - 추가 키는 ERD가 별도 확정 전 제한하지 않는다고 정했으므로 허용한다.
-- - 허용값은 ERD 2.4.1 사전을 그대로 옮겼다. d_stage_status·d_review_status는 BE1 공통 SQL에서 제공한다. 이 순수 함수는 허용값을 직접 검사하며 DOMAIN 캐스팅 오류를 발생시키지 않는다.
--   사전이 바뀌면 이 함수도 새 마이그레이션으로 교체한다.
CREATE FUNCTION fn_check_quality_state_json(doc jsonb) RETURNS boolean
    LANGUAGE sql
    IMMUTABLE
    STRICT
AS
$$
SELECT CASE
           WHEN jsonb_typeof(doc) <> 'object' THEN false
           ELSE COALESCE(
                   jsonb_typeof(doc -> 'collection_status') = 'string'
                   AND doc ->> 'collection_status' IN
                       ('NOT_STARTED', 'RUNNING', 'SUCCEEDED', 'PARTIAL', 'FAILED', 'NOT_APPLICABLE')
                   AND jsonb_typeof(doc -> 'extraction_status') = 'string'
                   AND doc ->> 'extraction_status' IN
                       ('NOT_STARTED', 'RUNNING', 'SUCCEEDED', 'PARTIAL', 'FAILED', 'NOT_APPLICABLE')
                   AND jsonb_typeof(doc -> 'normalization_status') = 'string'
                   AND doc ->> 'normalization_status' IN
                       ('NOT_STARTED', 'RUNNING', 'SUCCEEDED', 'PARTIAL', 'FAILED', 'NOT_APPLICABLE')
                   AND jsonb_typeof(doc -> 'review_status') = 'string'
                   AND doc ->> 'review_status' IN ('UNREVIEWED', 'IN_REVIEW', 'APPROVED', 'REJECTED', 'REVOKED'),
                   false)
           END
$$;

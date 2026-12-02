-- 015 processing_run 전용 DOMAIN (ERD v4 2.4.1 "팀 확정 사전", BE3 1차 범위 수용 2026-11-03)
--
-- - run_type: 1차 범위는 문서 처리(DOCUMENT_PIPELINE)뿐이다. 공고 수준 처리 종류는 아직 등록되지 않았으므로 값을 추정하지 않고,
--   등록되면 새 마이그레이션에서 DOMAIN 제약을 교체(DROP CONSTRAINT + ADD CONSTRAINT)해 추가한다. 이 파일은 수정하지 않는다.
-- - run_status: QUEUED·PROCESSING·SUCCEEDED·FAILED·CANCELLED 5값(BE3 동의, AI JobStatus·BE1 077과 동일).
-- - d_run_event_type(PROCESSING·QUALITY_TRANSITION)·d_actor_type(USER·SYSTEM)은 이미 있다(V202610281911_02, V202610281900_02).
CREATE DOMAIN d_processing_run_run_type AS text
    CHECK (VALUE IN ('DOCUMENT_PIPELINE'));

CREATE DOMAIN d_processing_run_run_status AS text
    CHECK (VALUE IN ('QUEUED', 'PROCESSING', 'SUCCEEDED', 'FAILED', 'CANCELLED'));

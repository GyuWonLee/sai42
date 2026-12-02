-- 022 pre_spec_documents.extraction_status 전용 DOMAIN 분리(BE3 최종 회신, 2026-10-30)
--
-- V202610291909_02는 022 상태 3개에 006 DOMAIN을 재사용했다. BE3 최종 회신으로 extraction_status만 022 전용 사전으로 나눈다.
-- download_status·document_status는 006 d_document_* 재사용을 유지한다.
-- - PARTIAL은 두지 않는다. 022는 결과를 행 안 한 칸에만 저장하므로 필수 범위를 채우지 못한 일부 추출 결과는 채택하지 않는다.
-- - 전 범위를 처리해도 유효한 텍스트가 없으면 FAILED, 형식 미지원은 UNSUPPORTED_FORMAT으로 사유를 나눈다.
--   003 quality_state_json 단계 상태나 NOT_APPLICABLE로 자동 치환하지 않는다.
-- - 006 d_document_extraction_status(PARTIAL 포함)는 바꾸지 않는다.
-- - 테이블 파일(V202610291909_02)과 분리해 이 파일에서 컬럼 타입을 바꾼다(작성 당시 공유 DB 적용 여부 확인 전).
--   사전 밖 값(PARTIAL)이 남아 있으면 타입 변경이 실패하므로 값이 조용히 바뀌지 않는다.

CREATE DOMAIN d_pre_spec_documents_extraction_status AS text
    CHECK (VALUE IN ('NOT_STARTED', 'RUNNING', 'SUCCEEDED', 'FAILED', 'UNSUPPORTED_FORMAT'));

ALTER TABLE pre_spec_documents
    ALTER COLUMN extraction_status TYPE d_pre_spec_documents_extraction_status
        USING extraction_status::text::d_pre_spec_documents_extraction_status;

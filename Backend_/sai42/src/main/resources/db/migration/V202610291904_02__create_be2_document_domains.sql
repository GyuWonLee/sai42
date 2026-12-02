-- 006 document용 BE2 DOMAIN(BE2 구현 시작값, 2026-10-28)
--
-- ERD v4 2.4의 해당 사전은 "팀 확정 사전"이다. BE3 회신(2026-10-28)에 따라 006 내부 구조는 BE2가 정하며,
-- 아래 값은 BE2 구현 시작값이고 ERD 반영 전이다(docs/backend/service-rules.md BE2 11절).
-- 값을 추가할 때는 이 파일을 고치지 않고 새 마이그레이션에서 DROP CONSTRAINT → ADD CONSTRAINT로 바꾼다.

-- 006 document_role — 원천 필드 위치로 정하는 문서 종류. 생성 시 정하고 바꾸지 않는다.
--   STANDARD_NOTICE 표준 공고서(나라장터 stdNtceDocUrl), SPECIFICATION_ATTACHMENT 공고 규격서 첨부(ntceSpecDocUrl1~10)
--   파일명으로 내용(제안요청서 등)을 추측해 역할을 나누지 않는다.
CREATE DOMAIN d_document_document_role AS text
    CHECK (VALUE IN ('STANDARD_NOTICE', 'SPECIFICATION_ATTACHMENT'));

-- 006 download_status — 우리 서비스가 원천에서 원본을 받아 왔는가(AI의 서명 URL 다운로드는 015에서 다룬다).
--   PENDING 다운로드 대기, DOWNLOADED 원본 저장 완료, URL_INVALID URL 없음·형식 오류·원천 영구 오류, FAILED 재시도 한도 초과
CREATE DOMAIN d_document_download_status AS text
    CHECK (VALUE IN ('PENDING', 'DOWNLOADED', 'URL_INVALID', 'FAILED'));

-- 006 extraction_status — 현재 채택한 AI 결과의 요약. 최신 시도 상태는 015에서 본다.
--   NOT_STARTED 처리 전, RUNNING 채택 결과 없이 첫 처리 중, SUCCEEDED 요청 영역 전부 채택, PARTIAL 일부 영역만 채택,
--   FAILED 채택 결과 없이 실패, UNSUPPORTED_FORMAT AI 미지원·형식 판정 불가로 실행하지 못함
--   NOT_APPLICABLE은 두지 않는다(133 v1이 분석 통과로 보는 값이라 미추출 문서가 통과되면 안 된다).
--   003 quality_state_json.extraction_status(d_stage_status)와 다른 사전이며 값을 그대로 복사하지 않는다.
CREATE DOMAIN d_document_extraction_status AS text
    CHECK (VALUE IN ('NOT_STARTED', 'RUNNING', 'SUCCEEDED', 'PARTIAL', 'FAILED', 'UNSUPPORTED_FORMAT'));

-- 006 document_status — 서비스에서 쓰는 문서인가. DELETED는 ERD 2.4.4 필수값(006 CHECK가 직접 비교).
CREATE DOMAIN d_document_document_status AS text
    CHECK (VALUE IN ('ACTIVE', 'DELETED'));

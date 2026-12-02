-- 022 pre_spec_documents 추출 상태·본문 일관성 CHECK(ERD 10-30 022 테이블 제약, Jira S15P31A509-172)
--
-- 선행: V202610301000_02(extraction_status 022 전용 DOMAIN, !30). 그 파일 뒤에 실행돼야 하며 버전도 그보다 뒤다.
-- 버전: 2026-11-04 V202610301430_02→V202611041300_02, 2026-11-05 V202611051800_02로 재번호. 운영 Flyway outOfOrder=false라 backend 최대(V202611042000_01, BE1)
--   뒤로 옮겼다. BE3 1차 마이그레이션은 이 파일보다 앞 번호로 재번호해 backend에 먼저 배포한 뒤 병합한다(먼저 병합하면 BE3가 실패).
-- - SUCCEEDED일 때만 채택 본문(extracted_text)이 있다. 다른 상태에서 본문이 있거나 SUCCEEDED인데 본문이 없으면 거절한다.
-- - 비NULL 본문은 빈 문자열·공백 문자만으로 이루어질 수 없다. btrim은 스페이스만 지우므로 쓰지 않고 POSIX 문자 클래스로 검사한다.
-- - 최소 형식 검사다. 추출 범위·정규화·인코딩 유효성은 서비스의 성공 채택 경로가 담당한다(ERD 10-30).
-- - 기존 성공 결과가 있는 재시도는 컬럼 SUCCEEDED·본문을 유지하므로 이 CHECK와 충돌하지 않는다.
-- - NOT VALID로 기존 행 검사를 건너뛰지 않는다. 위반 행이 있으면 이 마이그레이션이 실패해 값이 조용히 남지 않는다.
--   022 테이블은 !30(backend 6f4aec9, 2026-10-30 배포)으로 생겼다. 현재 운영 행 수·위반 여부는 확인하지 않았으므로
--   적용 전에 운영 022의 행 수와 두 CHECK 위반 행 유무를 읽기 전용으로 확인한다.

ALTER TABLE pre_spec_documents
    ADD CONSTRAINT ck_pre_spec_documents_succeeded_text
        CHECK (((extraction_status = 'SUCCEEDED') = (extracted_text IS NOT NULL)) IS TRUE),
    ADD CONSTRAINT ck_pre_spec_documents_extracted_text_not_blank
        CHECK ((extracted_text IS NULL OR extracted_text ~ '[^[:space:]]') IS TRUE);

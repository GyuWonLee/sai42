-- 공유 DOMAIN: 파일 저장 상태(BE1·BE2 합의)
-- BE2 007 stored_objects.storage_status와 BE1 076 company_file_objects.storage_status가 함께 쓴다.
-- 공유 DOMAIN 생성은 BE1 공통 마이그레이션 담당이다. ERD 반영(007·076 DOMAIN 이름 변경)은 ERD 담당에 요청했다.
CREATE DOMAIN d_file_storage_status AS text
    CHECK (VALUE IN ('STORED', 'DELETE_PENDING', 'DELETED', 'DELETE_FAILED'));

-- 076을 BE1 전용 사전에서 공유 사전으로 전환한다. 값이 같고 아직 데이터가 없어 이름만 바뀐다.
-- (ALTER COLUMN TYPE은 기존 행 전체를 새 DOMAIN으로 다시 검증한다)
ALTER TABLE company_file_objects
    ALTER COLUMN storage_status TYPE d_file_storage_status USING storage_status::text::d_file_storage_status;

DROP DOMAIN d_company_file_objects_storage_status;

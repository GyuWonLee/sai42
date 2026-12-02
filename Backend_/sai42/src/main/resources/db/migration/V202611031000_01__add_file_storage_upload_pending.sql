-- 공유 DOMAIN d_file_storage_status에 업로드 예약(UPLOAD_PENDING)을 추가한다(73번 티켓, BE1·BE2 합의 2026-11-03).
-- 파일 행(076 company_file_objects·007 stored_object)을 저장소 업로드 전에 UPLOAD_PENDING으로 먼저 커밋해 저장 키를 예약하고,
-- 업로드가 끝나면 조건부로 STORED로 바꾼다. 오래된 예약은 정리 작업이 DELETE_PENDING으로 선점한 뒤 저장소에서 지우고 DELETED로 둔다.
-- 공용 값 추가는 BE1 마이그레이션 하나로만 한다(BE2는 추가하지 않음). 값을 더하기만 하므로 기존 행·코드는 그대로 유효하다.
ALTER DOMAIN d_file_storage_status DROP CONSTRAINT d_file_storage_status_check;
ALTER DOMAIN d_file_storage_status ADD CONSTRAINT d_file_storage_status_check
    CHECK (VALUE IN ('UPLOAD_PENDING', 'STORED', 'DELETE_PENDING', 'DELETED', 'DELETE_FAILED'));

-- 076 정리 작업용: 오래된 예약과 다시 지울 행을 생성 순으로 고른다
CREATE INDEX ix_company_file_objects_cleanup ON company_file_objects (storage_status, created_at)
    WHERE storage_status IN ('UPLOAD_PENDING', 'DELETE_PENDING', 'DELETE_FAILED');

-- SDK 자동 파싱 연결 후 기업 자료함 HWP5 허용. 소속 증빙의 기존 형식 정책은 유지한다.
ALTER DOMAIN d_company_file_objects_file_format
    DROP CONSTRAINT d_company_file_objects_file_format_check;
ALTER DOMAIN d_company_file_objects_file_format
    ADD CONSTRAINT d_company_file_objects_file_format_check
    CHECK (VALUE IN ('PDF', 'DOCX', 'HWPX', 'HWP', 'PNG', 'JPEG'));

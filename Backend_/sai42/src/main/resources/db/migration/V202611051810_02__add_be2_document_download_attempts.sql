-- 006 document 원천 다운로드 시도 기록(ERD 담당 은찬님 수용 2026-11-04, DB-02 판단표 13장)
--
-- - download_attempt_count: 다운로드 처리 시도 횟수(은찬님 11-04 정정). 성공·원천 실패·호출 전 차단(허용 안 된 호스트 등)을
--   포함하고, 호출 전에 발견한 URL 형식 오류와 저장소 쪽 실패(원천 다운로드 뒤 업로드 실패 등)는 세지 않는다. 원인은
--   last_download_error_code로 구분한다(차단으로 FAILED가 된 것을 원천 삭제·파일 부재로 해석하지 않음).
-- - last_download_attempted_at: 마지막 시도 시각(재시도 대기 간격 계산). 시도가 없으면 NULL, 1회 이상이면 필수(양방향 CHECK).
-- - last_download_error_code: 최근 시도의 오류 코드(BE2 다운로드 실패 분류값). 성공하면 NULL로 비운다. 원문 메시지·URL은 넣지 않는다.
-- - 기존 행: 0 / NULL / NULL로 시작하고 백필하지 않는다. 0은 "이 컬럼 도입 이후 시도 기록이 없다"는 뜻이다.
-- - 끝 상태는 기존 d_document_download_status를 그대로 쓴다: FAILED = 재시도 소진, URL_INVALID = 확정된 재시도 불가 오류.
-- - 버전: backend 최대 V202611042000_01(BE1) 뒤, !41 V202611051800_02 뒤. BE3 1차는 이 두 파일보다 앞 번호로 재번호한다. 병합 순서 BE3 1차 → !41 → 이 파일.
-- - 기존 마이그레이션(V202610291905_02)은 수정하지 않는다.
ALTER TABLE document
    ADD COLUMN download_attempt_count integer NOT NULL DEFAULT 0,
    ADD COLUMN last_download_attempted_at timestamptz NULL,
    ADD COLUMN last_download_error_code text NULL;

ALTER TABLE document
    ADD CONSTRAINT ck_document_download_attempt_count CHECK (download_attempt_count >= 0),
    ADD CONSTRAINT ck_document_download_attempted_at
        CHECK (((download_attempt_count = 0) = (last_download_attempted_at IS NULL)) IS TRUE),
    ADD CONSTRAINT ck_document_download_error_code_not_blank
        CHECK (last_download_error_code IS NULL OR btrim(last_download_error_code) <> '');

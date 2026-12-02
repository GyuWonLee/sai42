-- 077 기업 문서 처리 시도에 AI 파싱 결과와 값 후보 추출 결과를 담는다(API 9.1·9.3, AI 기업 추출 계약).
-- 실패 사유는 기존 error_code(DOCUMENT_TYPE_UNSUPPORTED·FILE_FORMAT_UNSUPPORTED·OCR_UNAVAILABLE 등), 결과 확인·재시도 시각은
-- 기존 next_poll_at, 모델·프롬프트 버전은 기존 model_version·prompt_version을 쓴다.
ALTER TABLE company_document_extraction_runs
    -- AI 파싱 결과(parse-api-result 봉투 원문). 화면에 보이지 않는 내부 데이터라 DB에 보관한다
    ADD COLUMN parse_result_id          text  NULL,
    ADD COLUMN parse_result_sha256      text  NULL,
    ADD COLUMN parse_document_status    text  NULL,
    ADD COLUMN parse_result_json        jsonb NULL,
    -- GMS 호출(BE가 직접 호출, 요청 본문 해시와 원응답 보관)
    ADD COLUMN model_request_sha256     text  NULL,
    ADD COLUMN model_response_json      jsonb NULL,
    ADD COLUMN model_attempt_count      integer NOT NULL DEFAULT 0,
    -- 값 후보 추출 결과(AI postprocess). 후보 자체는 078
    ADD COLUMN extraction_status        text  NULL,
    ADD COLUMN extraction_result_sha256 text  NULL,
    -- 뽑은 후보 수. 실패·미수신이면 NULL, 정상 0건이면 0
    ADD COLUMN item_count               integer NULL;

ALTER TABLE company_document_extraction_runs
    ADD CONSTRAINT ck_extraction_runs_parse_document_status CHECK (parse_document_status IS NULL
        OR parse_document_status IN ('PARSED', 'PARTIAL', 'NO_TEXT', 'UNSUPPORTED_FORMAT', 'PARSE_FAILED')),
    -- 파싱 결과 ID·해시·원문은 함께 저장한다
    ADD CONSTRAINT ck_extraction_runs_parse_result CHECK ((parse_result_id IS NULL) = (parse_result_sha256 IS NULL)
        AND (parse_result_id IS NULL) = (parse_result_json IS NULL)),
    ADD CONSTRAINT ck_extraction_runs_extraction_status CHECK (extraction_status IS NULL
        OR extraction_status IN ('COMPLETE', 'PARTIAL', 'FAILED', 'NOT_EXECUTED')),
    ADD CONSTRAINT ck_extraction_runs_model_attempt_count CHECK (model_attempt_count >= 0),
    ADD CONSTRAINT ck_extraction_runs_item_count CHECK (item_count IS NULL OR item_count >= 0),
    -- 성공한 시도는 후보 수(0 포함)가 있어야 한다
    ADD CONSTRAINT ck_extraction_runs_succeeded_count CHECK (run_status <> 'SUCCEEDED' OR item_count IS NOT NULL);

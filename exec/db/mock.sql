-- 사이42 포팅용 DB 덤프 Mock 처리
-- 운영 DB 원본을 임시 DB에 복원한 뒤 실행한다. 운영 DB에서 실행하지 않는다.
-- 구조, 행 관계(PK/FK), 상태값, 시각, 공공데이터는 유지한다.
-- 개인정보, 인증 정보, 사용자 대화·메모, 업로드 파일 정보, 외부 호출 원문은 Mock 값으로 바꾸거나 비운다.
-- 덤프 크기를 줄이려고 공고 첨부 파싱 원문(대용량)은 비운다.

\set ON_ERROR_STOP on
BEGIN;
-- 운영 불변성 가드 트리거는 임시 DB의 Mock 처리에만 끈다(트랜잭션 범위).
SET LOCAL session_replication_role = replica;

-- 1. 대용량 파싱 원문 비우기 ---------------------------------------------------
-- 첨부 파싱 블록 목록(약 400만 행)은 비운다. 다른 테이블이 참조하지 않는다.
TRUNCATE notice_parse_block;
-- 파싱 본문은 행을 남기고 본문만 지운다.
UPDATE notice_document_parse_body
   SET body_text = NULL,
       purged_at = coalesce(purged_at, now()),
       purge_reason = coalesce(purge_reason, 'PORTING_DUMP_EXCLUDED');
-- 근거 문장은 다른 테이블이 참조하는 것만 남긴다.
DO $$
DECLARE r record; cond text := '';
BEGIN
  FOR r IN SELECT c.conrelid::regclass AS tbl, a.attname AS col
             FROM pg_constraint c
             JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = c.conkey[1]
            WHERE c.contype = 'f' AND c.confrelid = 'evidence_span'::regclass
              AND c.conrelid <> 'notice_parse_block'::regclass LOOP
    cond := cond || format(' AND NOT EXISTS (SELECT 1 FROM %s x WHERE x.%I = e.id)', r.tbl, r.col);
  END LOOP;
  EXECUTE 'CREATE TEMP TABLE keep_span AS SELECT e.id FROM evidence_span e WHERE NOT (true' || cond || ')';
END $$;
ALTER TABLE keep_span ADD PRIMARY KEY (id);
DELETE FROM evidence_span e WHERE NOT EXISTS (SELECT 1 FROM keep_span k WHERE k.id = e.id);
-- 구조화·분석 LLM 호출 원문(요청·응답 본문)은 비운다. 기업 비공개 입력이 들어 있다.
UPDATE notice_structuring_call
   SET request_body = NULL, response_body = NULL, body_purged_at = coalesce(body_purged_at, now());
-- 분석 원장은 해시 일치 제약이 있어 본문을 '{}'로 바꾸고 해시를 다시 계산한다(분석 결과 컬럼은 유지).
UPDATE analysis_llm_ledger
   SET request_body = '{}',
       request_body_bytes = convert_to('{}', 'UTF8'),
       request_sha256 = fn_be3_llm_sha(convert_to('{}', 'UTF8'))
 WHERE request_body_bytes IS NOT NULL;
UPDATE analysis_llm_ledger
   SET response_body_bytes = convert_to('{}', 'UTF8'),
       response_capture_sha256 = fn_be3_llm_sha(convert_to('{}', 'UTF8')),
       response_sha256 = CASE WHEN response_sha256 IS NULL THEN NULL ELSE fn_be3_llm_sha(convert_to('{}', 'UTF8')) END
 WHERE response_body_bytes IS NOT NULL;
UPDATE analysis_llm_ledger SET response_envelope = '{}' WHERE response_envelope IS NOT NULL;

-- 2. 계정 ---------------------------------------------------------------------
-- 공통 비밀번호(로컬 확인 전용): Sai42Demo!2026
CREATE EXTENSION IF NOT EXISTS pgcrypto;
WITH n AS (SELECT id, row_number() OVER (ORDER BY created_at, id) AS no FROM users)
UPDATE users u
   SET email_normalized = 'user' || n.no || '@example.test',
       email_domain = 'example.test',
       display_name = 'Mock 사용자' || n.no,
       password_hash = crypt('Sai42Demo!2026', gen_salt('bf', 10))
  FROM n WHERE n.id = u.id;
DROP EXTENSION pgcrypto;
DELETE FROM email_verification_challenges;
DELETE FROM idempotency_keys;
UPDATE user_consent_events SET request_id = 'mock-request' WHERE request_id IS NOT NULL;

-- 3. 기업 구성원·요청 자유 입력 -------------------------------------------------
UPDATE company_members SET end_reason = 'Mock 사유' WHERE end_reason IS NOT NULL;
UPDATE company_member_events SET reason = 'Mock 사유' WHERE reason IS NOT NULL;
UPDATE company_join_requests
   SET request_note = CASE WHEN request_note IS NULL THEN NULL ELSE 'Mock 요청 메모' END,
       rejection_reason = CASE WHEN rejection_reason IS NULL THEN NULL ELSE 'Mock 사유' END,
       close_reason = CASE WHEN close_reason IS NULL THEN NULL ELSE 'Mock 사유' END;
UPDATE company_affiliation_requests
   SET rejection_reason = CASE WHEN rejection_reason IS NULL THEN NULL ELSE 'Mock 사유' END,
       close_reason = CASE WHEN close_reason IS NULL THEN NULL ELSE 'Mock 사유' END,
       submitted_documents_json = '[]'::jsonb;

-- 4. AI 대화 ------------------------------------------------------------------
UPDATE ai_conversations SET title = CASE WHEN title IS NULL THEN NULL ELSE 'Mock 대화' END;
UPDATE ai_messages
   SET body_text = CASE WHEN message_role = 'USER' THEN 'Mock 질문 본문' ELSE 'Mock 답변 본문' END,
       input_snapshot_json = NULL;
UPDATE ai_message_evidence_links SET quote_text = 'Mock 인용' WHERE quote_text IS NOT NULL;
UPDATE ai_chat_executions SET source_snapshot_json = NULL, result_json = NULL;

-- 5. 업로드 서류·파일 ----------------------------------------------------------
WITH n AS (SELECT id, row_number() OVER (ORDER BY created_at, id) AS no FROM company_documents)
UPDATE company_documents d
   SET original_name = 'mock/company-document-' || n.no,
       display_name = CASE WHEN d.display_name IS NULL THEN NULL ELSE 'Mock 서류' || n.no END,
       index_last_error = NULL
  FROM n WHERE n.id = d.id;
UPDATE company_file_objects SET storage_uri = 'mock/company-file/' || id;
UPDATE stored_object SET storage_uri = 'mock/stored-object/' || id;
UPDATE company_document_extracted_values SET raw_text = NULL, location_json = NULL;
UPDATE company_document_extraction_runs SET parse_result_json = CASE WHEN parse_result_json IS NULL THEN NULL ELSE '{}'::jsonb END,
       model_response_json = NULL, error_message = NULL;
UPDATE company_document_value_reviews SET review_reason = 'Mock 사유' WHERE review_reason IS NOT NULL;

-- 6. 메모·보완 응답·알림·감사 로그 ----------------------------------------------
UPDATE company_notice_memos SET body = 'Mock 메모';
UPDATE information_request_responses SET reason_text = 'Mock 사유' WHERE reason_text IS NOT NULL;
UPDATE notification_deliveries SET payload_json = '{}'::jsonb, provider_message_id = NULL, last_error = NULL;
UPDATE operator_audit_logs SET reason = 'Mock 사유' WHERE reason IS NOT NULL;

COMMIT;

-- 이어서 mock-contacts.sql을 실행한다.

-- 7. 공개 원문 안의 연락처 가리기 (mock.sql 뒤에 실행)
-- 공고 원문 근거 문장의 담당자 이메일·휴대전화, 약관 본문의 연락 이메일을 Mock 값으로 바꾼다.
-- 원문 해시가 원문과 일치하던 행은 바뀐 원문 기준으로 해시를 다시 계산한다.
\set ON_ERROR_STOP on
BEGIN;
SET LOCAL session_replication_role = replica;
CREATE TEMP TABLE span_fix AS
  SELECT id, content_hash = encode(sha256(convert_to(quote_text, 'UTF8')), 'hex') AS hash_matched
    FROM evidence_span
   WHERE quote_text ~ '[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+\.[A-Za-z]'
      OR quote_text ~ '01[016789][- .]?[0-9]{3,4}[- .]?[0-9]{4}';
UPDATE evidence_span e
   SET quote_text = regexp_replace(
                      regexp_replace(quote_text, '[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)+', 'contact@example.test', 'g'),
                      '01[016789][- .]?[0-9]{3,4}[- .]?[0-9]{4}', '010-0000-0000', 'g')
  FROM span_fix f WHERE f.id = e.id;
UPDATE evidence_span e SET content_hash = encode(sha256(convert_to(quote_text, 'UTF8')), 'hex')
  FROM span_fix f WHERE f.id = e.id AND f.hash_matched;
WITH m AS (
  SELECT id, regexp_replace(content, '[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)+', 'privacy@example.test', 'g') AS c
    FROM policy_document_versions WHERE content ~ '@[A-Za-z0-9-]+\.[A-Za-z]')
UPDATE policy_document_versions p
   SET content = m.c, content_hash = encode(sha256(convert_to(m.c, 'UTF8')), 'hex')
  FROM m WHERE m.id = p.id;
COMMIT;

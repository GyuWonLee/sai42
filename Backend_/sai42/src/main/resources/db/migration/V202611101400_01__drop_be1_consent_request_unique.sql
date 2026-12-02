-- 145 동의 이력의 request_id는 요청 추적용으로만 쓴다.
--   request_id는 X-Request-Id 헤더 값이다. 클라이언트가 보낸 형식 맞는 값을 그대로 쓰므로, 같은 값으로 동의한 뒤 철회하면
--   (같은 버전) UNIQUE (user_id, policy_document_version_id, request_id)에 걸려 철회가 저장되지 않았다.
--   중복 기록은 사용자 행 잠금 + 같은 상태면 기록하지 않음 + UNIQUE (user_id, event_sequence)로 막고,
--   가입은 요청의 버전 목록에서 중복을 없앤 뒤 새 계정에 한 번만 기록한다. 요청 중복 방지는 Idempotency-Key(142)가 맡는다.
ALTER TABLE user_consent_events DROP CONSTRAINT uq_consent_events_request;

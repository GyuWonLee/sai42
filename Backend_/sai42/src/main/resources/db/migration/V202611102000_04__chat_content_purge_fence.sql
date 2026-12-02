ALTER TABLE ai_conversations ADD COLUMN content_purged_at timestamptz;
ALTER TABLE ai_chat_executions ADD COLUMN send_state text NOT NULL DEFAULT 'LEGACY_UNKNOWN'
 CHECK(send_state IN ('PREPARED','PREPARING','SENT','NOT_SENT','LEGACY_UNKNOWN'));
-- Existing executions cannot be presumed unsent. New Java claims explicitly insert PREPARED.
DO $$
DECLARE constraint_name text;
BEGIN
 SELECT conname INTO STRICT constraint_name FROM pg_constraint
 WHERE conrelid='ai_chat_executions'::regclass AND contype='c'
 AND pg_get_constraintdef(oid) LIKE '%charged_units <= reservation_units%';
 EXECUTE format('ALTER TABLE ai_chat_executions DROP CONSTRAINT %I',constraint_name);
END $$;
ALTER TABLE ai_chat_executions ADD CONSTRAINT ck_chat_actual_nonnegative CHECK(charged_units >= 0);

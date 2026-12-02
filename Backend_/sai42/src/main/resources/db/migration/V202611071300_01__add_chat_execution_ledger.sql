-- Additive execution/budget journal. Existing conversation/message/citation tables remain authoritative.
CREATE TABLE ai_chat_budgets (
    budget_key text NOT NULL,
    budget_day date NOT NULL,
    reserved_units bigint NOT NULL DEFAULT 0 CHECK (reserved_units >= 0),
    PRIMARY KEY (budget_key, budget_day)
);
CREATE TABLE ai_chat_executions (
    id uuid PRIMARY KEY,
    conversation_id uuid NOT NULL REFERENCES ai_conversations(id),
    client_message_id uuid NOT NULL,
    user_message_id uuid NOT NULL REFERENCES ai_messages(id),
    assistant_message_id uuid NOT NULL REFERENCES ai_messages(id),
    request_hash text NOT NULL,
    execution_status text NOT NULL CHECK (execution_status IN ('RESERVED','COMPLETED','FAILED','CANCELLED','UNKNOWN')),
    reservation_units bigint NOT NULL CHECK (reservation_units > 0),
    charged_units bigint NULL CHECK (charged_units >= 0 AND charged_units <= reservation_units),
    budget_day date NOT NULL,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    completed_at timestamptz NULL,
    source_snapshot_json text NULL,
    result_json text NULL,
    UNIQUE(conversation_id, client_message_id)
);
CREATE INDEX ix_chat_execution_inflight ON ai_chat_executions(conversation_id, execution_status);
-- FK lookup indexes (BE1 convention: one per FK; conversation_id is covered by ix_chat_execution_inflight).
CREATE INDEX ix_chat_execution_user_message ON ai_chat_executions(user_message_id);
CREATE INDEX ix_chat_execution_assistant_message ON ai_chat_executions(assistant_message_id);

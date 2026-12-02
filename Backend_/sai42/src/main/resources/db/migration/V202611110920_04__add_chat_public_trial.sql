-- Local candidate version; coordinate migration numbering before publication/deployment.
ALTER TABLE ai_conversations ADD COLUMN chat_data_basis text NOT NULL DEFAULT 'COMPANY_SHARED'
    CHECK (chat_data_basis IN ('COMPANY_SHARED','PUBLIC_ONLY'));
DROP INDEX uqx_ai_conv_active;
CREATE UNIQUE INDEX uqx_ai_conv_active ON ai_conversations(company_id,opportunity_id,owner_user_id,chat_data_basis)
    WHERE conversation_type='NOTICE' AND conversation_status='ACTIVE';
CREATE TABLE ai_chat_trial_budgets (
    user_id uuid PRIMARY KEY REFERENCES users(id),
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts BETWEEN 0 AND 5),
    reserved_units bigint NOT NULL DEFAULT 0 CHECK (reserved_units BETWEEN 0 AND 20000)
);

ALTER TABLE ai_chat_executions ADD COLUMN provider_dispatched_at timestamptz NULL;

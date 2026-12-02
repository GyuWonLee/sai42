-- BE1 AI 대화 테이블 (ERD v4 2026-10-27: 115~119)
-- 대화 소유자 권한, 메시지 범위(tg_ai_message_scope), 인용 범위(tg_ai_citation_scope), 정보 요청 응답의 유형별 연결·
-- 같은 기업 검사는 합의 3번에 따라 서비스 코드로 구현한다(docs/backend/service-rules.md).
--
-- 다른 담당 테이블을 참조하는 FK는 대상 병합 후 별도 마이그레이션으로 등록한다. 컬럼·인덱스·CHECK는 지금 만든다.
--   115.opportunity_id → 002 opportunity(BE2)
--   116.opportunity_revision_id → 003 opportunity_revision(BE2)
--   116.(analysis_id, opportunity_revision_id, company_profile_revision_id)
--       → 101 company_opportunity_analyses(id, opportunity_revision_id, company_profile_revision_id)(BE3 복합 FK)
--   117.evidence_span_id → evidence_span(BE2)

-- BE1 업무 사전(ERD 2.4.6)
CREATE DOMAIN d_ai_conversations_conversation_status AS text
    CHECK (VALUE IN ('ACTIVE', 'CLOSED'));

CREATE DOMAIN d_ai_conversations_conversation_type AS text
    CHECK (VALUE IN ('GENERAL', 'NOTICE'));

CREATE DOMAIN d_ai_messages_message_type AS text
    CHECK (VALUE IN ('CHAT', 'INFO_REQUEST', 'INFO_RESPONSE', 'SYSTEM'));

CREATE DOMAIN d_ai_messages_generation_status AS text
    CHECK (VALUE IN ('STREAMING', 'COMPLETED', 'FAILED', 'CANCELLED'));

CREATE DOMAIN d_information_requests_request_status AS text
    CHECK (VALUE IN ('OPEN', 'ANSWERED', 'DEFERRED', 'CLOSED'));

CREATE DOMAIN d_information_request_responses_response_type AS text
    CHECK (VALUE IN ('DIRECT_INPUT', 'DOCUMENT', 'NOT_HELD', 'EVIDENCE_UNAVAILABLE', 'UNKNOWN', 'LATER'));

CREATE DOMAIN d_information_request_responses_confirmation_status AS text
    CHECK (VALUE IN ('PENDING', 'CONFIRMED', 'REJECTED'));

CREATE DOMAIN d_information_request_responses_application_status AS text
    CHECK (VALUE IN ('NOT_APPLICABLE', 'PENDING', 'APPLIED', 'FAILED'));


-- 115 AI 대화. 소유자 본인만 생성·조회한다(서비스 규칙).
CREATE TABLE ai_conversations
(
    id                  uuid                                   NOT NULL,
    created_at          timestamptz                            NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id          uuid                                   NOT NULL,
    opportunity_id      uuid                                   NULL,
    owner_user_id       uuid                                   NOT NULL,
    title               text                                   NULL,
    conversation_status d_ai_conversations_conversation_status NOT NULL,
    started_at          timestamptz                            NOT NULL,
    last_message_at     timestamptz                            NULL,
    updated_at          timestamptz                            NOT NULL DEFAULT CURRENT_TIMESTAMP,
    conversation_type   d_ai_conversations_conversation_type   NOT NULL,
    CONSTRAINT pk_ai_conversations PRIMARY KEY (id),
    -- 공고 대화만 공고를 가리킨다
    CONSTRAINT ck_ai_conv_notice_opportunity CHECK ((conversation_type = 'NOTICE') = (opportunity_id IS NOT NULL))
);

-- 활성 공고 대화는 기업·공고·소유자별 1개. 일반 대화는 여러 개 허용.
CREATE UNIQUE INDEX uqx_ai_conv_active ON ai_conversations (company_id, opportunity_id, owner_user_id)
    WHERE conversation_type = 'NOTICE' AND conversation_status = 'ACTIVE';
CREATE INDEX ix_ai_conv_company_opp ON ai_conversations (company_id, opportunity_id, last_message_at DESC)
    WHERE conversation_type = 'NOTICE';
CREATE INDEX ix_ai_conversations_opportunity ON ai_conversations (opportunity_id);
CREATE INDEX ix_ai_conversations_owner_user ON ai_conversations (owner_user_id);
CREATE INDEX ix_ai_conv_owner_type_recent
    ON ai_conversations (company_id, owner_user_id, conversation_type, last_message_at DESC);


-- 116 AI 메시지. 사용한 공고 버전·프로필 버전·분석을 남긴다.
CREATE TABLE ai_messages
(
    id                          uuid                            NOT NULL,
    created_at                  timestamptz                     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    ai_conversation_id          uuid                            NOT NULL,
    opportunity_revision_id     uuid                            NULL,
    company_profile_revision_id uuid                            NULL,
    analysis_id                 uuid                            NULL,
    message_sequence            bigint                          NOT NULL,
    message_role                text                            NOT NULL,
    message_type                d_ai_messages_message_type      NOT NULL,
    -- 생성 중 빈 문자열 허용. 완료·USER 메시지의 공백 금지는 서비스 규칙
    body_text                   text                            NOT NULL,
    generation_status           d_ai_messages_generation_status NOT NULL,
    model_version               text                            NULL,
    prompt_version              text                            NULL,
    policy_version              text                            NULL,
    generated_at                timestamptz                     NULL,
    input_snapshot_json         jsonb                           NULL,
    client_message_id           uuid                            NULL,
    request_hash                text                            NULL,
    references_json             jsonb                           NULL,
    CONSTRAINT pk_ai_messages PRIMARY KEY (id),
    CONSTRAINT uq_ai_messages_sequence UNIQUE (ai_conversation_id, message_sequence),
    CONSTRAINT ck_ai_messages_sequence CHECK (message_sequence > 0),
    CONSTRAINT ck_ai_messages_role CHECK (message_role IN ('USER', 'ASSISTANT', 'SYSTEM')),
    CONSTRAINT ck_ai_messages_input_snapshot_object CHECK (jsonb_typeof(input_snapshot_json) = 'object'),
    CONSTRAINT ck_ai_messages_references_array CHECK (references_json IS NULL
        OR jsonb_typeof(references_json) = 'array'),
    -- 분석을 가리키면 공고·프로필 버전도 함께 있어야 한다(복합 FK가 MATCH SIMPLE로 건너뛰지 않게)
    CONSTRAINT ck_ai_messages_analysis_versions CHECK (analysis_id IS NULL
        OR (opportunity_revision_id IS NOT NULL AND company_profile_revision_id IS NOT NULL))
);

-- USER 메시지 재전송 멱등
CREATE UNIQUE INDEX uqx_ai_message_client ON ai_messages (ai_conversation_id, client_message_id)
    WHERE message_role = 'USER' AND client_message_id IS NOT NULL;
CREATE INDEX ix_ai_messages_opportunity_revision ON ai_messages (opportunity_revision_id)
    WHERE opportunity_revision_id IS NOT NULL;
CREATE INDEX ix_ai_messages_company_profile_revision ON ai_messages (company_profile_revision_id)
    WHERE company_profile_revision_id IS NOT NULL;
CREATE INDEX ix_ai_messages_analysis ON ai_messages (analysis_id) WHERE analysis_id IS NOT NULL;


-- 117 AI 답변 인용(공고 원문 span 또는 프로필 근거 중 정확히 하나)
CREATE TABLE ai_message_evidence_links
(
    created_at                           timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    ai_message_id                        uuid        NOT NULL,
    evidence_span_id                     uuid        NULL,
    company_profile_revision_evidence_id uuid        NULL,
    citation_order                       integer     NOT NULL,
    quote_text                           text        NULL,
    location_json                        jsonb       NULL,
    CONSTRAINT pk_ai_message_evidence_links PRIMARY KEY (ai_message_id, citation_order),
    CONSTRAINT ck_ai_citation_order CHECK (citation_order >= 0),
    CONSTRAINT ck_ai_citation_location_object CHECK (jsonb_typeof(location_json) = 'object'),
    CONSTRAINT ck_ai_citation_one_source CHECK (num_nonnulls(evidence_span_id, company_profile_revision_evidence_id) = 1)
);

CREATE INDEX ix_ai_message_evidence_links_evidence_span ON ai_message_evidence_links (evidence_span_id)
    WHERE evidence_span_id IS NOT NULL;
CREATE INDEX ix_ai_message_evidence_links_company_profile_revision_evidence
    ON ai_message_evidence_links (company_profile_revision_evidence_id)
    WHERE company_profile_revision_evidence_id IS NOT NULL;


-- 118 AI의 추가 정보 요청
CREATE TABLE information_requests
(
    id                    uuid                                  NOT NULL,
    created_at            timestamptz                           NOT NULL DEFAULT CURRENT_TIMESTAMP,
    ai_message_id         uuid                                  NOT NULL,
    field_code            text                                  NOT NULL,
    title                 text                                  NOT NULL,
    reason_text           text                                  NOT NULL,
    allowed_evidence_json jsonb                                 NOT NULL,
    target_refs_json      jsonb                                 NOT NULL,
    request_status        d_information_requests_request_status NOT NULL,
    requested_at          timestamptz                           NOT NULL,
    resolved_at           timestamptz                           NULL,
    updated_at            timestamptz                           NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_information_requests PRIMARY KEY (id),
    CONSTRAINT ck_info_requests_field_code CHECK (btrim(field_code) <> ''),
    CONSTRAINT ck_info_requests_title CHECK (btrim(title) <> ''),
    CONSTRAINT ck_info_requests_reason CHECK (btrim(reason_text) <> ''),
    CONSTRAINT ck_info_requests_allowed_evidence_object CHECK (jsonb_typeof(allowed_evidence_json) = 'object'),
    CONSTRAINT ck_info_requests_target_refs_array CHECK (jsonb_typeof(target_refs_json) = 'array')
);

CREATE INDEX ix_info_requests_open ON information_requests (ai_message_id, request_status) WHERE resolved_at IS NULL;


-- 119 정보 요청 응답. 유형별 보완값·문서 연결 규칙은 서비스 규칙.
CREATE TABLE information_request_responses
(
    id                     uuid                                                NOT NULL,
    created_at             timestamptz                                         NOT NULL DEFAULT CURRENT_TIMESTAMP,
    information_request_id uuid                                                NOT NULL,
    respondent_user_id     uuid                                                NOT NULL,
    user_supplement_id     uuid                                                NULL,
    company_document_id    uuid                                                NULL,
    response_type          d_information_request_responses_response_type       NOT NULL,
    candidate_value_json   jsonb                                               NULL,
    confirmation_status    d_information_request_responses_confirmation_status NOT NULL,
    application_status     d_information_request_responses_application_status  NOT NULL,
    responded_at           timestamptz                                         NOT NULL,
    applied_at             timestamptz                                         NULL,
    reason_text            text                                                NULL,
    CONSTRAINT pk_information_request_responses PRIMARY KEY (id),
    -- 값 컬럼: 스칼라·배열·객체 허용
    CONSTRAINT ck_info_responses_candidate_value CHECK (jsonb_typeof(candidate_value_json) <> 'null'),
    CONSTRAINT ck_info_responses_type CHECK (response_type IN ('DIRECT_INPUT', 'DOCUMENT', 'NOT_HELD',
                                                               'EVIDENCE_UNAVAILABLE', 'UNKNOWN', 'LATER'))
);

CREATE INDEX ix_information_request_responses_information_request
    ON information_request_responses (information_request_id);
CREATE INDEX ix_information_request_responses_respondent_user ON information_request_responses (respondent_user_id);
CREATE INDEX ix_information_request_responses_user_supplement ON information_request_responses (user_supplement_id)
    WHERE user_supplement_id IS NOT NULL;
CREATE INDEX ix_information_request_responses_company_document ON information_request_responses (company_document_id)
    WHERE company_document_id IS NOT NULL;


-- BE1 내부 FK(ERD 6.1: 테이블을 먼저 만든 뒤 등록). 모두 ON DELETE/UPDATE RESTRICT.
ALTER TABLE ai_conversations
    ADD CONSTRAINT fk_ai_conv_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_ai_conv_owner FOREIGN KEY (owner_user_id)
        REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE ai_messages
    ADD CONSTRAINT fk_ai_messages_conversation FOREIGN KEY (ai_conversation_id)
        REFERENCES ai_conversations (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_ai_messages_profile_revision FOREIGN KEY (company_profile_revision_id)
        REFERENCES company_profile_revisions (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE ai_message_evidence_links
    ADD CONSTRAINT fk_ai_citation_message FOREIGN KEY (ai_message_id)
        REFERENCES ai_messages (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_ai_citation_profile_evidence FOREIGN KEY (company_profile_revision_evidence_id)
        REFERENCES company_profile_revision_evidence (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE information_requests
    ADD CONSTRAINT fk_info_requests_message FOREIGN KEY (ai_message_id)
        REFERENCES ai_messages (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE information_request_responses
    ADD CONSTRAINT fk_info_responses_request FOREIGN KEY (information_request_id)
        REFERENCES information_requests (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_info_responses_respondent FOREIGN KEY (respondent_user_id)
        REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_info_responses_supplement FOREIGN KEY (user_supplement_id)
        REFERENCES user_supplements (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_info_responses_document FOREIGN KEY (company_document_id)
        REFERENCES company_documents (id) ON DELETE RESTRICT ON UPDATE RESTRICT;


-- updated_at 갱신 트리거(공통 함수 fn_touch_updated_at 재사용)
CREATE TRIGGER tg_touch_updated_at BEFORE UPDATE ON ai_conversations
    FOR EACH ROW EXECUTE FUNCTION fn_touch_updated_at();
CREATE TRIGGER tg_touch_updated_at BEFORE UPDATE ON information_requests
    FOR EACH ROW EXECUTE FUNCTION fn_touch_updated_at();

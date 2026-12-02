-- 015 processing_run — 공고 버전의 처리 실행(PROCESSING)·품질 전이(QUALITY_TRANSITION) 이력(ERD v4 015, 5.2.3)
--
-- 기준: 통합 ERD 최종 v4(2026-11-03판) 015 컬럼·테이블 제약 그대로. BE3 1차 범위 수용(2026-11-03):
--   문서 PROCESSING(run_type = DOCUMENT_PIPELINE)과 QUALITY_TRANSITION. 공고 수준 PROCESSING은 run_type 등록 후 후속.
-- - QUALITY_TRANSITION 행은 run_type·run_status가 NULL이다(합의). 그 CHECK만 ERD 본문 외 추가다.
-- - 품질 봉투 검사는 fn_check_quality_state_json(V202610281905_02)을 재사용한다(기존 네 품질 키 유지).
-- - 서비스 규칙(합의 3번, DB 트리거 대신 서비스): transition_seq는 003 FOR UPDATE 후 current_transition_seq + 1로만 발급,
--   previous_quality_json = 현재 003 품질 검사, QUALITY_TRANSITION UPDATE/DELETE 거절, 003 현재 품질 = 같은 seq의 next_quality_json
--   (docs/backend/service-rules.md BE2 9절). DB 트리거는 tg_touch_updated_at을 두지 않는다(015에 updated_at 없음).
-- - FK(003 단일, 006 복합)는 V202611032102_02에서 등록한다.

CREATE TABLE processing_run (
    id                      uuid                        NOT NULL,
    created_at              timestamptz                 NOT NULL DEFAULT CURRENT_TIMESTAMP,
    opportunity_revision_id uuid                        NOT NULL,
    document_id             uuid                        NULL,
    event_type              d_run_event_type            NOT NULL,
    run_type                d_processing_run_run_type   NULL,
    run_status              d_processing_run_run_status NULL,
    started_at              timestamptz                 NULL,
    completed_at            timestamptz                 NULL,
    parser_version          text                        NULL,
    model_version           text                        NULL,
    prompt_version          text                        NULL,
    policy_version          text                        NOT NULL CHECK (btrim(policy_version) <> ''),
    input_refs_json         jsonb                       NULL CHECK (jsonb_typeof(input_refs_json) = 'array'),
    output_refs_json        jsonb                       NULL CHECK (jsonb_typeof(output_refs_json) = 'array'),
    error_code              text                        NULL,
    error_message           text                        NULL,
    transition_seq          bigint                      NULL CHECK (transition_seq > 0),
    idempotency_key         text                        NULL,
    previous_quality_json   jsonb                       NULL CHECK (jsonb_typeof(previous_quality_json) = 'object'),
    next_quality_json       jsonb                       NULL CHECK (jsonb_typeof(next_quality_json) = 'object'),
    actor_type              d_actor_type                NULL,
    actor_ref               text                        NULL,
    occurred_at             timestamptz                 NULL,
    reason_code             text                        NULL,
    reason_text             text                        NULL,
    ai_job_id               text                        NULL,
    attempt_no              integer                     NULL CHECK (attempt_no > 0),
    content_version         bigint                      NULL CHECK (content_version > 0),
    file_hash               text                        NULL,
    next_poll_at            timestamptz                 NULL,
    lease_token             uuid                        NULL,
    lease_expires_at        timestamptz                 NULL,
    CONSTRAINT pk_processing_run PRIMARY KEY (id),
    -- QUALITY_TRANSITION 필수 컬럼(문서 없음)
    CONSTRAINT ck_processing_run_transition_required CHECK (event_type <> 'QUALITY_TRANSITION'
        OR (document_id IS NULL AND transition_seq IS NOT NULL AND idempotency_key IS NOT NULL
            AND previous_quality_json IS NOT NULL AND next_quality_json IS NOT NULL AND actor_type IS NOT NULL
            AND actor_ref IS NOT NULL AND occurred_at IS NOT NULL AND reason_code IS NOT NULL
            AND reason_text IS NOT NULL)),
    -- PROCESSING 필수 컬럼
    CONSTRAINT ck_processing_run_processing_required CHECK (event_type = 'QUALITY_TRANSITION'
        OR (run_type IS NOT NULL AND run_status IS NOT NULL)),
    -- QUALITY_TRANSITION 행은 run_type·run_status 없음(BE3 수용 2026-11-03)
    CONSTRAINT ck_processing_run_transition_no_run CHECK (event_type <> 'QUALITY_TRANSITION'
        OR num_nonnulls(run_type, run_status) = 0),
    CONSTRAINT ck_processing_run_started_before_completed CHECK (started_at IS NULL OR completed_at IS NULL
        OR started_at <= completed_at),
    -- PROCESSING 행에 전이 컬럼 금지
    CONSTRAINT ck_processing_run_processing_no_transition CHECK (event_type = 'QUALITY_TRANSITION'
        OR num_nonnulls(transition_seq, idempotency_key, previous_quality_json, next_quality_json) = 0),
    -- 초기 봉투는 정확히 일치, 일반 봉투는 overall_status 문자열 + 품질 상태 구조까지 검사(키 부재 NULL 차단)
    CONSTRAINT ck_processing_run_previous_quality CHECK (previous_quality_json IS NULL
        OR previous_quality_json = '{"initial": true}'::jsonb
        OR COALESCE(jsonb_typeof(previous_quality_json -> 'overall_status') = 'string'
            AND (fn_check_quality_state_json(previous_quality_json -> 'quality_state_json') IS TRUE), false)),
    CONSTRAINT ck_processing_run_next_quality CHECK (next_quality_json IS NULL
        OR COALESCE(jsonb_typeof(next_quality_json -> 'overall_status') = 'string'
            AND (fn_check_quality_state_json(next_quality_json -> 'quality_state_json') IS TRUE), false)),
    -- 초기 봉투는 seq=1에서만
    CONSTRAINT ck_processing_run_initial_seq CHECK (event_type <> 'QUALITY_TRANSITION'
        OR ((previous_quality_json = '{"initial": true}'::jsonb) = (transition_seq = 1))),
    CONSTRAINT ck_processing_run_lease CHECK ((lease_token IS NULL) = (lease_expires_at IS NULL)),
    -- QUALITY_TRANSITION 행에 AI 처리 컬럼 금지
    CONSTRAINT ck_processing_run_transition_no_ai CHECK (event_type <> 'QUALITY_TRANSITION'
        OR num_nonnulls(ai_job_id, attempt_no, content_version, file_hash, next_poll_at, lease_token,
                        lease_expires_at) = 0),
    -- AI 문서 PROCESSING 행은 attempt_no·content_version·file_hash 필수
    CONSTRAINT ck_processing_run_document_attempt CHECK (event_type <> 'PROCESSING' OR document_id IS NULL
        OR COALESCE(attempt_no > 0 AND content_version > 0 AND file_hash IS NOT NULL AND btrim(file_hash) <> '',
                    false))
);

CREATE UNIQUE INDEX uqx_processing_run_transition_seq
    ON processing_run (opportunity_revision_id, transition_seq) WHERE event_type = 'QUALITY_TRANSITION';
CREATE UNIQUE INDEX uqx_processing_run_idempotency
    ON processing_run (opportunity_revision_id, idempotency_key) WHERE event_type = 'QUALITY_TRANSITION';
CREATE UNIQUE INDEX uqx_processing_doc_attempt
    ON processing_run (document_id, attempt_no) WHERE event_type = 'PROCESSING' AND document_id IS NOT NULL;

CREATE INDEX ix_processing_run_rev_type ON processing_run (opportunity_revision_id, event_type, created_at DESC);
CREATE INDEX ix_processing_run_document ON processing_run (document_id) WHERE document_id IS NOT NULL;
CREATE INDEX ix_proc_ai_poll ON processing_run (next_poll_at)
    WHERE event_type = 'PROCESSING' AND next_poll_at IS NOT NULL;

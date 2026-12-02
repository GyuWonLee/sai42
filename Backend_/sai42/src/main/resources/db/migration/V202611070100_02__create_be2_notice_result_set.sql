-- DB-03 2부 M1 — 공고 구조화 결과 세트(R)·입력 목록(RI)·영역(R-영역)·핵심 과업 후보(011 requirement), 015 NOTICE_STRUCTURING
-- (BE2 2부 1판 + BE3 은찬님 11-06 확정: B1 TASK·DELIVERABLE, B2 011 UNIQUE는 결과 세트 단위, B7 R은 ANNOUNCEMENT 003에만)
--
-- - R은 ANNOUNCEMENT FINALIZED 003에만 만든다(신청 단위 003은 부모 R을 따른다, A안). 한 버전에 R이 여럿일 수 있다(재처리 = 새 시도·새 R).
-- - 쓰기는 아래 SECURITY DEFINER 함수로만 한다. 보호 트리거는 "현재 사용자가 테이블 소유자인가"로 판단한다(1부 P 저장과 같은 방식).
-- - R 상태: OPEN(항목 쓰는 중) → SEALED(봉인, 이후 불변) 또는 DISCARDED(버림). 하위 행(RI·R-영역·011)은 부모 R이 OPEN일 때만 쓴다.
-- - AI 결과 형식(초안 A1~A7)이 확정되지 않은 칸은 text + 비어 있지 않음만 검사한다(processor_kind·input_kind·area·area_status·
--   outcome_status). 값이 정해지면 DOMAIN으로 좁힌다.
-- - 010·012·106 result_set_id(M2), 009 보호 확장(M3), S·B·H·S0(M4), 013·014(값 목록 뒤)는 이 파일에 없다.

-- ---------------------------------------------------------------- 015: 공고 수준 구조화 시도
ALTER DOMAIN d_processing_run_run_type DROP CONSTRAINT d_processing_run_run_type_check;
ALTER DOMAIN d_processing_run_run_type ADD CONSTRAINT d_processing_run_run_type_check
    CHECK (VALUE IN ('DOCUMENT_PIPELINE', 'NOTICE_STRUCTURING'));

ALTER TABLE processing_run
    ADD CONSTRAINT uq_processing_run_id_revision UNIQUE (id, opportunity_revision_id),
    -- 공고 수준 시도(문서 없음)도 attempt_no 필수
    ADD CONSTRAINT ck_processing_run_notice_attempt CHECK (event_type <> 'PROCESSING' OR document_id IS NOT NULL
        OR COALESCE(attempt_no > 0, false));

CREATE UNIQUE INDEX uqx_processing_run_notice_attempt
    ON processing_run (opportunity_revision_id, run_type, attempt_no)
    WHERE event_type = 'PROCESSING' AND document_id IS NULL;
-- 버전·종류별 실행 중 1건
CREATE UNIQUE INDEX uqx_processing_run_notice_active
    ON processing_run (opportunity_revision_id, run_type)
    WHERE event_type = 'PROCESSING' AND document_id IS NULL AND run_status IN ('QUEUED', 'PROCESSING');
-- AI 작업 id 1:1(문서 시도와 섞이지 않게)
CREATE UNIQUE INDEX uqx_processing_run_notice_ai_job
    ON processing_run (ai_job_id) WHERE ai_job_id IS NOT NULL AND document_id IS NULL AND event_type = 'PROCESSING';

-- ---------------------------------------------------------------- R
CREATE DOMAIN d_notice_result_set_status AS text
    CHECK (VALUE IN ('OPEN', 'SEALED', 'DISCARDED'));

CREATE TABLE notice_result_set (
    id                       uuid                       NOT NULL,
    created_at               timestamptz                NOT NULL DEFAULT CURRENT_TIMESTAMP,
    opportunity_revision_id  uuid                       NOT NULL,
    set_status               d_notice_result_set_status NOT NULL,
    -- BE2_NORMALIZER(BE2 규칙 결과) / AI_STRUCTURING(AI 구조화). 값 확정 전 text
    processor_kind           text                       NOT NULL CHECK (btrim(processor_kind) <> ''),
    processor_version        text                       NOT NULL CHECK (btrim(processor_version) <> ''),
    result_schema_version    text                       NOT NULL CHECK (btrim(result_schema_version) <> ''),
    processing_identity_json jsonb                      NOT NULL CHECK (jsonb_typeof(processing_identity_json) = 'object'),
    processing_run_id        uuid                       NULL,
    ai_result_id             text                       NULL CHECK (ai_result_id IS NULL OR btrim(ai_result_id) <> ''),
    result_content_sha256    text                       NULL
        CHECK (result_content_sha256 IS NULL OR result_content_sha256 ~ '^[0-9a-f]{64}$'),
    based_on_result_set_id   uuid                       NULL,
    content_hash             text                       NULL CHECK (content_hash IS NULL OR btrim(content_hash) <> ''),
    sealed_at                timestamptz                NULL,
    discarded_at             timestamptz                NULL,
    discard_reason           text                       NULL,
    CONSTRAINT pk_notice_result_set PRIMARY KEY (id),
    CONSTRAINT uq_notice_result_set_id_revision UNIQUE (id, opportunity_revision_id),
    -- AI 결과는 시도·resultId·결과 지문 모두 있음, BE2 정규화기 결과는 모두 없음
    CONSTRAINT ck_notice_result_set_ai_ids
        CHECK (num_nonnulls(processing_run_id, ai_result_id, result_content_sha256) IN (0, 3)),
    CONSTRAINT ck_notice_result_set_status CHECK (
           (set_status = 'OPEN'      AND content_hash IS NULL     AND sealed_at IS NULL     AND discarded_at IS NULL)
        OR (set_status = 'SEALED'    AND content_hash IS NOT NULL AND sealed_at IS NOT NULL AND discarded_at IS NULL)
        OR (set_status = 'DISCARDED' AND content_hash IS NULL     AND sealed_at IS NULL     AND discarded_at IS NOT NULL
            AND discard_reason IS NOT NULL AND btrim(discard_reason) <> '')),
    CONSTRAINT ck_notice_result_set_based_on CHECK (based_on_result_set_id IS NULL OR based_on_result_set_id <> id),
    CONSTRAINT fk_notice_result_set_revision FOREIGN KEY (opportunity_revision_id)
        REFERENCES opportunity_revision (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_notice_result_set_run FOREIGN KEY (processing_run_id, opportunity_revision_id)
        REFERENCES processing_run (id, opportunity_revision_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_notice_result_set_based_on FOREIGN KEY (based_on_result_set_id, opportunity_revision_id)
        REFERENCES notice_result_set (id, opportunity_revision_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE UNIQUE INDEX uqx_notice_result_set_ai_result ON notice_result_set (ai_result_id) WHERE ai_result_id IS NOT NULL;
-- 시도 1 : R 0..1
CREATE UNIQUE INDEX uqx_notice_result_set_run ON notice_result_set (processing_run_id) WHERE processing_run_id IS NOT NULL;
CREATE INDEX ix_notice_result_set_revision ON notice_result_set (opportunity_revision_id, set_status);

-- ---------------------------------------------------------------- RI: 처리 입력 목록
CREATE TABLE notice_result_set_input (
    result_set_id            uuid    NOT NULL,
    opportunity_revision_id  uuid    NOT NULL,
    -- 'PARSE:<parseResultId>'(문서 P), 'COMPONENT:<list_item|...>', 'BODY'
    input_key                text    NOT NULL CHECK (btrim(input_key) <> ''),
    -- DOCUMENT / API_COMPONENT / BODY (값 확정 전 text)
    input_kind               text    NOT NULL CHECK (btrim(input_kind) <> ''),
    document_id              uuid    NULL,
    parse_result_id          uuid    NULL,
    api_call_id              uuid    NULL,
    content_fingerprint      text    NOT NULL CHECK (btrim(content_fingerprint) <> ''),
    requested_scope_json     jsonb   NOT NULL CHECK (jsonb_typeof(requested_scope_json) = 'object'),
    outcome_status           text    NULL CHECK (outcome_status IS NULL OR btrim(outcome_status) <> ''),
    outcome_complete         boolean NULL,
    processed_scope_json     jsonb   NULL CHECK (processed_scope_json IS NULL OR jsonb_typeof(processed_scope_json) = 'object'),
    CONSTRAINT pk_notice_result_set_input PRIMARY KEY (result_set_id, input_key),
    CONSTRAINT ck_notice_rsi_outcome CHECK (num_nonnulls(outcome_status, outcome_complete, processed_scope_json) IN (0, 3)),
    CONSTRAINT ck_notice_rsi_source CHECK (num_nonnulls(document_id, api_call_id) <= 1),
    CONSTRAINT ck_notice_rsi_parse_key CHECK (parse_result_id IS NULL OR document_id IS NOT NULL),
    CONSTRAINT fk_notice_rsi_result_set FOREIGN KEY (result_set_id, opportunity_revision_id)
        REFERENCES notice_result_set (id, opportunity_revision_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_notice_rsi_document FOREIGN KEY (document_id, opportunity_revision_id)
        REFERENCES document (id, opportunity_revision_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_notice_rsi_parse_result FOREIGN KEY (parse_result_id, document_id)
        REFERENCES notice_document_parse_result (id, document_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_notice_rsi_api_call FOREIGN KEY (api_call_id)
        REFERENCES api_call (id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE UNIQUE INDEX uqx_notice_rsi_document ON notice_result_set_input (result_set_id, document_id)
    WHERE document_id IS NOT NULL;
CREATE UNIQUE INDEX uqx_notice_rsi_parse ON notice_result_set_input (result_set_id, parse_result_id)
    WHERE parse_result_id IS NOT NULL;
CREATE INDEX ix_notice_rsi_document ON notice_result_set_input (document_id) WHERE document_id IS NOT NULL;
CREATE INDEX ix_notice_rsi_parse ON notice_result_set_input (parse_result_id) WHERE parse_result_id IS NOT NULL;

-- ---------------------------------------------------------------- R-영역
CREATE TABLE notice_result_set_area (
    result_set_id  uuid    NOT NULL,
    -- OVERVIEW / ELIGIBILITY / TASK / EVALUATION / BID_SUBMISSION / DELIVERABLE (AI v1.1 후보, 값 확정 전 text)
    area           text    NOT NULL CHECK (btrim(area) <> ''),
    -- SUCCEEDED / NOT_FOUND_IN_PROCESSED_INPUT / PARTIAL / FAILED / NOT_EXECUTED / NOT_REQUESTED (후보)
    area_status    text    NOT NULL CHECK (btrim(area_status) <> ''),
    item_count     integer NULL CHECK (item_count IS NULL OR item_count >= 0),
    CONSTRAINT pk_notice_result_set_area PRIMARY KEY (result_set_id, area),
    CONSTRAINT fk_notice_rsa_result_set FOREIGN KEY (result_set_id)
        REFERENCES notice_result_set (id) ON DELETE RESTRICT ON UPDATE RESTRICT
);

-- ---------------------------------------------------------------- 011 requirement(핵심 과업 후보)
CREATE DOMAIN d_requirement_requirement_type AS text
    CHECK (VALUE IN ('TASK', 'DELIVERABLE'));

CREATE TABLE requirement (
    id                       uuid                           NOT NULL,
    created_at               timestamptz                    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    opportunity_revision_id  uuid                           NOT NULL,
    result_set_id            uuid                           NOT NULL,
    parent_requirement_id    uuid                           NULL,
    item_id                  text                           NOT NULL CHECK (btrim(item_id) <> ''),
    requirement_order        integer                        NOT NULL CHECK (requirement_order >= 0),
    requirement_type         d_requirement_requirement_type NOT NULL,
    title                    text                           NOT NULL CHECK (btrim(title) <> ''),
    description              text                           NOT NULL CHECK (btrim(description) <> ''),
    is_mandatory             boolean                        NOT NULL,
    canonical_path           text                           NOT NULL CHECK (btrim(canonical_path) <> ''),
    CONSTRAINT pk_requirement PRIMARY KEY (id),
    -- B2(BE3 11-06): 중복 제약은 결과 세트 단위. 버전 단위 UNIQUE(revision, item_id)는 두지 않는다
    CONSTRAINT uq_requirement_set_item UNIQUE (result_set_id, item_id),
    CONSTRAINT uq_requirement_set_order UNIQUE (result_set_id, parent_requirement_id, requirement_order),
    CONSTRAINT uq_requirement_id_revision UNIQUE (id, opportunity_revision_id),
    CONSTRAINT uq_requirement_id_set UNIQUE (id, result_set_id),
    CONSTRAINT ck_requirement_parent_self CHECK (parent_requirement_id IS NULL OR parent_requirement_id <> id),
    CONSTRAINT fk_requirement_result_set FOREIGN KEY (result_set_id, opportunity_revision_id)
        REFERENCES notice_result_set (id, opportunity_revision_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_requirement_parent_set FOREIGN KEY (parent_requirement_id, result_set_id)
        REFERENCES requirement (id, result_set_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE INDEX ix_requirement_parent ON requirement (parent_requirement_id) WHERE parent_requirement_id IS NOT NULL;
CREATE INDEX ix_requirement_revision ON requirement (opportunity_revision_id);

-- ---------------------------------------------------------------- 보호 트리거
CREATE FUNCTION fn_be2_guard_result_set() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
BEGIN
    IF NOT fn_be2_is_table_owner(TG_RELID) THEN
        RAISE EXCEPTION '% 쓰기는 fn_be2_*_result_set 함수로만 할 수 있습니다', TG_TABLE_NAME USING ERRCODE = '42501';
    END IF;
    IF TG_OP = 'INSERT' THEN
        IF NEW.set_status <> 'OPEN' THEN
            RAISE EXCEPTION '결과 세트는 OPEN으로만 만들 수 있습니다' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION '결과 세트 %는 지울 수 없습니다', OLD.id USING ERRCODE = '55000';
    END IF;
    IF OLD.set_status <> 'OPEN' THEN
        RAISE EXCEPTION '결과 세트 %는 %라 바꿀 수 없습니다', OLD.id, OLD.set_status USING ERRCODE = '55000';
    END IF;
    IF ROW(NEW.id, NEW.created_at, NEW.opportunity_revision_id, NEW.processor_kind, NEW.processor_version,
           NEW.result_schema_version, NEW.processing_identity_json, NEW.processing_run_id, NEW.ai_result_id,
           NEW.result_content_sha256, NEW.based_on_result_set_id)
       IS DISTINCT FROM
       ROW(OLD.id, OLD.created_at, OLD.opportunity_revision_id, OLD.processor_kind, OLD.processor_version,
           OLD.result_schema_version, OLD.processing_identity_json, OLD.processing_run_id, OLD.ai_result_id,
           OLD.result_content_sha256, OLD.based_on_result_set_id) THEN
        RAISE EXCEPTION '결과 세트 %의 식별 칸은 바꿀 수 없습니다', OLD.id USING ERRCODE = '55000';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER tg_be2_guard_result_set BEFORE INSERT OR UPDATE OR DELETE ON notice_result_set
    FOR EACH ROW EXECUTE FUNCTION fn_be2_guard_result_set();

-- R 하위(RI·R-영역·011): 함수로만, 부모 R이 OPEN일 때만(부모 FOR SHARE로 봉인과 직렬화). 삭제 금지
CREATE FUNCTION fn_be2_result_set_child_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_set    uuid;
    v_status text;
BEGIN
    IF NOT fn_be2_is_table_owner(TG_RELID) THEN
        RAISE EXCEPTION '% 쓰기는 fn_be2_*_result_set 함수로만 할 수 있습니다', TG_TABLE_NAME USING ERRCODE = '42501';
    END IF;
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION '% 행은 지울 수 없습니다', TG_TABLE_NAME USING ERRCODE = '55000';
    END IF;
    IF TG_OP = 'UPDATE' AND NEW.result_set_id IS DISTINCT FROM OLD.result_set_id THEN
        RAISE EXCEPTION '%: result_set_id는 바꿀 수 없습니다', TG_TABLE_NAME USING ERRCODE = '55000';
    END IF;
    v_set := NEW.result_set_id;
    SELECT set_status INTO v_status FROM notice_result_set WHERE id = v_set FOR SHARE;
    IF v_status IS DISTINCT FROM 'OPEN' THEN
        RAISE EXCEPTION '%: 결과 세트 %가 OPEN이 아닙니다', TG_TABLE_NAME, v_set USING ERRCODE = '55000';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER tg_be2_guard_result_set_input BEFORE INSERT OR UPDATE OR DELETE ON notice_result_set_input
    FOR EACH ROW EXECUTE FUNCTION fn_be2_result_set_child_guard();
CREATE TRIGGER tg_be2_guard_result_set_area BEFORE INSERT OR UPDATE OR DELETE ON notice_result_set_area
    FOR EACH ROW EXECUTE FUNCTION fn_be2_result_set_child_guard();
CREATE TRIGGER tg_be2_guard_requirement BEFORE INSERT OR UPDATE OR DELETE ON requirement
    FOR EACH ROW EXECUTE FUNCTION fn_be2_result_set_child_guard();

-- ---------------------------------------------------------------- 쓰기 함수(SECURITY DEFINER)

-- R 열기 + RI(요청 manifest) 기록. p_set: {id, processor_kind, processor_version, result_schema_version,
-- processing_identity_json, ai_result_id, result_content_sha256}, p_inputs: [{input_key, input_kind, document_id,
-- parse_result_id, api_call_id, content_fingerprint, requested_scope_json}]
-- - 대상: ANNOUNCEMENT FINALIZED 003만(002 FOR SHARE → 003 FOR SHARE). 시도(p_run_id)가 있으면 그 버전의
--   NOTICE_STRUCTURING PROCESSING 시도여야 한다.
-- - 같은 ai_result_id 재수신: 같은 지문이면 기존 R id를 돌려주고, 다른 지문이면 거절한다.
CREATE FUNCTION fn_be2_open_result_set(p_revision_id uuid, p_run_id uuid, p_set jsonb, p_inputs jsonb) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_rev      record;
    v_run      record;
    v_existing record;
    v_id       uuid := (p_set ->> 'id')::uuid;
    v_input    jsonb;
BEGIN
    SELECT r.id, r.opportunity_id, r.revision_status, o.unit_type INTO v_rev
    FROM opportunity_revision r JOIN opportunity o ON o.id = r.opportunity_id WHERE r.id = p_revision_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION '공고 버전이 없습니다: %', p_revision_id USING ERRCODE = '23503';
    END IF;
    PERFORM 1 FROM opportunity WHERE id = v_rev.opportunity_id FOR SHARE;
    PERFORM 1 FROM opportunity_revision WHERE id = p_revision_id FOR SHARE;
    IF v_rev.unit_type <> 'ANNOUNCEMENT' OR v_rev.revision_status <> 'FINALIZED' THEN
        RAISE EXCEPTION '결과 세트는 공고(ANNOUNCEMENT)의 확정 버전에만 만듭니다: %', p_revision_id USING ERRCODE = '23514';
    END IF;
    IF p_set ->> 'ai_result_id' IS NOT NULL THEN
        SELECT id, opportunity_revision_id, result_content_sha256 INTO v_existing
        FROM notice_result_set WHERE ai_result_id = p_set ->> 'ai_result_id';
        IF FOUND THEN
            IF v_existing.opportunity_revision_id = p_revision_id
               AND v_existing.result_content_sha256 = p_set ->> 'result_content_sha256' THEN
                RETURN v_existing.id;
            END IF;
            RAISE EXCEPTION '같은 AI 결과 ID에 다른 결과가 왔습니다: %', p_set ->> 'ai_result_id' USING ERRCODE = '23505';
        END IF;
    END IF;
    IF p_run_id IS NOT NULL THEN
        SELECT id, opportunity_revision_id, event_type, run_type, run_status, document_id INTO v_run
        FROM processing_run WHERE id = p_run_id FOR UPDATE;
        IF NOT FOUND OR v_run.event_type <> 'PROCESSING' OR v_run.run_type IS DISTINCT FROM 'NOTICE_STRUCTURING'
           OR v_run.document_id IS NOT NULL OR v_run.opportunity_revision_id <> p_revision_id THEN
            RAISE EXCEPTION '이 버전의 공고 구조화 시도(015)가 아닙니다: %', p_run_id USING ERRCODE = '23514';
        END IF;
        IF v_run.run_status <> 'PROCESSING' THEN
            RAISE EXCEPTION '진행 중인 구조화 시도가 아닙니다: % (%)', p_run_id, v_run.run_status USING ERRCODE = '23514';
        END IF;
    END IF;
    IF jsonb_typeof(p_inputs) <> 'array' THEN
        RAISE EXCEPTION '입력 목록은 배열이어야 합니다' USING ERRCODE = '22023';
    END IF;

    INSERT INTO notice_result_set (id, opportunity_revision_id, set_status, processor_kind, processor_version,
        result_schema_version, processing_identity_json, processing_run_id, ai_result_id, result_content_sha256)
    VALUES (v_id, p_revision_id, 'OPEN', p_set ->> 'processor_kind', p_set ->> 'processor_version',
        p_set ->> 'result_schema_version', coalesce(p_set -> 'processing_identity_json', '{}'::jsonb), p_run_id,
        p_set ->> 'ai_result_id', p_set ->> 'result_content_sha256');

    FOR v_input IN SELECT value FROM jsonb_array_elements(p_inputs) LOOP
        INSERT INTO notice_result_set_input (result_set_id, opportunity_revision_id, input_key, input_kind, document_id,
            parse_result_id, api_call_id, content_fingerprint, requested_scope_json)
        VALUES (v_id, p_revision_id, v_input ->> 'input_key', v_input ->> 'input_kind',
            (v_input ->> 'document_id')::uuid, (v_input ->> 'parse_result_id')::uuid, (v_input ->> 'api_call_id')::uuid,
            v_input ->> 'content_fingerprint', coalesce(v_input -> 'requested_scope_json', '{}'::jsonb));
    END LOOP;
    RETURN v_id;
END $$;

-- 결과 기록: 입력별 outcome, 영역 상태, 011 항목. p_outcomes: [{input_key, outcome_status, outcome_complete,
-- processed_scope_json}], p_areas: [{area, area_status, item_count}], p_requirements: [{id, parent_id, item_id, order, type,
-- title, description, is_mandatory, canonical_path}] (부모가 먼저 오도록)
CREATE FUNCTION fn_be2_store_result_set_items(p_result_set_id uuid, p_outcomes jsonb, p_areas jsonb,
    p_requirements jsonb) RETURNS integer
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_set   record;
    v_item  jsonb;
    v_count integer := 0;
    v_rows  integer;
BEGIN
    SELECT id, opportunity_revision_id, set_status INTO v_set FROM notice_result_set WHERE id = p_result_set_id FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION '결과 세트가 없습니다: %', p_result_set_id USING ERRCODE = '23503';
    END IF;
    IF v_set.set_status <> 'OPEN' THEN
        RAISE EXCEPTION '결과 세트 %가 OPEN이 아닙니다', p_result_set_id USING ERRCODE = '55000';
    END IF;
    FOR v_item IN SELECT value FROM jsonb_array_elements(coalesce(p_outcomes, '[]'::jsonb)) LOOP
        UPDATE notice_result_set_input
        SET outcome_status = v_item ->> 'outcome_status', outcome_complete = (v_item ->> 'outcome_complete')::boolean,
            processed_scope_json = coalesce(v_item -> 'processed_scope_json', '{}'::jsonb)
        WHERE result_set_id = p_result_set_id AND input_key = v_item ->> 'input_key';
        GET DIAGNOSTICS v_rows = ROW_COUNT;
        IF v_rows <> 1 THEN
            RAISE EXCEPTION '요청하지 않은 입력의 결과입니다: %', v_item ->> 'input_key' USING ERRCODE = '23514';
        END IF;
    END LOOP;
    FOR v_item IN SELECT value FROM jsonb_array_elements(coalesce(p_areas, '[]'::jsonb)) LOOP
        INSERT INTO notice_result_set_area (result_set_id, area, area_status, item_count)
        VALUES (p_result_set_id, v_item ->> 'area', v_item ->> 'area_status', (v_item ->> 'item_count')::integer);
    END LOOP;
    FOR v_item IN SELECT value FROM jsonb_array_elements(coalesce(p_requirements, '[]'::jsonb)) LOOP
        INSERT INTO requirement (id, opportunity_revision_id, result_set_id, parent_requirement_id, item_id,
            requirement_order, requirement_type, title, description, is_mandatory, canonical_path)
        VALUES ((v_item ->> 'id')::uuid, v_set.opportunity_revision_id, p_result_set_id, (v_item ->> 'parent_id')::uuid,
            v_item ->> 'item_id', (v_item ->> 'order')::integer, v_item ->> 'type', v_item ->> 'title',
            v_item ->> 'description', (v_item ->> 'is_mandatory')::boolean, v_item ->> 'canonical_path');
        v_count := v_count + 1;
    END LOOP;
    RETURN v_count;
END $$;

-- 봉인: 모든 입력에 결과가 있어야 하고, 최상위 011 형제 순서가 겹치면 안 된다(UNIQUE NULLS DISTINCT 보완).
-- 반환: SEALED(이번에 봉인) / ALREADY_SEALED(같은 해시로 이미 봉인)
CREATE FUNCTION fn_be2_seal_result_set(p_result_set_id uuid, p_content_hash text) RETURNS text
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_set record;
BEGIN
    SELECT id, set_status, content_hash INTO v_set FROM notice_result_set WHERE id = p_result_set_id FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION '결과 세트가 없습니다: %', p_result_set_id USING ERRCODE = '23503';
    END IF;
    IF v_set.set_status = 'SEALED' AND v_set.content_hash = p_content_hash THEN
        RETURN 'ALREADY_SEALED';
    END IF;
    IF v_set.set_status <> 'OPEN' THEN
        RAISE EXCEPTION '결과 세트 %는 %라 봉인할 수 없습니다', p_result_set_id, v_set.set_status USING ERRCODE = '55000';
    END IF;
    IF p_content_hash IS NULL OR btrim(p_content_hash) = '' THEN
        RAISE EXCEPTION '봉인 해시가 비었습니다' USING ERRCODE = '22023';
    END IF;
    IF EXISTS (SELECT 1 FROM notice_result_set_input WHERE result_set_id = p_result_set_id AND outcome_status IS NULL) THEN
        RAISE EXCEPTION '결과가 없는 입력이 있어 봉인할 수 없습니다' USING ERRCODE = '23514';
    END IF;
    IF EXISTS (SELECT 1 FROM requirement WHERE result_set_id = p_result_set_id AND parent_requirement_id IS NULL
               GROUP BY requirement_order HAVING count(*) > 1) THEN
        RAISE EXCEPTION '최상위 과업 순서가 겹칩니다' USING ERRCODE = '23505';
    END IF;
    UPDATE notice_result_set SET set_status = 'SEALED', content_hash = p_content_hash, sealed_at = clock_timestamp()
    WHERE id = p_result_set_id;
    RETURN 'SEALED';
END $$;

-- 버림(OPEN에서만). 이미 버려졌으면 false
CREATE FUNCTION fn_be2_discard_result_set(p_result_set_id uuid, p_reason text) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_status text;
BEGIN
    SELECT set_status INTO v_status FROM notice_result_set WHERE id = p_result_set_id FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION '결과 세트가 없습니다: %', p_result_set_id USING ERRCODE = '23503';
    END IF;
    IF v_status = 'DISCARDED' THEN
        RETURN false;
    END IF;
    IF v_status <> 'OPEN' THEN
        RAISE EXCEPTION '봉인된 결과 세트는 버릴 수 없습니다: %', p_result_set_id USING ERRCODE = '55000';
    END IF;
    UPDATE notice_result_set SET set_status = 'DISCARDED', discarded_at = clock_timestamp(), discard_reason = p_reason
    WHERE id = p_result_set_id;
    RETURN true;
END $$;

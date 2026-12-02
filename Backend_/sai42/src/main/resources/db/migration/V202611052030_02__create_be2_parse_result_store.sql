-- S15P31A509-99 공고 문서 파싱 결과 저장(P) — DB-03 개정판 1부 4판(은찬님 11-05 확인) 구현
-- - 번호: backend 최신 V202611052000_01(BE1) 뒤, 열린 다른 팀 브랜치(BE3 2100~2111_03, !101 2200_01)보다 앞(outOfOrder=false). 11-05 1830_02에서 재번호(운영 미적용).
-- - 쓰기는 아래 SECURITY DEFINER 함수 4개로만 한다. 보호 트리거는 역할 이름이 아니라 "현재 사용자가 테이블 소유자인가"로 판단한다
--   (BE3 fn_be3_is_table_owner와 같은 방식, 은찬님 11-05). 역할이 하나인 로컬·테스트 환경에서는 txid·소속 검사와 함수 경로까지만 보장된다.
-- - 009 가용성 전이는 AVAILABLE → SOURCE_DELETED만(BLOCKED 없음, DOMAIN 변경 없음). 공고 근거 quote_text는 파기하지 않는다.

-- 015가 그 006의 처리 시도인지 FK로 보장하기 위한 대상 키
ALTER TABLE processing_run
    ADD CONSTRAINT uq_processing_run_id_document_revision UNIQUE (id, document_id, opportunity_revision_id);
-- 연결표가 009 문서 = P 문서를 FK로 강제하기 위한 대상 키
ALTER TABLE evidence_span
    ADD CONSTRAINT uq_evidence_span_id_document UNIQUE (id, document_id);

CREATE TABLE notice_document_parse_result (
    id                       uuid        NOT NULL,
    created_at               timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_txid             bigint      NOT NULL DEFAULT 0,   -- 트리거가 pg_current_xact_id()로 덮어씀(입력값 무시)
    opportunity_revision_id  uuid        NOT NULL,
    document_id              uuid        NOT NULL,
    processing_run_id        uuid        NOT NULL,
    ai_job_id                text        NOT NULL CHECK (btrim(ai_job_id) <> ''),
    parse_result_id          text        NOT NULL CHECK (parse_result_id ~ '^prs-[0-9a-f]{32}$'),
    document_area            text        NOT NULL CHECK (document_area = 'NOTICE'),
    input_format             text        NOT NULL CHECK (input_format IN ('PDF','HWP','HWPX','DOCX','PNG','JPG','JPEG','OTHER')),
    input_file_sha256        text        NOT NULL CHECK (input_file_sha256 ~ '^[0-9a-f]{64}$'),
    coverage_reason_codes    text[]      NOT NULL DEFAULT '{}',
    missing_unit_count       integer     NOT NULL CHECK (missing_unit_count >= 0),
    ocr_status               text        NULL,
    ocr_reason               text        NULL,
    document_status          text        NOT NULL CHECK (btrim(document_status) <> ''),
    coverage_state           text        NOT NULL CHECK (coverage_state IN ('COMPLETE','PARTIAL','NOT_PROCESSED')),
    pipeline_version         text        NOT NULL CHECK (btrim(pipeline_version) <> ''),
    parse_identity_sha256    text        NOT NULL CHECK (parse_identity_sha256 ~ '^[0-9a-f]{64}$'),
    result_content_sha256    text        NOT NULL CHECK (result_content_sha256 ~ '^[0-9a-f]{64}$'),
    response_body_sha256     text        NOT NULL CHECK (response_body_sha256 ~ '^[0-9a-f]{64}$'),
    block_count              integer     NOT NULL CHECK (block_count >= 0),
    stored_block_count       integer     NOT NULL CHECK (stored_block_count >= 0),
    empty_block_count        integer     NOT NULL CHECK (empty_block_count >= 0),
    blocks_sha256            text        NOT NULL CHECK (blocks_sha256 ~ '^[0-9a-f]{64}$'),
    stored_blocks_sha256     text        NOT NULL CHECK (stored_blocks_sha256 ~ '^[0-9a-f]{64}$'),
    received_at              timestamptz NOT NULL,
    CONSTRAINT pk_notice_document_parse_result PRIMARY KEY (id),
    CONSTRAINT uq_ndpr_parse_result_id UNIQUE (parse_result_id),
    CONSTRAINT uq_ndpr_ai_job UNIQUE (ai_job_id),
    CONSTRAINT uq_ndpr_run UNIQUE (processing_run_id),
    CONSTRAINT uq_ndpr_id_document UNIQUE (id, document_id),
    CONSTRAINT ck_ndpr_block_counts CHECK (empty_block_count = block_count - stored_block_count),
    CONSTRAINT fk_ndpr_document FOREIGN KEY (document_id, opportunity_revision_id)
        REFERENCES document (id, opportunity_revision_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_ndpr_run FOREIGN KEY (processing_run_id, document_id, opportunity_revision_id)
        REFERENCES processing_run (id, document_id, opportunity_revision_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE INDEX ix_ndpr_document ON notice_document_parse_result (document_id, received_at DESC);

-- 응답 본문(UTF-8로 디코딩한 텍스트). 원바이트 해시는 P response_body_sha256. 파기 함수는 1부에 없음(DB-13)
CREATE TABLE notice_document_parse_body (
    parse_result_id  uuid        NOT NULL,
    body_text        text        NULL,
    purged_at        timestamptz NULL,
    purge_reason     text        NULL,
    CONSTRAINT pk_notice_document_parse_body PRIMARY KEY (parse_result_id),
    CONSTRAINT fk_ndpb_parse FOREIGN KEY (parse_result_id)
        REFERENCES notice_document_parse_result (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT ck_ndpb_purged CHECK ((body_text IS NULL) = (purged_at IS NOT NULL)
                                     AND (purged_at IS NULL) = (purge_reason IS NULL))
);

CREATE TABLE notice_parse_block (
    parse_result_id   uuid    NOT NULL,
    document_id       uuid    NOT NULL,
    block_index       integer NOT NULL CHECK (block_index >= 0),
    source_order      integer NULL,
    block_id          text    NOT NULL CHECK (btrim(block_id) <> '' AND block_id !~ '[\x1e\x1f]'),
    block_kind        text    NOT NULL CHECK (block_kind IN ('TEXT','HEADING','TABLE_CELL','OTHER') AND block_kind !~ '[\x1e\x1f]'),
    evidence_span_id  uuid    NOT NULL,
    CONSTRAINT pk_notice_parse_block PRIMARY KEY (parse_result_id, block_id),
    CONSTRAINT uq_notice_parse_block_index UNIQUE (parse_result_id, block_index),
    CONSTRAINT uq_notice_parse_block_span UNIQUE (evidence_span_id),
    CONSTRAINT fk_npb_parse_result FOREIGN KEY (parse_result_id, document_id)
        REFERENCES notice_document_parse_result (id, document_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_npb_span FOREIGN KEY (evidence_span_id, document_id)
        REFERENCES evidence_span (id, document_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);

CREATE TABLE notice_document_current_parse (
    document_id         uuid        NOT NULL,
    parse_result_id     uuid        NOT NULL,
    request_generation  timestamptz NOT NULL,
    request_run_id      uuid        NOT NULL,
    selected_at         timestamptz NOT NULL,
    selection_reason    text        NOT NULL CHECK (selection_reason IN ('FIRST','NEWER_GENERATION')),
    CONSTRAINT pk_notice_document_current_parse PRIMARY KEY (document_id),
    CONSTRAINT fk_ndcp_parse FOREIGN KEY (parse_result_id, document_id)
        REFERENCES notice_document_parse_result (id, document_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);

-- ---------------------------------------------------------------- 보호 트리거

CREATE FUNCTION fn_be2_is_table_owner(target regclass) RETURNS boolean
LANGUAGE sql STABLE STRICT SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
    SELECT pg_get_userbyid(relowner) = current_user FROM pg_class WHERE oid = target
$$;

CREATE FUNCTION fn_be2_current_txid() RETURNS bigint
LANGUAGE sql VOLATILE AS $$ SELECT pg_current_xact_id()::text::bigint $$;

CREATE FUNCTION fn_be2_guard_parse_result() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NOT fn_be2_is_table_owner(TG_RELID) THEN
            RAISE EXCEPTION '% 쓰기는 fn_be2_store_parse_result로만 할 수 있습니다', TG_TABLE_NAME USING ERRCODE = '42501';
        END IF;
        NEW.created_txid := fn_be2_current_txid();
        RETURN NEW;
    END IF;
    RAISE EXCEPTION '% 행은 바꾸거나 지울 수 없습니다(불변)', TG_TABLE_NAME USING ERRCODE = '23514';
END $$;
CREATE TRIGGER tg_be2_guard_parse_result BEFORE INSERT OR UPDATE OR DELETE ON notice_document_parse_result
    FOR EACH ROW EXECUTE FUNCTION fn_be2_guard_parse_result();

CREATE FUNCTION fn_be2_guard_parse_body() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NOT fn_be2_is_table_owner(TG_RELID) THEN
            RAISE EXCEPTION '% 쓰기는 fn_be2_store_parse_result로만 할 수 있습니다', TG_TABLE_NAME USING ERRCODE = '42501';
        END IF;
        RETURN NEW;
    END IF;
    -- 파기(body_text NULL)는 DB-13 전용 함수가 정해진 뒤 추가한다. 1부에서는 바꿀 수 없다
    RAISE EXCEPTION '% 행은 바꾸거나 지울 수 없습니다', TG_TABLE_NAME USING ERRCODE = '23514';
END $$;
CREATE TRIGGER tg_be2_guard_parse_body BEFORE INSERT OR UPDATE OR DELETE ON notice_document_parse_body
    FOR EACH ROW EXECUTE FUNCTION fn_be2_guard_parse_body();

CREATE FUNCTION fn_be2_guard_parse_block() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_txid bigint;
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NOT fn_be2_is_table_owner(TG_RELID) THEN
            RAISE EXCEPTION '% 쓰기는 fn_be2_store_parse_result로만 할 수 있습니다', TG_TABLE_NAME USING ERRCODE = '42501';
        END IF;
        SELECT created_txid INTO v_txid FROM notice_document_parse_result WHERE id = NEW.parse_result_id;
        IF v_txid IS DISTINCT FROM fn_be2_current_txid() THEN
            RAISE EXCEPTION '블록은 파싱 결과를 만든 트랜잭션에서만 추가할 수 있습니다(봉인)' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;
    RAISE EXCEPTION '% 행은 바꾸거나 지울 수 없습니다(불변)', TG_TABLE_NAME USING ERRCODE = '23514';
END $$;
CREATE TRIGGER tg_be2_guard_parse_block BEFORE INSERT OR UPDATE OR DELETE ON notice_parse_block
    FOR EACH ROW EXECUTE FUNCTION fn_be2_guard_parse_block();

CREATE FUNCTION fn_be2_guard_current_parse() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION '% 행은 지울 수 없습니다', TG_TABLE_NAME USING ERRCODE = '23514';
    END IF;
    IF NOT fn_be2_is_table_owner(TG_RELID) THEN
        RAISE EXCEPTION '% 쓰기는 fn_be2_apply_parse_selection으로만 할 수 있습니다', TG_TABLE_NAME USING ERRCODE = '42501';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER tg_be2_guard_current_parse BEFORE INSERT OR UPDATE OR DELETE ON notice_document_current_parse
    FOR EACH ROW EXECUTE FUNCTION fn_be2_guard_current_parse();

-- 009: 파싱 블록 행(span_key = "prs-…:blockId")만 보호한다. 다른 근거 행의 기존 쓰기는 바꾸지 않는다
CREATE FUNCTION fn_be2_guard_parse_evidence() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.span_key ~ '^prs-[0-9a-f]{32}:' THEN
            IF NOT fn_be2_is_table_owner(TG_RELID) THEN
                RAISE EXCEPTION '파싱 블록 근거는 fn_be2_store_parse_result로만 만들 수 있습니다' USING ERRCODE = '42501';
            END IF;
            IF NEW.content_hash IS DISTINCT FROM encode(sha256(convert_to(NEW.quote_text, 'UTF8')), 'hex') THEN
                RAISE EXCEPTION '파싱 블록 근거의 content_hash가 quote_text SHA-256과 다릅니다' USING ERRCODE = '23514';
            END IF;
        END IF;
        RETURN NEW;
    END IF;
    IF OLD.span_key !~ '^prs-[0-9a-f]{32}:' THEN
        RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
    END IF;
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION '파싱 블록 근거는 지울 수 없습니다(고정 근거 참조)' USING ERRCODE = '23514';
    END IF;
    IF NOT fn_be2_is_table_owner(TG_RELID) THEN
        RAISE EXCEPTION '파싱 블록 근거 가용성은 fn_be2_set_evidence_availability로만 바꿀 수 있습니다' USING ERRCODE = '42501';
    END IF;
    IF (NEW.id, NEW.document_id, NEW.document_section_id, NEW.span_key, NEW.quote_text, NEW.page_no, NEW.start_offset,
        NEW.end_offset, NEW.location_json, NEW.content_hash, NEW.created_at)
       IS DISTINCT FROM
       (OLD.id, OLD.document_id, OLD.document_section_id, OLD.span_key, OLD.quote_text, OLD.page_no, OLD.start_offset,
        OLD.end_offset, OLD.location_json, OLD.content_hash, OLD.created_at)
       OR NOT (OLD.availability_status = 'AVAILABLE' AND NEW.availability_status = 'SOURCE_DELETED') THEN
        RAISE EXCEPTION '파싱 블록 근거는 AVAILABLE → SOURCE_DELETED 전이만 할 수 있습니다' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER tg_be2_guard_parse_evidence BEFORE INSERT OR UPDATE OR DELETE ON evidence_span
    FOR EACH ROW EXECUTE FUNCTION fn_be2_guard_parse_evidence();

-- 006 extraction_status는 함수(fn_be2_apply_parse_selection·fn_be2_record_parse_outcome)만 바꾼다
CREATE FUNCTION fn_be2_guard_document_extraction() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
BEGIN
    IF NEW.extraction_status IS DISTINCT FROM OLD.extraction_status AND NOT fn_be2_is_table_owner(TG_RELID) THEN
        RAISE EXCEPTION '공고 문서 extraction_status는 파싱 결과 함수로만 바꿀 수 있습니다' USING ERRCODE = '42501';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER tg_be2_guard_document_extraction BEFORE UPDATE OF extraction_status ON document
    FOR EACH ROW EXECUTE FUNCTION fn_be2_guard_document_extraction();

-- 커밋 시점 봉인 검사: 연결표 행 수 = stored_block_count, 2.9 재계산 = stored_blocks_sha256
CREATE FUNCTION fn_be2_check_parse_result_seal() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_count integer;
    v_hash  text;
BEGIN
    SELECT count(*), encode(sha256(convert_to(coalesce(string_agg(
               b.block_id || chr(31) || b.block_index::text || chr(31) || b.block_kind || chr(31) || s.content_hash,
               chr(30) ORDER BY b.block_index), ''), 'UTF8')), 'hex')
      INTO v_count, v_hash
      FROM notice_parse_block b JOIN evidence_span s ON s.id = b.evidence_span_id
     WHERE b.parse_result_id = NEW.id;
    IF v_count <> NEW.stored_block_count THEN
        RAISE EXCEPTION '저장 블록 수(%)가 stored_block_count(%)와 다릅니다', v_count, NEW.stored_block_count
            USING ERRCODE = '23514';
    END IF;
    IF v_hash <> NEW.stored_blocks_sha256 THEN
        RAISE EXCEPTION '저장 블록 해시가 stored_blocks_sha256과 다릅니다' USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER tg_be2_check_parse_result_seal AFTER INSERT ON notice_document_parse_result
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION fn_be2_check_parse_result_seal();

-- ---------------------------------------------------------------- 제한된 쓰기 함수 4개(SECURITY DEFINER)

-- P·본문·009 블록·연결표 삽입. p_result: P 컬럼 값(앱 검증 끝난 값), p_blocks: [{span_id, block_index, source_order, block_id,
-- block_kind, text, page_no, location_json}] (빈 텍스트 블록 포함, 함수가 건너뜀)
CREATE FUNCTION fn_be2_store_parse_result(p_run_id uuid, p_result jsonb, p_blocks jsonb, p_body text) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_run     record;
    v_id      uuid := (p_result ->> 'id')::uuid;
    v_prs     text := p_result ->> 'parse_result_id';
    v_stored  integer;
    v_block   jsonb;
    v_text    text;
BEGIN
    SELECT id, document_id, opportunity_revision_id, ai_job_id, event_type, run_type, run_status
      INTO v_run FROM processing_run WHERE id = p_run_id FOR UPDATE;
    IF NOT FOUND OR v_run.event_type <> 'PROCESSING' OR v_run.run_type IS DISTINCT FROM 'DOCUMENT_PIPELINE'
       OR v_run.document_id IS NULL THEN
        RAISE EXCEPTION '파싱 시도(015)가 아닙니다: %', p_run_id USING ERRCODE = '23514';
    END IF;
    IF v_run.run_status <> 'PROCESSING' THEN
        RAISE EXCEPTION '진행 중인 파싱 시도가 아닙니다: % (%)', p_run_id, v_run.run_status USING ERRCODE = '23514';
    END IF;
    IF v_run.ai_job_id IS DISTINCT FROM p_result ->> 'ai_job_id' THEN
        RAISE EXCEPTION 'AI 작업 ID가 파싱 시도와 다릅니다' USING ERRCODE = '23514';
    END IF;
    IF jsonb_typeof(p_blocks) <> 'array' OR jsonb_array_length(p_blocks) <> (p_result ->> 'block_count')::integer THEN
        RAISE EXCEPTION '블록 수가 block_count와 다릅니다' USING ERRCODE = '23514';
    END IF;
    SELECT count(*) INTO v_stored FROM jsonb_array_elements(p_blocks) b WHERE btrim(coalesce(b ->> 'text', '')) <> '';

    INSERT INTO notice_document_parse_result (id, opportunity_revision_id, document_id, processing_run_id, ai_job_id,
        parse_result_id, document_area, input_format, input_file_sha256, coverage_reason_codes, missing_unit_count,
        ocr_status, ocr_reason, document_status, coverage_state, pipeline_version, parse_identity_sha256,
        result_content_sha256, response_body_sha256, block_count, stored_block_count, empty_block_count,
        blocks_sha256, stored_blocks_sha256, received_at)
    VALUES (v_id, v_run.opportunity_revision_id, v_run.document_id, v_run.id, v_run.ai_job_id, v_prs,
        p_result ->> 'document_area', p_result ->> 'input_format', p_result ->> 'input_file_sha256',
        ARRAY(SELECT jsonb_array_elements_text(coalesce(p_result -> 'coverage_reason_codes', '[]'::jsonb))),
        (p_result ->> 'missing_unit_count')::integer, p_result ->> 'ocr_status', p_result ->> 'ocr_reason',
        p_result ->> 'document_status', p_result ->> 'coverage_state', p_result ->> 'pipeline_version',
        p_result ->> 'parse_identity_sha256', p_result ->> 'result_content_sha256', p_result ->> 'response_body_sha256',
        (p_result ->> 'block_count')::integer, v_stored, (p_result ->> 'block_count')::integer - v_stored,
        p_result ->> 'blocks_sha256', p_result ->> 'stored_blocks_sha256', (p_result ->> 'received_at')::timestamptz);

    INSERT INTO notice_document_parse_body (parse_result_id, body_text) VALUES (v_id, p_body);

    FOR v_block IN SELECT value FROM jsonb_array_elements(p_blocks) LOOP
        v_text := v_block ->> 'text';
        CONTINUE WHEN btrim(coalesce(v_text, '')) = '';
        INSERT INTO evidence_span (id, document_id, span_key, quote_text, page_no, location_json, content_hash,
                                   availability_status)
        VALUES ((v_block ->> 'span_id')::uuid, v_run.document_id, v_prs || ':' || (v_block ->> 'block_id'), v_text,
                (v_block ->> 'page_no')::integer, v_block -> 'location_json',
                encode(sha256(convert_to(v_text, 'UTF8')), 'hex'), 'AVAILABLE');
        INSERT INTO notice_parse_block (parse_result_id, document_id, block_index, source_order, block_id, block_kind,
                                        evidence_span_id)
        VALUES (v_id, v_run.document_id, (v_block ->> 'block_index')::integer, (v_block ->> 'source_order')::integer,
                v_block ->> 'block_id', v_block ->> 'block_kind', (v_block ->> 'span_id')::uuid);
    END LOOP;
    RETURN v_id;
END $$;

-- 현재 P 선택(2.3)과 006 집계(2.6). 반환: FIRST·NEWER_GENERATION(바뀜), UNCHANGED·NOT_PROCESSED(안 바뀜)
CREATE FUNCTION fn_be2_apply_parse_selection(p_document_id uuid, p_parse_result_id uuid) RETURNS text
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_new      record;
    v_cur      record;
    v_reason   text;
    v_status   text;
BEGIN
    PERFORM 1 FROM document WHERE id = p_document_id FOR UPDATE;
    SELECT p.id, p.coverage_state, p.document_status, p.missing_unit_count, p.coverage_reason_codes, p.ocr_status,
           coalesce(r.started_at, r.created_at) AS generation, r.id AS run_id
      INTO v_new
      FROM notice_document_parse_result p JOIN processing_run r ON r.id = p.processing_run_id
     WHERE p.id = p_parse_result_id AND p.document_id = p_document_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION '그 문서의 파싱 결과가 아닙니다: %', p_parse_result_id USING ERRCODE = '23514';
    END IF;
    SELECT c.parse_result_id, c.request_generation, c.request_run_id, p.coverage_state
      INTO v_cur
      FROM notice_document_current_parse c JOIN notice_document_parse_result p ON p.id = c.parse_result_id
     WHERE c.document_id = p_document_id FOR UPDATE OF c;
    IF NOT FOUND THEN
        IF v_new.coverage_state = 'NOT_PROCESSED' THEN
            RETURN 'NOT_PROCESSED';
        END IF;
        v_reason := 'FIRST';
    ELSIF (v_new.generation, v_new.run_id) > (v_cur.request_generation, v_cur.request_run_id)
          AND fn_be2_coverage_rank(v_new.coverage_state) >= fn_be2_coverage_rank(v_cur.coverage_state) THEN
        v_reason := 'NEWER_GENERATION';
    ELSE
        RETURN 'UNCHANGED';
    END IF;
    INSERT INTO notice_document_current_parse (document_id, parse_result_id, request_generation, request_run_id,
                                               selected_at, selection_reason)
    VALUES (p_document_id, v_new.id, v_new.generation, v_new.run_id, CURRENT_TIMESTAMP, v_reason)
    ON CONFLICT (document_id) DO UPDATE SET parse_result_id = EXCLUDED.parse_result_id,
        request_generation = EXCLUDED.request_generation, request_run_id = EXCLUDED.request_run_id,
        selected_at = EXCLUDED.selected_at, selection_reason = EXCLUDED.selection_reason;
    -- 2.6: 완료 결과만 SUCCEEDED. NO_TEXT는 범위 안 누락·사유·OCR 미수행이 모두 없을 때만 완료
    v_status := CASE
        WHEN v_new.coverage_state = 'COMPLETE' AND v_new.missing_unit_count = 0
             AND (v_new.document_status = 'PARSED'
                  OR (v_new.document_status = 'NO_TEXT' AND cardinality(v_new.coverage_reason_codes) = 0
                      AND coalesce(v_new.ocr_status, '') <> 'NOT_ATTEMPTED'))
        THEN 'SUCCEEDED' ELSE 'PARTIAL' END;
    UPDATE document SET extraction_status = v_status WHERE id = p_document_id;
    RETURN v_reason;
END $$;

CREATE FUNCTION fn_be2_coverage_rank(p_state text) RETURNS integer
LANGUAGE sql IMMUTABLE AS $$
    SELECT CASE p_state WHEN 'COMPLETE' THEN 2 WHEN 'PARTIAL' THEN 1 ELSE 0 END
$$;

-- P 없이 끝난 파싱 시도: 현재 P가 없을 때만 006을 FAILED/UNSUPPORTED_FORMAT로(2.6 전이표)
CREATE FUNCTION fn_be2_record_parse_outcome(p_document_id uuid, p_run_id uuid, p_outcome text) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
BEGIN
    IF p_outcome NOT IN ('FAILED', 'UNSUPPORTED_FORMAT') THEN
        RAISE EXCEPTION '허용되지 않는 결과: %', p_outcome USING ERRCODE = '23514';
    END IF;
    PERFORM 1 FROM processing_run WHERE id = p_run_id AND document_id = p_document_id AND event_type = 'PROCESSING';
    IF NOT FOUND THEN
        RAISE EXCEPTION '그 문서의 파싱 시도가 아닙니다: %', p_run_id USING ERRCODE = '23514';
    END IF;
    PERFORM 1 FROM document WHERE id = p_document_id FOR UPDATE;
    IF EXISTS (SELECT 1 FROM notice_document_current_parse WHERE document_id = p_document_id) THEN
        RETURN false;
    END IF;
    UPDATE document SET extraction_status = p_outcome WHERE id = p_document_id;
    RETURN true;
END $$;

-- 009 가용성: AVAILABLE → SOURCE_DELETED만(BLOCKED·되돌림 없음, 은찬님 11-05)
CREATE FUNCTION fn_be2_set_evidence_availability(p_span_id uuid, p_status text, p_reason text) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
BEGIN
    IF p_status <> 'SOURCE_DELETED' THEN
        RAISE EXCEPTION '허용되지 않는 가용성 전이: %', p_status USING ERRCODE = '23514';
    END IF;
    IF p_reason IS NULL OR btrim(p_reason) = '' THEN
        RAISE EXCEPTION '사유가 필요합니다' USING ERRCODE = '23514';
    END IF;
    UPDATE evidence_span SET availability_status = 'SOURCE_DELETED'
     WHERE id = p_span_id AND availability_status = 'AVAILABLE';
    RETURN FOUND;
END $$;

-- ---------------------------------------------------------------- 권한(DB-01: 마이그레이션에 역할 이름을 고정하지 않는다)

-- 앱 역할 권한 정리: 공통 grants를 다시 실행한 뒤에도 인프라가 이 함수를 부르면 파싱 저장 객체의 직접 DML이 남지 않는다.
-- 앱 역할 = 테이블 소유자가 아닌 실행 역할. 소유 역할에 쓰면 함수 경로까지 막히므로 거절한다.
CREATE FUNCTION fn_be2_restrict_parse_privileges(p_role name) RETURNS void
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_table   text;
    v_columns text;
BEGIN
    IF p_role = pg_get_userbyid((SELECT relowner FROM pg_class WHERE oid = 'notice_document_parse_result'::regclass)) THEN
        RAISE EXCEPTION '소유 역할에는 적용하지 않습니다: %', p_role;
    END IF;
    FOREACH v_table IN ARRAY ARRAY['notice_document_parse_result', 'notice_document_parse_body', 'notice_parse_block',
                                   'notice_document_current_parse'] LOOP
        EXECUTE format('REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON %I FROM %I', v_table, p_role);
        EXECUTE format('GRANT SELECT ON %I TO %I', v_table, p_role);
    END LOOP;
    -- 009: 앱은 읽기만(파싱 블록 삽입·가용성은 함수). 다른 근거 행의 앱 쓰기 경로는 현재 없다
    EXECUTE format('REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON evidence_span FROM %I', p_role);
    -- 006: extraction_status만 막고 나머지 컬럼 UPDATE는 유지(테이블 UPDATE가 있으면 컬럼 회수가 듣지 않으므로 다시 나눠 준다)
    SELECT string_agg(quote_ident(column_name), ', ' ORDER BY ordinal_position) INTO v_columns
      FROM information_schema.columns
     WHERE table_schema = (SELECT n.nspname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                           WHERE c.oid = 'document'::regclass)
       AND table_name = 'document' AND column_name <> 'extraction_status';
    EXECUTE format('REVOKE UPDATE ON document FROM %I', p_role);
    EXECUTE format('GRANT UPDATE (%s) ON document TO %I', v_columns, p_role);
    EXECUTE format('GRANT EXECUTE ON FUNCTION fn_be2_store_parse_result(uuid, jsonb, jsonb, text), '
                   'fn_be2_apply_parse_selection(uuid, uuid), fn_be2_record_parse_outcome(uuid, uuid, text), '
                   'fn_be2_set_evidence_availability(uuid, text, text) TO %I', p_role);
END $$;

REVOKE ALL ON FUNCTION fn_be2_store_parse_result(uuid, jsonb, jsonb, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION fn_be2_apply_parse_selection(uuid, uuid) FROM PUBLIC;
REVOKE ALL ON FUNCTION fn_be2_record_parse_outcome(uuid, uuid, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION fn_be2_set_evidence_availability(uuid, text, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION fn_be2_restrict_parse_privileges(name) FROM PUBLIC;

-- DB-01 앱 역할이 이미 있는 환경이면 지금 적용한다(없으면 인프라가 grants 뒤 호출)
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'sai42_app')
       AND current_user <> 'sai42_app' THEN
        PERFORM fn_be2_restrict_parse_privileges('sai42_app');
    END IF;
END $$;

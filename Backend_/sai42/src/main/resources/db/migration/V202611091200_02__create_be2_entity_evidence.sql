-- 013 entity_evidence — 결과 세트(R) 항목과 근거(009) 연결 (ERD v4 013, BE3 은찬님 11-09 확인) + R 봉인 형식 버전 칸
--
-- - 도메인 값(11-09 확정): entity_type = REQUIREMENT(011)·ELIGIBILITY_RULE(010)·EVALUATION_CRITERION(012)·SUBMISSION_REQUIREMENT(106),
--   link_role = DIRECT(항목의 직접 근거)·EQUIVALENT(010 동등 근거, 같은 내용이 다른 곳에도 있음).
-- - ERD에 없는 result_set_id(NOT NULL)를 더한다. 다른 R 하위 행처럼 R이 OPEN일 때만 소유자 함수로 쓰고, 봉인 뒤 수정·삭제를 막는다
--   (봉인 뒤 근거가 바뀌면 BE3가 고정한 채택 묶음 해시와 실제 근거가 어긋남).
-- - 같은 연결 중복 금지: UNIQUE NULLS NOT DISTINCT (result_set_id, entity_type, entity_id, evidence_span_id, link_role).
-- - 다형 참조 검증: entity_type별 대상 행이 같은 R에 있어야 하고(같은 R이면 같은 공고 버전), json_item_id가 있으면 그 행의 item_id와 같아야 한다.
--   009의 문서도 같은 공고 버전이어야 한다.
-- - BE3 CandidateMapping.citationSpans(1단계 추출 인용 → 009)와는 출처가 달라 섞지 않는다(은찬님 11-09). BE3는 지금 013을 읽지 않는다.

CREATE DOMAIN d_entity_evidence_entity_type AS text
    CHECK (VALUE IN ('REQUIREMENT', 'ELIGIBILITY_RULE', 'EVALUATION_CRITERION', 'SUBMISSION_REQUIREMENT'));
CREATE DOMAIN d_entity_evidence_link_role AS text
    CHECK (VALUE IN ('DIRECT', 'EQUIVALENT'));

CREATE TABLE entity_evidence (
    id                      uuid                          NOT NULL,
    created_at              timestamptz                   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    opportunity_revision_id uuid                          NOT NULL,
    result_set_id           uuid                          NOT NULL,
    evidence_span_id        uuid                          NOT NULL,
    entity_type             d_entity_evidence_entity_type NOT NULL,
    entity_id               uuid                          NULL,
    json_item_id            text                          NULL,
    canonical_path          text                          NULL,
    link_role               d_entity_evidence_link_role   NOT NULL,
    explanation             text                          NULL,
    CONSTRAINT pk_entity_evidence PRIMARY KEY (id),
    CONSTRAINT ck_entity_evidence_target CHECK (num_nonnulls(entity_id, json_item_id) >= 1),
    CONSTRAINT uq_entity_evidence_link UNIQUE NULLS NOT DISTINCT
        (result_set_id, entity_type, entity_id, evidence_span_id, link_role),
    CONSTRAINT fk_entity_evidence_revision FOREIGN KEY (opportunity_revision_id)
        REFERENCES opportunity_revision (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_entity_evidence_result_set FOREIGN KEY (result_set_id, opportunity_revision_id)
        REFERENCES notice_result_set (id, opportunity_revision_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_entity_evidence_span FOREIGN KEY (evidence_span_id)
        REFERENCES evidence_span (id) ON DELETE RESTRICT ON UPDATE RESTRICT
);

CREATE INDEX ix_entity_evidence_target ON entity_evidence (opportunity_revision_id, entity_type, entity_id);
CREATE INDEX ix_entity_evidence_span ON entity_evidence (evidence_span_id);
CREATE INDEX ix_entity_evidence_result_set ON entity_evidence (result_set_id);

-- 연결 쓰기(SECURITY DEFINER): p_rows는 {id, evidence_span_id, entity_type, entity_id, json_item_id, canonical_path, link_role,
-- explanation} 객체 배열. result_set_id·opportunity_revision_id·created_at은 함수가 채운다. 기록한 행 수를 돌려준다
CREATE FUNCTION fn_be2_store_entity_evidence(p_result_set_id uuid, p_rows jsonb) RETURNS integer
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_set   record;
    v_row   jsonb;
    v_count integer := 0;
BEGIN
    SELECT id, opportunity_revision_id, set_status INTO v_set FROM notice_result_set WHERE id = p_result_set_id FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION '결과 세트가 없습니다: %', p_result_set_id USING ERRCODE = '23503';
    END IF;
    IF v_set.set_status <> 'OPEN' THEN
        RAISE EXCEPTION '결과 세트 %가 OPEN이 아닙니다', p_result_set_id USING ERRCODE = '55000';
    END IF;
    FOR v_row IN SELECT value FROM jsonb_array_elements(coalesce(p_rows, '[]'::jsonb)) LOOP
        INSERT INTO entity_evidence (id, opportunity_revision_id, result_set_id, evidence_span_id, entity_type, entity_id,
                                     json_item_id, canonical_path, link_role, explanation)
        VALUES ((v_row ->> 'id')::uuid, v_set.opportunity_revision_id, p_result_set_id,
                (v_row ->> 'evidence_span_id')::uuid, v_row ->> 'entity_type', (v_row ->> 'entity_id')::uuid,
                v_row ->> 'json_item_id', v_row ->> 'canonical_path', v_row ->> 'link_role', v_row ->> 'explanation');
        v_count := v_count + 1;
    END LOOP;
    RETURN v_count;
END $$;

-- 소유자 함수로만, R이 OPEN일 때만 INSERT. UPDATE·DELETE 금지. 대상 행·009 문서 소속 검사
CREATE FUNCTION fn_be2_entity_evidence_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_status   text;
    v_item     text;
    v_found    boolean;
    v_revision uuid;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION '근거 연결(013)은 바꾸거나 지울 수 없습니다' USING ERRCODE = '55000';
    END IF;
    IF NOT fn_be2_is_table_owner(TG_RELID) THEN
        RAISE EXCEPTION '근거 연결(013) 쓰기는 함수로만 할 수 있습니다' USING ERRCODE = '42501';
    END IF;
    SELECT set_status INTO v_status FROM notice_result_set WHERE id = NEW.result_set_id FOR SHARE;
    IF v_status IS DISTINCT FROM 'OPEN' THEN
        RAISE EXCEPTION '근거 연결(013): 결과 세트 %가 OPEN이 아닙니다', NEW.result_set_id USING ERRCODE = '55000';
    END IF;
    IF NEW.entity_id IS NULL THEN
        RAISE EXCEPTION '근거 연결(013): 결과 세트 항목 연결은 entity_id가 필요합니다' USING ERRCODE = '23514';
    END IF;
    EXECUTE format('SELECT true, item_id FROM %I WHERE id = $1 AND result_set_id = $2',
        CASE NEW.entity_type
            WHEN 'REQUIREMENT' THEN 'requirement'
            WHEN 'ELIGIBILITY_RULE' THEN 'eligibility_rule'
            WHEN 'EVALUATION_CRITERION' THEN 'evaluation_criterion'
            WHEN 'SUBMISSION_REQUIREMENT' THEN 'submission_requirements'
        END)
        INTO v_found, v_item USING NEW.entity_id, NEW.result_set_id;
    IF v_found IS NOT TRUE THEN
        RAISE EXCEPTION '근거 연결(013): % %가 결과 세트 %에 없습니다', NEW.entity_type, NEW.entity_id, NEW.result_set_id
            USING ERRCODE = '23503';
    END IF;
    IF NEW.json_item_id IS NOT NULL AND NEW.json_item_id IS DISTINCT FROM v_item THEN
        RAISE EXCEPTION '근거 연결(013): json_item_id %가 대상 행 item_id %와 다릅니다', NEW.json_item_id, v_item
            USING ERRCODE = '23514';
    END IF;
    SELECT d.opportunity_revision_id INTO v_revision
    FROM evidence_span s JOIN document d ON d.id = s.document_id WHERE s.id = NEW.evidence_span_id;
    IF v_revision IS DISTINCT FROM NEW.opportunity_revision_id THEN
        RAISE EXCEPTION '근거 연결(013): 근거 %의 문서가 같은 공고 버전이 아닙니다', NEW.evidence_span_id USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER tg_be2_guard_entity_evidence BEFORE INSERT OR UPDATE OR DELETE ON entity_evidence
    FOR EACH ROW EXECUTE FUNCTION fn_be2_entity_evidence_guard();

-- ---------------------------------------------------------------- R 봉인 형식 버전 (은찬님 11-09 리뷰 2번)
-- 봉인 해시 형식이 바뀌어(010·012·106 고정 null 칸, 013 evidenceLinks) 같은 R이라도 해시가 달라지므로 형식 이름을 R에 남긴다.
-- NULL = 이 칸 도입 전에 봉인된 R(형식 notice-result-set-seal/v1 또는 BE2 정규화기 등 다른 처리기 해시). 그 해시는 그대로 소비한다.
-- 새 AI 구조화 R은 notice-result-set-seal/v2로 봉인한다. 2인자 봉인 함수는 형식 칸을 비운 채 그대로 둔다(기존 호출 호환).
ALTER TABLE notice_result_set
    ADD COLUMN seal_schema_version text NULL
        CONSTRAINT ck_notice_result_set_seal_schema CHECK (seal_schema_version IS NULL OR btrim(seal_schema_version) <> '');

-- 형식 칸은 R이 OPEN일 때 쓰고 같은 TX에서 봉인한다(봉인 뒤 R 행은 바꿀 수 없음). 같은 해시·같은 형식이면 ALREADY_SEALED
CREATE FUNCTION fn_be2_seal_result_set(p_result_set_id uuid, p_content_hash text, p_seal_schema_version text) RETURNS text
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_set record;
BEGIN
    IF p_seal_schema_version IS NULL OR btrim(p_seal_schema_version) = '' THEN
        RAISE EXCEPTION '봉인 형식이 비었습니다' USING ERRCODE = '22023';
    END IF;
    SELECT id, set_status, content_hash, seal_schema_version INTO v_set
    FROM notice_result_set WHERE id = p_result_set_id FOR UPDATE;
    IF FOUND AND v_set.set_status = 'SEALED' AND v_set.content_hash = p_content_hash
       AND v_set.seal_schema_version IS DISTINCT FROM p_seal_schema_version THEN
        RAISE EXCEPTION '결과 세트 %는 다른 봉인 형식(%)으로 봉인되어 있습니다', p_result_set_id,
            coalesce(v_set.seal_schema_version, 'NULL') USING ERRCODE = '55000';
    END IF;
    IF FOUND AND v_set.set_status = 'OPEN' THEN
        UPDATE notice_result_set SET seal_schema_version = p_seal_schema_version WHERE id = p_result_set_id;
    END IF;
    RETURN fn_be2_seal_result_set(p_result_set_id, p_content_hash);
END $$;

-- S2가 채택하는 AI 구조화 R은 v2 봉인본만(은찬님 11-09 리뷰): v2 이전 봉인본은 013 근거 대조 전이라 새 채택에 쓰지 않는다.
-- 그 R의 해시·행은 그대로 둔다(기존 봉인본 보존). BE2 정규화기 등 다른 처리기 R은 지금처럼 봉인만 확인한다.
CREATE OR REPLACE FUNCTION fn_be2_review_input_sealed_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_set record;
BEGIN
    SELECT set_status, processor_kind, seal_schema_version INTO v_set FROM notice_result_set WHERE id = NEW.result_set_id;
    IF NOT FOUND OR v_set.set_status <> 'SEALED' THEN
        RAISE EXCEPTION '검토가 채택하는 결과 세트 %는 봉인돼 있어야 합니다', NEW.result_set_id USING ERRCODE = '23514';
    END IF;
    IF v_set.processor_kind = 'AI_STRUCTURING'
       AND v_set.seal_schema_version IS DISTINCT FROM 'notice-result-set-seal/v2' THEN
        RAISE EXCEPTION '검토가 채택하는 AI 구조화 결과 세트 %는 봉인 형식 v2(근거 대조 후)여야 합니다', NEW.result_set_id
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;

-- ---------------------------------------------------------------- 권한(은찬님 !303 리뷰, DB-01: 마이그레이션에 역할 이름을 고정하지 않는다)
-- SECURITY DEFINER 쓰기 함수는 PUBLIC 실행을 회수한다. 스키마 접근만 있는 역할이 테이블 쓰기 권한 없이 OPEN R에 013을 넣거나
-- 봉인하지 못하게 한다. 실제 호출 역할(앱 역할)에는 아래 정리 함수로만 EXECUTE를 준다(파싱 저장 함수와 같은 방식).
REVOKE ALL ON FUNCTION fn_be2_store_entity_evidence(uuid, jsonb) FROM PUBLIC;
REVOKE ALL ON FUNCTION fn_be2_seal_result_set(uuid, text, text) FROM PUBLIC;

-- 앱 역할 권한 정리: 공통 grants를 다시 실행한 뒤에도 인프라가 이 함수를 부르면 013 직접 DML이 남지 않고 함수 실행만 된다.
-- 앱 역할 = 테이블 소유자가 아닌 실행 역할. 소유 역할에 쓰면 함수 경로까지 막히므로 거절한다.
CREATE FUNCTION fn_be2_restrict_entity_evidence_privileges(p_role name) RETURNS void
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
BEGIN
    IF p_role = pg_get_userbyid((SELECT relowner FROM pg_class WHERE oid = 'entity_evidence'::regclass)) THEN
        RAISE EXCEPTION '소유 역할에는 적용하지 않습니다: %', p_role;
    END IF;
    EXECUTE format('REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON entity_evidence FROM %I', p_role);
    EXECUTE format('GRANT SELECT ON entity_evidence TO %I', p_role);
    EXECUTE format('GRANT EXECUTE ON FUNCTION fn_be2_store_entity_evidence(uuid, jsonb), '
                   'fn_be2_seal_result_set(uuid, text, text) TO %I', p_role);
END $$;
REVOKE ALL ON FUNCTION fn_be2_restrict_entity_evidence_privileges(name) FROM PUBLIC;

-- DB-01 앱 역할이 이미 있는 환경이면 지금 적용한다(없으면 인프라가 grants 뒤 호출)
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'sai42_app')
       AND current_user <> 'sai42_app' THEN
        PERFORM fn_be2_restrict_entity_evidence_privileges('sai42_app');
    END IF;
END $$;

-- DB-03 2부 M2·M3 (BE3 은찬님 11-06 확정 B6·B7, 초안 2.2 전환 1단계)
--
-- M2 — 010 eligibility_rule·012 evaluation_criterion·106 submission_requirements를 결과 세트(R)에 붙인다(전환 1단계).
-- - result_set_id는 NULL 허용으로 추가한다. 기존 행(R 도입 전)은 NULL로 남고 기존 보호(버전 단위 UNIQUE 등)를 그대로 쓴다.
--   NOT NULL·세트 기준 부모 FK(3단계)는 운영 기존 행 처리 뒤 별도 마이그레이션.
-- - 세트에 속한 행(result_set_id 있음)은 R 하위 행과 같은 규칙: 소유자 함수로만 쓰고, 부모 R이 OPEN일 때만, 삭제 금지.
-- - 108 submission_requirement_id(106 단일 FK)와 BE3 102·104 FK는 그대로 둔다(항목 id 불변, 묶음 소속은 서비스가 확인).
--
-- M3 — 009 evidence_span 전체를 같은 규칙으로 보호한다(B6: 비파싱 009도 파싱 근거와 같은 불변성·참조 보호).
-- - 지금 운영에서 009를 만드는 경로는 파싱 함수뿐이다(비파싱 행 0건 전제). INSERT는 소유자만, content_hash = sha256(quote_text),
--   UPDATE는 AVAILABLE → SOURCE_DELETED만, DELETE 금지. 정정은 새 근거로 남긴다.

-- ---------------------------------------------------------------- M2
ALTER TABLE eligibility_rule        ADD COLUMN result_set_id uuid NULL;
ALTER TABLE evaluation_criterion    ADD COLUMN result_set_id uuid NULL;
ALTER TABLE submission_requirements ADD COLUMN result_set_id uuid NULL;

ALTER TABLE submission_requirements
    ADD CONSTRAINT uq_submission_requirements_id_revision UNIQUE (id, opportunity_revision_id);

ALTER TABLE eligibility_rule
    ADD CONSTRAINT uq_eligibility_rule_set_item UNIQUE (result_set_id, item_id),
    ADD CONSTRAINT uq_eligibility_rule_id_set UNIQUE (id, result_set_id),
    ADD CONSTRAINT fk_eligibility_rule_result_set FOREIGN KEY (result_set_id, opportunity_revision_id)
        REFERENCES notice_result_set (id, opportunity_revision_id) ON DELETE RESTRICT ON UPDATE RESTRICT;
ALTER TABLE evaluation_criterion
    ADD CONSTRAINT uq_evaluation_criterion_set_item UNIQUE (result_set_id, item_id),
    ADD CONSTRAINT uq_evaluation_criterion_id_set UNIQUE (id, result_set_id),
    ADD CONSTRAINT fk_evaluation_criterion_result_set FOREIGN KEY (result_set_id, opportunity_revision_id)
        REFERENCES notice_result_set (id, opportunity_revision_id) ON DELETE RESTRICT ON UPDATE RESTRICT;
ALTER TABLE submission_requirements
    ADD CONSTRAINT uq_submission_requirements_set_item UNIQUE (result_set_id, item_id),
    ADD CONSTRAINT uq_submission_requirements_id_set UNIQUE (id, result_set_id),
    ADD CONSTRAINT fk_submission_requirements_result_set FOREIGN KEY (result_set_id, opportunity_revision_id)
        REFERENCES notice_result_set (id, opportunity_revision_id) ON DELETE RESTRICT ON UPDATE RESTRICT;

CREATE INDEX ix_eligibility_rule_result_set ON eligibility_rule (result_set_id) WHERE result_set_id IS NOT NULL;
CREATE INDEX ix_evaluation_criterion_result_set ON evaluation_criterion (result_set_id) WHERE result_set_id IS NOT NULL;
CREATE INDEX ix_submission_requirements_result_set ON submission_requirements (result_set_id)
    WHERE result_set_id IS NOT NULL;

-- 버전 단위 UNIQUE(opportunity_revision_id, item_id)는 세트에 속하지 않은 기존 행에만 둔다(한 버전에 R이 여럿일 수 있음, B2와 같은 이유).
-- 원래 제약은 이름 없이 만들어져 자동 이름이라 정의로 찾아 지운다. 운영 코드에 이 UNIQUE를 ON CONFLICT로 쓰는 곳은 없다.
DO $$
DECLARE
    v_table text;
    v_name  text;
BEGIN
    FOREACH v_table IN ARRAY ARRAY['eligibility_rule', 'evaluation_criterion', 'submission_requirements'] LOOP
        SELECT c.conname INTO v_name FROM pg_constraint c
        WHERE c.conrelid = v_table::regclass AND c.contype = 'u'
          AND pg_get_constraintdef(c.oid) = 'UNIQUE (opportunity_revision_id, item_id)';
        IF v_name IS NULL THEN
            RAISE EXCEPTION '% 버전 단위 UNIQUE를 찾지 못했습니다', v_table;
        END IF;
        EXECUTE format('ALTER TABLE %I DROP CONSTRAINT %I', v_table, v_name);
    END LOOP;
END $$;
CREATE UNIQUE INDEX uqx_eligibility_rule_legacy_item ON eligibility_rule (opportunity_revision_id, item_id)
    WHERE result_set_id IS NULL;
CREATE UNIQUE INDEX uqx_evaluation_criterion_legacy_item ON evaluation_criterion (opportunity_revision_id, item_id)
    WHERE result_set_id IS NULL;
CREATE UNIQUE INDEX uqx_submission_requirements_legacy_item ON submission_requirements (opportunity_revision_id, item_id)
    WHERE result_set_id IS NULL;

-- 결과 세트 항목 쓰기(SECURITY DEFINER): p_table은 010·012·106 중 하나, p_rows는 그 테이블 컬럼 이름의 JSON 객체 배열
-- (id 필수, 부모가 먼저). result_set_id·opportunity_revision_id·created_at은 함수가 채운다. 기록한 행 수를 돌려준다
CREATE FUNCTION fn_be2_store_result_set_rows(p_result_set_id uuid, p_table text, p_rows jsonb) RETURNS integer
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_set   record;
    v_row   jsonb;
    v_count integer := 0;
BEGIN
    IF p_table NOT IN ('eligibility_rule', 'evaluation_criterion', 'submission_requirements') THEN
        RAISE EXCEPTION '결과 세트 항목 테이블이 아닙니다: %', p_table USING ERRCODE = '22023';
    END IF;
    SELECT id, opportunity_revision_id, set_status INTO v_set FROM notice_result_set WHERE id = p_result_set_id FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION '결과 세트가 없습니다: %', p_result_set_id USING ERRCODE = '23503';
    END IF;
    IF v_set.set_status <> 'OPEN' THEN
        RAISE EXCEPTION '결과 세트 %가 OPEN이 아닙니다', p_result_set_id USING ERRCODE = '55000';
    END IF;
    FOR v_row IN SELECT value FROM jsonb_array_elements(coalesce(p_rows, '[]'::jsonb)) LOOP
        v_row := v_row || jsonb_build_object('result_set_id', p_result_set_id,
            'opportunity_revision_id', v_set.opportunity_revision_id, 'created_at', clock_timestamp());
        EXECUTE format('INSERT INTO %I SELECT * FROM jsonb_populate_record(NULL::%I, $1)', p_table, p_table) USING v_row;
        v_count := v_count + 1;
    END LOOP;
    RETURN v_count;
END $$;

-- 세트에 속한 행만 보호. 기존(result_set_id NULL) 행은 그대로 둔다(전환 1단계). 세트 소속은 붙이거나 떼거나 바꿀 수 없다
CREATE FUNCTION fn_be2_result_set_item_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_status text;
BEGIN
    IF TG_OP = 'UPDATE' AND NEW.result_set_id IS DISTINCT FROM OLD.result_set_id THEN
        RAISE EXCEPTION '%: result_set_id는 바꿀 수 없습니다', TG_TABLE_NAME USING ERRCODE = '55000';
    END IF;
    IF (CASE WHEN TG_OP = 'DELETE' THEN OLD.result_set_id ELSE NEW.result_set_id END) IS NULL THEN
        RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
    END IF;
    IF NOT fn_be2_is_table_owner(TG_RELID) THEN
        RAISE EXCEPTION '% 결과 세트 항목 쓰기는 함수로만 할 수 있습니다', TG_TABLE_NAME USING ERRCODE = '42501';
    END IF;
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION '% 결과 세트 항목은 지울 수 없습니다', TG_TABLE_NAME USING ERRCODE = '55000';
    END IF;
    SELECT set_status INTO v_status FROM notice_result_set WHERE id = NEW.result_set_id FOR SHARE;
    IF v_status IS DISTINCT FROM 'OPEN' THEN
        RAISE EXCEPTION '%: 결과 세트 %가 OPEN이 아닙니다', TG_TABLE_NAME, NEW.result_set_id USING ERRCODE = '55000';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER tg_be2_guard_eligibility_rule_set BEFORE INSERT OR UPDATE OR DELETE ON eligibility_rule
    FOR EACH ROW EXECUTE FUNCTION fn_be2_result_set_item_guard();
CREATE TRIGGER tg_be2_guard_evaluation_criterion_set BEFORE INSERT OR UPDATE OR DELETE ON evaluation_criterion
    FOR EACH ROW EXECUTE FUNCTION fn_be2_result_set_item_guard();
CREATE TRIGGER tg_be2_guard_submission_requirements_set BEFORE INSERT OR UPDATE OR DELETE ON submission_requirements
    FOR EACH ROW EXECUTE FUNCTION fn_be2_result_set_item_guard();

-- ---------------------------------------------------------------- M3
-- 함수 이름·트리거는 그대로 두고 본문만 바꾼다(접두어 분기 제거)
CREATE OR REPLACE FUNCTION fn_be2_guard_parse_evidence() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION '근거(009)는 지울 수 없습니다(고정 근거 참조). 정정은 새 근거로 남깁니다' USING ERRCODE = '23514';
    END IF;
    IF NOT fn_be2_is_table_owner(TG_RELID) THEN
        RAISE EXCEPTION '근거(009)는 소유자 함수로만 쓸 수 있습니다' USING ERRCODE = '42501';
    END IF;
    IF TG_OP = 'INSERT' THEN
        IF NEW.content_hash IS DISTINCT FROM encode(sha256(convert_to(NEW.quote_text, 'UTF8')), 'hex') THEN
            RAISE EXCEPTION '근거의 content_hash가 quote_text SHA-256과 다릅니다' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;
    IF (NEW.id, NEW.document_id, NEW.document_section_id, NEW.span_key, NEW.quote_text, NEW.page_no, NEW.start_offset,
        NEW.end_offset, NEW.location_json, NEW.content_hash, NEW.created_at)
       IS DISTINCT FROM
       (OLD.id, OLD.document_id, OLD.document_section_id, OLD.span_key, OLD.quote_text, OLD.page_no, OLD.start_offset,
        OLD.end_offset, OLD.location_json, OLD.content_hash, OLD.created_at)
       OR NOT (OLD.availability_status = 'AVAILABLE' AND NEW.availability_status = 'SOURCE_DELETED') THEN
        RAISE EXCEPTION '근거(009)는 AVAILABLE → SOURCE_DELETED 전이만 할 수 있습니다' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;

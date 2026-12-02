-- 011 requirement.requiredness·required_condition, 106 submission_requirements.required_condition
-- (구조화 매핑표 11-06 정정·건우님 의견, BE3 은찬님 11-06 수용)
--
-- - requiredness: MANDATORY(기대 집합·정상 0 분모 포함) · OPTIONAL(입력 포함·분모 제외) · CONDITIONAL(조건 원문 필수,
--   BE3는 조건을 판정하지 않고 조건부로 표시) · UNKNOWN(필수 아님·검수 대상). 기존 행·AI가 값을 주기 전은 UNKNOWN.
--   is_mandatory는 그대로 두며 MANDATORY일 때만 true로 쓴다(저장기 규칙).
-- - CONDITIONAL인데 조건 원문이 없으면 거절한다(BE3 요청).
-- - 106 required_condition: "공동수급 시 제출"처럼 조건 충족 시 필수인 서류의 조건 원문. is_required = true와 함께 쓴다.
-- - R 봉인 해시는 앱이 계산해 넘기므로(fn_be2_seal_result_set) 칸 추가가 기존 봉인에 영향을 주지 않는다.
-- - 011 저장 함수(fn_be2_store_result_set_items)는 칸을 직접 나열하므로 같은 시그니처로 다시 정의한다(권한·소유 유지).
-- - 번호: 건우님 !101(V202611071300_01) 다음. !101이 먼저 backend에 들어간 뒤 병합한다.

CREATE DOMAIN d_requirement_requiredness AS text
    CHECK (VALUE IN ('MANDATORY', 'OPTIONAL', 'CONDITIONAL', 'UNKNOWN'));

ALTER TABLE requirement
    ADD COLUMN requiredness       d_requirement_requiredness NOT NULL DEFAULT 'UNKNOWN',
    ADD COLUMN required_condition text NULL,
    ADD CONSTRAINT ck_requirement_conditional_condition
        CHECK (requiredness <> 'CONDITIONAL' OR (required_condition IS NOT NULL AND btrim(required_condition) <> '')),
    ADD CONSTRAINT ck_requirement_condition_only_conditional
        CHECK (required_condition IS NULL OR requiredness = 'CONDITIONAL');

ALTER TABLE submission_requirements
    ADD COLUMN required_condition text NULL,
    ADD CONSTRAINT ck_submission_requirements_condition
        CHECK (required_condition IS NULL OR (btrim(required_condition) <> '' AND is_required));

CREATE OR REPLACE FUNCTION fn_be2_store_result_set_items(p_result_set_id uuid, p_outcomes jsonb, p_areas jsonb,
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
            requirement_order, requirement_type, title, description, is_mandatory, canonical_path,
            requiredness, required_condition)
        VALUES ((v_item ->> 'id')::uuid, v_set.opportunity_revision_id, p_result_set_id, (v_item ->> 'parent_id')::uuid,
            v_item ->> 'item_id', (v_item ->> 'order')::integer, v_item ->> 'type', v_item ->> 'title',
            v_item ->> 'description', (v_item ->> 'is_mandatory')::boolean, v_item ->> 'canonical_path',
            coalesce(v_item ->> 'requiredness', 'UNKNOWN'), v_item ->> 'required_condition');
        v_count := v_count + 1;
    END LOOP;
    RETURN v_count;
END $$;

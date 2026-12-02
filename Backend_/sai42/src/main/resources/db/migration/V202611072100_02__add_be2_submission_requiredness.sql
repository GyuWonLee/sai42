-- 106 submission_requirements.requiredness (Jira 203, 건우님 11-07 합의안)
--
-- - 값은 011 requirement와 같은 도메인(d_requirement_requiredness)을 쓴다. 의미(건우님 11-07):
--   MANDATORY 적용 대상에게 필수 · OPTIONAL 선택 제출 · CONDITIONAL 명시된 조건을 충족하면 필수 · UNKNOWN 필수 여부 미확정.
-- - required_condition은 AI appliesWhen 원문. CONDITIONAL은 조건 원문 필수, 조건부 선택은 OPTIONAL + 조건 원문으로 보존한다
--   (조건이 있다는 이유만으로 CONDITIONAL로 바꾸지 않음). MANDATORY·UNKNOWN에는 조건 원문을 두지 않는다. 이전 제약(조건은 is_required일 때만)은 대체한다.
-- - is_required는 호환용으로 남기고 requiredness와 맞춘다: MANDATORY·CONDITIONAL이면 true, OPTIONAL·UNKNOWN이면 false.
--   (FE 계약: 조건부 필수는 required=true + requiredCondition. 소비 코드의 판단 기준은 requiredness)
-- - 기존 행(조건 원문을 먼저 확인): 조건 원문 있음 → CONDITIONAL(이전 제약상 조건 원문은 is_required = true 행에만 있었다),
--   is_required → MANDATORY, 나머지 → UNKNOWN(boolean false는 "선택"인지 "모름"인지 알 수 없음).
--   결과 세트 소속 행은 보호 트리거가 UPDATE를 막으므로 채우는 동안만 끈다(같은 칸 값에서 유도, 다른 칸은 바꾸지 않음).
-- - 결과 세트 쓰기 함수(fn_be2_store_result_set_rows)는 jsonb_populate_record라 빠진 칸이 DEFAULT가 아니라 NULL이 된다.
--   106 행에 requiredness가 없으면 UNKNOWN을 넣도록 본문만 바꾼다(시그니처·권한·소유 유지).

ALTER TABLE submission_requirements
    ADD COLUMN requiredness d_requirement_requiredness NOT NULL DEFAULT 'UNKNOWN';

ALTER TABLE submission_requirements DISABLE TRIGGER tg_be2_guard_submission_requirements_set;
UPDATE submission_requirements
SET requiredness = CASE WHEN required_condition IS NOT NULL THEN 'CONDITIONAL'
                        WHEN is_required THEN 'MANDATORY'
                        ELSE 'UNKNOWN' END;
ALTER TABLE submission_requirements ENABLE TRIGGER tg_be2_guard_submission_requirements_set;

ALTER TABLE submission_requirements
    DROP CONSTRAINT ck_submission_requirements_condition,
    ADD CONSTRAINT ck_submission_requirements_conditional_condition
        CHECK (requiredness <> 'CONDITIONAL' OR (required_condition IS NOT NULL AND btrim(required_condition) <> '')),
    ADD CONSTRAINT ck_submission_requirements_condition_allowed
        CHECK (required_condition IS NULL
            OR (btrim(required_condition) <> '' AND requiredness IN ('CONDITIONAL', 'OPTIONAL'))),
    ADD CONSTRAINT ck_submission_requirements_required_matches
        CHECK (is_required = (requiredness IN ('MANDATORY', 'CONDITIONAL')));

CREATE OR REPLACE FUNCTION fn_be2_store_result_set_rows(p_result_set_id uuid, p_table text, p_rows jsonb) RETURNS integer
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
        IF p_table = 'submission_requirements' AND v_row ->> 'requiredness' IS NULL THEN
            v_row := v_row || jsonb_build_object('requiredness', 'UNKNOWN');
        END IF;
        v_row := v_row || jsonb_build_object('result_set_id', p_result_set_id,
            'opportunity_revision_id', v_set.opportunity_revision_id, 'created_at', clock_timestamp());
        EXECUTE format('INSERT INTO %I SELECT * FROM jsonb_populate_record(NULL::%I, $1)', p_table, p_table) USING v_row;
        v_count := v_count + 1;
    END LOOP;
    RETURN v_count;
END $$;

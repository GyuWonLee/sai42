-- BE2 — 공고 한 줄 요약(ERD 162 notice_result_summary) + R 봉인 형식 v3
--
-- 합의: BE3 은찬님 11-11 회신(새 표·R과 1:1·봉인 해시 포함·봉인 v3, 옛 R v2는 요약 없음), AI 건우님 11-11 회신(summary.text 앞뒤 공백 제거 뒤
-- 100자 이내·한 줄 미보장·humanReview 보존), FE 성익님 11-11(노출 못 하면 null, AI 초안 표시는 FE).
-- - AI 구조화 FINAL 응답의 summary를 R(결과 세트)과 1:1로 남긴다. 요약이 없거나 실패해도 상태 행을 남긴다(NOT_GENERATED·FAILED 등).
-- - R 하위 표와 같은 보호: 쓰기는 SECURITY DEFINER 함수로만, 부모 R이 OPEN일 때만(봉인 뒤 수정 불가), 삭제 금지(fn_be2_result_set_child_guard).
-- - 요약 행은 R 항목과 같은 트랜잭션에서 봉인 전에 넣고, 봉인 해시(notice-result-set-seal/v3)에 넣는다.
-- - S2 채택 검사는 AI 구조화 R의 봉인 형식으로 v2·v3를 함께 받는다(v2는 요약 없는 R).
-- - 공개 조건(현재 채택 OVERVIEW·AI_DRAFT·품질 BLOCKED 아님 등)은 조회 쪽이 판단한다. 이 표는 AI 값을 그대로 둔다.

CREATE TABLE notice_result_summary (
    id                      uuid        NOT NULL,
    created_at              timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    result_set_id           uuid        NOT NULL,
    opportunity_revision_id uuid        NOT NULL,
    -- AI 값 그대로(AI_DRAFT / INVALID / NOT_GENERATED / NOT_EXECUTED / FAILED). 새 값이 와도 R 저장을 막지 않게 목록으로 막지 않는다
    summary_status          text        NOT NULL CHECK (btrim(summary_status) <> ''),
    -- AI_DRAFT일 때만 값. 앞뒤 공백을 뺀 문장, 100자 이내(글자 수, AI 계약)
    summary_text            text        NULL,
    source_unit_keys_json   jsonb       NOT NULL CHECK (jsonb_typeof(source_unit_keys_json) = 'array'),
    -- AI humanReview(지금 PENDING). 자동 채택은 사람 검수 완료가 아니다
    human_review            text        NOT NULL CHECK (btrim(human_review) <> ''),
    CONSTRAINT pk_notice_result_summary PRIMARY KEY (id),
    CONSTRAINT uq_notice_result_summary_set UNIQUE (result_set_id),
    CONSTRAINT fk_notice_result_summary_set FOREIGN KEY (result_set_id)
        REFERENCES notice_result_set (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_notice_result_summary_revision FOREIGN KEY (opportunity_revision_id)
        REFERENCES opportunity_revision (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT ck_notice_result_summary_text CHECK (summary_text IS NULL
        OR (summary_status = 'AI_DRAFT' AND summary_text = btrim(summary_text) AND summary_text <> ''
            AND char_length(summary_text) <= 100))
);
CREATE INDEX ix_notice_result_summary_revision ON notice_result_summary (opportunity_revision_id);

CREATE TRIGGER tg_be2_guard_result_summary BEFORE INSERT OR UPDATE OR DELETE ON notice_result_summary
    FOR EACH ROW EXECUTE FUNCTION fn_be2_result_set_child_guard();

-- 요약 저장(R이 OPEN일 때, 한 번). p_summary: {id, summary_status, summary_text, source_unit_keys, human_review}
CREATE FUNCTION fn_be2_store_result_summary(p_result_set_id uuid, p_summary jsonb) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_set record;
    v_id  uuid;
BEGIN
    SELECT id, opportunity_revision_id, set_status INTO v_set FROM notice_result_set WHERE id = p_result_set_id FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION '결과 세트가 없습니다: %', p_result_set_id USING ERRCODE = '23503';
    END IF;
    IF v_set.set_status <> 'OPEN' THEN
        RAISE EXCEPTION '결과 세트 %가 OPEN이 아닙니다', p_result_set_id USING ERRCODE = '55000';
    END IF;
    INSERT INTO notice_result_summary (id, result_set_id, opportunity_revision_id, summary_status, summary_text,
                                       source_unit_keys_json, human_review)
    VALUES ((p_summary ->> 'id')::uuid, p_result_set_id, v_set.opportunity_revision_id, p_summary ->> 'summary_status',
            p_summary ->> 'summary_text', coalesce(p_summary -> 'source_unit_keys', '[]'::jsonb), p_summary ->> 'human_review')
    RETURNING id INTO v_id;
    RETURN v_id;
END $$;

-- S2가 채택하는 AI 구조화 R: v2(요약 없음) 또는 v3(요약 포함) 봉인본. v2 이전 봉인본은 그대로 막는다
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
       AND v_set.seal_schema_version IS DISTINCT FROM 'notice-result-set-seal/v2'
       AND v_set.seal_schema_version IS DISTINCT FROM 'notice-result-set-seal/v3' THEN
        RAISE EXCEPTION '검토가 채택하는 AI 구조화 결과 세트 %는 봉인 형식 v2·v3(근거 대조 후)여야 합니다', NEW.result_set_id
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;

-- 권한: 다른 R 쓰기 함수와 같이 PUBLIC에서 회수하고 앱 역할에만 준다(V202611111100_02와 같은 방식, 서버 권한 스크립트 변경 없음).
-- 표 직접 쓰기는 보호 트리거가 소유자 확인으로 막는다.
REVOKE ALL ON FUNCTION fn_be2_store_result_summary(uuid, jsonb) FROM PUBLIC;
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'sai42_app') AND current_user <> 'sai42_app' THEN
        GRANT EXECUTE ON FUNCTION fn_be2_store_result_summary(uuid, jsonb) TO sai42_app;
    END IF;
END $$;

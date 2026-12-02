-- S2 채택 검사를 모든 R의 봉인 형식 필수로 넓힌다 (BE3 은찬님 합의 ①, 2026-11-12)
--
-- 배경: BE3 입력 해시 봉투(be3-fixed-input/v1)는 채택 R마다 {resultSetId, sealSchemaVersion, sealHash}를 싣고 sealSchemaVersion이 필수다.
--       지금 S2 검사는 AI 구조화 R만 봉인 형식(v2·v3)을 요구해, 형식 없이 봉인된 다른 R(정규화기 등)이 채택되면 봉투가 보류된다.
-- 조치: 채택하는 R은 처리기와 관계없이 봉인 형식이 있어야 한다. AI 구조화 R은 지금처럼 v2·v3만.
--       BE2 정규화기 R의 봉인 형식 이름은 'notice-result-set-seal/be2-normalizer-v1'(앱 NoticeResultSetStore.seal 2인자 기본값, BE3 공유 11-12).
-- 운영 영향: 운영 채택 R은 모두 AI 구조화 R(v2·v3)이라 바뀌는 것이 없다. 이미 만든 채택 행은 다시 검사하지 않는다(INSERT 트리거).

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
    IF v_set.seal_schema_version IS NULL OR btrim(v_set.seal_schema_version) = '' THEN
        RAISE EXCEPTION '검토가 채택하는 결과 세트 %는 봉인 형식이 있어야 합니다(BE3 입력 해시 봉투 필수 값)', NEW.result_set_id
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;

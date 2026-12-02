-- BE2 OCR 미검증 쪽 사람 확인(2026-11-14).
-- OCR로 읽은 쪽은 AI가 OCR_TEXT_UNVERIFIED로 missingUnits에 남겨 문서가 최대 PARTIAL이다(docs/ai/ocr.md). 지금까지는 사람이
-- 확인을 기록할 경로가 없어 그런 문서가 있는 공고는 입력 선택에서 영구 보류(DOCUMENT_PARSE_PARTIAL)됐다.
-- 운영자가 쪽 단위로 확인한 기록을 그 파싱 결과에 묶어 남기고, 남은 누락이 모두 OCR_TEXT_UNVERIFIED이며 모두 확인됐을 때만
-- 그 파싱 결과를 완전히 읽은 것으로 인정한다. 다른 누락 사유는 확인으로 덮지 않는다. 새 파싱 결과에는 확인이 이월되지 않는다.
-- 확인 기록은 추가만 되며 바꾸거나 지울 수 없다. 앱 역할은 조회와 확인 함수 실행만 한다.

CREATE TABLE notice_parse_unit_confirmation (
    id               uuid        NOT NULL DEFAULT gen_random_uuid(),
    parse_result_id  uuid        NOT NULL,
    document_id      uuid        NOT NULL,
    unit             text        NOT NULL CHECK (unit ~ '^page:[1-9][0-9]{0,4}$'),
    reason_code      text        NOT NULL CHECK (reason_code = 'OCR_TEXT_UNVERIFIED'),
    confirmed_by     uuid        NOT NULL,
    note             text        NOT NULL CHECK (char_length(btrim(note)) BETWEEN 1 AND 1000),
    confirmed_at     timestamptz NOT NULL DEFAULT statement_timestamp(),
    CONSTRAINT pk_notice_parse_unit_confirmation PRIMARY KEY (id),
    CONSTRAINT uq_npuc_parse_unit UNIQUE (parse_result_id, unit),
    CONSTRAINT fk_npuc_parse FOREIGN KEY (parse_result_id, document_id)
        REFERENCES notice_document_parse_result (id, document_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);

CREATE FUNCTION fn_be2_guard_ocr_unit_confirmation() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
BEGIN
    RAISE EXCEPTION 'OCR 쪽 확인 기록은 바꾸거나 지울 수 없습니다' USING ERRCODE = '42501';
END $$;
CREATE TRIGGER tg_be2_guard_ocr_unit_confirmation BEFORE UPDATE OR DELETE ON notice_parse_unit_confirmation
    FOR EACH ROW EXECUTE FUNCTION fn_be2_guard_ocr_unit_confirmation();

-- 그 파싱 결과의 누락이 전부 OCR_TEXT_UNVERIFIED이고 모든 누락 쪽에 사람 확인이 있으면 true. 본문이 지워졌거나 모양이 틀리면 false.
-- 값싼 열 조건과 확인 건수를 먼저 본다(확인이 없으면 본문을 읽지 않는다). 본문 변환·배열 오류는 보류(false)로 닫고 위로 던지지 않는다.
CREATE FUNCTION fn_be2_parse_ocr_confirmed(p_parse_result_id uuid) RETURNS boolean
LANGUAGE plpgsql STABLE SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_missing integer;
    v_cov     jsonb;
BEGIN
    SELECT p.missing_unit_count INTO v_missing
      FROM notice_document_parse_result p
     WHERE p.id = p_parse_result_id AND p.coverage_state = 'PARTIAL' AND p.document_status IN ('PARSED', 'PARTIAL')
       AND p.coverage_reason_codes = ARRAY['OCR_TEXT_UNVERIFIED']::text[] AND p.missing_unit_count > 0;
    IF NOT FOUND THEN
        RETURN false;
    END IF;
    IF (SELECT count(*) FROM notice_parse_unit_confirmation c WHERE c.parse_result_id = p_parse_result_id) < v_missing THEN
        RETURN false;
    END IF;
    BEGIN
        SELECT (b.body_text::jsonb) #> '{parsedDocument,coverage}' INTO v_cov
          FROM notice_document_parse_body b WHERE b.parse_result_id = p_parse_result_id AND b.purged_at IS NULL;
    EXCEPTION WHEN others THEN
        RETURN false;
    END;
    IF v_cov IS NULL OR jsonb_typeof(v_cov -> 'missingUnits') IS DISTINCT FROM 'array'
       OR jsonb_typeof(v_cov -> 'reasons') IS DISTINCT FROM 'array'
       OR jsonb_array_length(v_cov -> 'missingUnits') <> v_missing THEN
        RETURN false;
    END IF;
    IF EXISTS (SELECT 1 FROM jsonb_array_elements(v_cov -> 'reasons') r
               WHERE jsonb_typeof(r) IS DISTINCT FROM 'object' OR r ->> 'code' IS DISTINCT FROM 'OCR_TEXT_UNVERIFIED'
                  OR jsonb_typeof(r -> 'units') IS DISTINCT FROM 'array') THEN
        RETURN false;
    END IF;
    -- 누락 단위마다 OCR 사유 목록에 있고 확인 기록이 있어야 한다.
    RETURN NOT EXISTS (
        SELECT 1 FROM jsonb_array_elements(v_cov -> 'missingUnits') u
         WHERE jsonb_typeof(u) IS DISTINCT FROM 'string'
            OR NOT EXISTS (SELECT 1 FROM jsonb_array_elements(v_cov -> 'reasons') r WHERE (r -> 'units') ? (u #>> '{}'))
            OR NOT EXISTS (SELECT 1 FROM notice_parse_unit_confirmation c
                           WHERE c.parse_result_id = p_parse_result_id AND c.unit = u #>> '{}'));
END $$;

-- 운영자 확인 1건 기록. 앱이 운영자 권한을 먼저 확인한다. 반환: UNIT_CONFIRMED, ALREADY_CONFIRMED, DOCUMENT_CONFIRMED.
-- 마지막 쪽이 확인되면 006 extraction_status를 PARTIAL에서 SUCCEEDED로 바꾼다(파싱 결과 함수만 바꾸는 기존 규칙과 같은 소유 함수 경로).
CREATE FUNCTION fn_be2_confirm_ocr_unit(p_document_id uuid, p_parse_result_id uuid, p_unit text, p_operator_id uuid,
                                        p_note text) RETURNS text
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_cov      jsonb;
    v_inserted integer;
BEGIN
    IF p_document_id IS NULL OR p_parse_result_id IS NULL OR p_unit IS NULL OR p_operator_id IS NULL THEN
        RAISE EXCEPTION 'OCR 쪽 확인 입력이 비었습니다' USING ERRCODE = '23514';
    END IF;
    PERFORM 1 FROM document WHERE id = p_document_id FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION '공고 문서가 없습니다: %', p_document_id USING ERRCODE = '23514';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM notice_document_current_parse c
                   WHERE c.document_id = p_document_id AND c.parse_result_id = p_parse_result_id) THEN
        RAISE EXCEPTION '문서의 현재 파싱 결과가 아닙니다' USING ERRCODE = '23514';
    END IF;
    BEGIN
        SELECT (b.body_text::jsonb) #> '{parsedDocument,coverage}' INTO v_cov
          FROM notice_document_parse_result p
          JOIN notice_document_parse_body b ON b.parse_result_id = p.id AND b.purged_at IS NULL
         WHERE p.id = p_parse_result_id AND p.document_id = p_document_id AND p.coverage_state = 'PARTIAL'
           AND p.coverage_reason_codes = ARRAY['OCR_TEXT_UNVERIFIED']::text[];
    EXCEPTION WHEN others THEN
        RAISE EXCEPTION '파싱 결과 본문을 읽을 수 없습니다' USING ERRCODE = '23514';
    END;
    IF v_cov IS NULL THEN
        RAISE EXCEPTION 'OCR 미검증만 남은 부분 파싱 결과가 아닙니다' USING ERRCODE = '23514';
    END IF;
    IF jsonb_typeof(v_cov -> 'missingUnits') IS DISTINCT FROM 'array' OR jsonb_typeof(v_cov -> 'reasons') IS DISTINCT FROM 'array'
       OR NOT ((v_cov -> 'missingUnits') ? p_unit)
       OR NOT EXISTS (SELECT 1 FROM jsonb_array_elements(v_cov -> 'reasons') r
                      WHERE r ->> 'code' = 'OCR_TEXT_UNVERIFIED' AND jsonb_typeof(r -> 'units') = 'array' AND (r -> 'units') ? p_unit)
       OR EXISTS (SELECT 1 FROM jsonb_array_elements(v_cov -> 'reasons') r
                  WHERE r ->> 'code' IS DISTINCT FROM 'OCR_TEXT_UNVERIFIED') THEN
        RAISE EXCEPTION 'OCR 미검증 누락 쪽이 아닙니다: %', p_unit USING ERRCODE = '23514';
    END IF;
    INSERT INTO notice_parse_unit_confirmation (parse_result_id, document_id, unit, reason_code, confirmed_by, note)
    VALUES (p_parse_result_id, p_document_id, p_unit, 'OCR_TEXT_UNVERIFIED', p_operator_id, p_note)
    ON CONFLICT (parse_result_id, unit) DO NOTHING;
    GET DIAGNOSTICS v_inserted = ROW_COUNT;
    IF fn_be2_parse_ocr_confirmed(p_parse_result_id) THEN
        UPDATE document SET extraction_status = 'SUCCEEDED' WHERE id = p_document_id AND extraction_status = 'PARTIAL';
        RETURN 'DOCUMENT_CONFIRMED';
    END IF;
    RETURN CASE WHEN v_inserted = 1 THEN 'UNIT_CONFIRMED' ELSE 'ALREADY_CONFIRMED' END;
END $$;

-- 앱 역할 권한: 확인 기록은 조회만, 쓰기는 확인 함수로만. 공통 grants 뒤 인프라가 다시 부른다(after-migration-grants.sql).
CREATE FUNCTION fn_be2_restrict_ocr_confirmation_privileges(p_role name) RETURNS void
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
BEGIN
    IF p_role = pg_get_userbyid((SELECT relowner FROM pg_class WHERE oid = 'notice_parse_unit_confirmation'::regclass)) THEN
        RAISE EXCEPTION '소유 역할에는 적용하지 않습니다: %', p_role;
    END IF;
    EXECUTE format('REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON notice_parse_unit_confirmation FROM %I', p_role);
    EXECUTE format('GRANT SELECT ON notice_parse_unit_confirmation TO %I', p_role);
    EXECUTE format('GRANT EXECUTE ON FUNCTION fn_be2_confirm_ocr_unit(uuid, uuid, text, uuid, text), '
                   'fn_be2_parse_ocr_confirmed(uuid) TO %I', p_role);
END $$;

REVOKE ALL ON FUNCTION fn_be2_confirm_ocr_unit(uuid, uuid, text, uuid, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION fn_be2_parse_ocr_confirmed(uuid) FROM PUBLIC;
REVOKE ALL ON FUNCTION fn_be2_restrict_ocr_confirmation_privileges(name) FROM PUBLIC;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'sai42_app')
       AND current_user <> 'sai42_app' THEN
        PERFORM fn_be2_restrict_ocr_confirmation_privileges('sai42_app');
    END IF;
END $$;

-- 056 프로필 근거 고정 본문과 확정 뒤 변경 거절(BE3 분석 입력 고정, ERD tg_profile_children_frozen).
--
-- 1) canonical_text: evidence_hash에 넣은 문자열 그대로(field + 줄바꿈 + scope JSON + 줄바꿈 + value JSON).
--    BE3는 sha256(canonical_text) = evidence_hash로 다시 확인한다. 055는 출처(관측·보완)마다 한 행을 다시 쓰므로
--    같은 관측을 다른 field가 쓰면 056 해시의 field가 055에 저장된 field와 다를 수 있어 056에 따로 남긴다.
--    기존 행은 055 값으로 다시 만들어 해시가 맞으면 넣고, 아니면 그 버전의 프로필 값(054) field로 다시 맞춰 본다.
--    그래도 맞지 않으면 NULL(검증할 수 없는 옛 근거)이다.
-- 2) 054·056은 고치거나 지우지 않는다(UPDATE·DELETE 거절). 확정은 DRAFT 버전에 넣은 뒤 FINALIZED로 바꾸고,
--    다른 팀 테스트가 확정 버전에 근거를 넣어 만들기도 해서 INSERT는 막지 않는다.

ALTER TABLE company_profile_revision_evidence ADD COLUMN canonical_text text NULL;

-- 055 값으로 다시 만든 문자열이 해시와 맞는 행
UPDATE company_profile_revision_evidence re
SET canonical_text = c.text
FROM (SELECT re2.id,
             concat_ws(E'\n', e.structured_value_json ->> 'field', (e.structured_value_json -> 'scope')::text,
                       (e.structured_value_json -> 'value')::text) AS text
      FROM company_profile_revision_evidence re2
      JOIN company_evidence e ON e.id = re2.company_evidence_id) c
WHERE re.id = c.id
  AND encode(sha256(convert_to(c.text, 'UTF8')), 'hex') = re.evidence_hash;

-- 다른 field가 같은 관측을 쓴 행: 그 버전의 프로필 값 field로 다시 맞춘다
UPDATE company_profile_revision_evidence re
SET canonical_text = m.text
FROM (SELECT DISTINCT ON (re2.id) re2.id,
             concat_ws(E'\n', v.field_code, (e.structured_value_json -> 'scope')::text,
                       (e.structured_value_json -> 'value')::text) AS text
      FROM company_profile_revision_evidence re2
      JOIN company_evidence e ON e.id = re2.company_evidence_id
      JOIN company_profile_revision_values v ON v.company_profile_revision_id = re2.company_profile_revision_id
      WHERE re2.canonical_text IS NULL
        AND encode(sha256(convert_to(concat_ws(E'\n', v.field_code, (e.structured_value_json -> 'scope')::text,
                                               (e.structured_value_json -> 'value')::text), 'UTF8')), 'hex')
            = re2.evidence_hash
      ORDER BY re2.id, v.field_code) m
WHERE re.id = m.id;

DO
$$
DECLARE
    unmatched bigint;
BEGIN
    SELECT count(*) INTO unmatched FROM company_profile_revision_evidence WHERE canonical_text IS NULL;
    IF unmatched > 0 THEN
        RAISE NOTICE 'company_profile_revision_evidence: % rows without canonical_text (hash input not recoverable)',
            unmatched;
    END IF;
END
$$;

ALTER TABLE company_profile_revision_evidence ADD CONSTRAINT ck_profile_rev_evidence_canonical_hash
    CHECK (canonical_text IS NULL OR encode(sha256(convert_to(canonical_text, 'UTF8')), 'hex') = evidence_hash);

CREATE TRIGGER tg_profile_revision_evidence_append_only
    BEFORE UPDATE OR DELETE ON company_profile_revision_evidence
    FOR EACH ROW EXECUTE FUNCTION fn_be1_append_only();

CREATE TRIGGER tg_profile_revision_values_append_only
    BEFORE UPDATE OR DELETE ON company_profile_revision_values
    FOR EACH ROW EXECUTE FUNCTION fn_be1_append_only();

-- BE3 원문 추출 모드(11-17, A안): LLM_RECOMMEND_USE_PARSED_DATA=false이면 BE2 채택 구조화 데이터 대신 공고 첨부 원문을 GMS가 공고 버전마다
-- 한 번 읽어 평가 항목·자격 규칙·과업·인용을 뽑고(notice_llm_extractions), 그 결과로 분석 고정 입력을 만든다. 표는 이 하나만 더한다.
-- 1) notice_llm_extractions: 공고 버전(신청 단위면 부모 공고 버전)·첨부 문서 묶음·모델·프롬프트마다 추출 1행. SUCCEEDED 행은 바꿀 수 없다.
-- 2) 통합 뷰 v_be3_eligibility_rule·v_be3_evaluation_criterion·v_be3_requirement: BE2 010·012·011 행과 SUCCEEDED 추출 항목을 같은 모양으로 합친다.
--    추출 항목 ID는 BE3가 추출 해시와 순번으로 정한 UUID라 BE2 행과 겹치지 않는다.
-- 3) 102·103·104 → BE2 표 외래키를 지운다. 대신 결과 가드·최종화가 통합 뷰로 "분석한 공고 버전의 항목"인지 확인한다.
-- 4) 최종화 입력 검사: 고정 입력의 채택 묶음 ID가 공고 추출이면 추출 행(성공·같은 해시·같은 공고 버전)과 과업 집합으로 대조하고,
--    아니면 지금 검사(이름을 fn_be3_check_adopted_finalization_inputs로 바꿈) 그대로다.
-- 5) LLM 분석 가드: 자격 전용 원문 확인 결과의 허용 조건에 "공고 추출 입력(분석별 1단계 호출 없음)"을 더한다. 나머지는 V202611161900_03 그대로다.
-- true 모드(BE2 채택) 분석은 통합 뷰의 BE2 쪽만 읽으므로 판정이 바뀌지 않는다.

CREATE TABLE notice_llm_extractions (
    id                      uuid        NOT NULL PRIMARY KEY,
    created_at              timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at              timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    opportunity_revision_id uuid        NOT NULL REFERENCES opportunity_revision(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    documents_checksum      text        NOT NULL CHECK (documents_checksum ~ '^[0-9a-f]{64}$'),
    document_manifest_json  jsonb       NOT NULL CHECK (jsonb_typeof(document_manifest_json) = 'array'),
    provider                text        NOT NULL CHECK (btrim(provider) <> ''),
    model_version           text        NOT NULL CHECK (btrim(model_version) <> ''),
    prompt_version          text        NOT NULL CHECK (btrim(prompt_version) <> ''),
    prompt_checksum         text        NOT NULL CHECK (prompt_checksum ~ '^[0-9a-f]{64}$'),
    response_schema_version text        NOT NULL CHECK (btrim(response_schema_version) <> ''),
    extraction_status       text        NOT NULL CHECK (extraction_status IN ('CLAIMED', 'SUCCEEDED', 'REJECTED', 'FAILED')),
    attempt_no              integer     NOT NULL CHECK (attempt_no >= 1),
    request_id              uuid        NOT NULL UNIQUE,
    request_sha256          text        NULL CHECK (request_sha256 IS NULL OR request_sha256 ~ '^[0-9a-f]{64}$'),
    lease_owner             text        NULL,
    lease_until             timestamptz NULL,
    error_code              text        NULL CHECK (error_code IS NULL OR error_code ~ '^[A-Z][A-Z0-9_:.-]{0,119}$'),
    response_text           text        NULL,
    items_json              jsonb       NULL,
    items_checksum          text        NULL CHECK (items_checksum IS NULL OR items_checksum ~ '^[0-9a-f]{64}$'),
    completed_at            timestamptz NULL,
    UNIQUE (opportunity_revision_id, documents_checksum, model_version, prompt_version),
    CHECK ((extraction_status = 'SUCCEEDED') = (items_json IS NOT NULL AND items_checksum IS NOT NULL)),
    CHECK (items_json IS NULL OR (jsonb_typeof(items_json) = 'object'
        AND jsonb_typeof(items_json->'criteria') = 'array' AND jsonb_typeof(items_json->'eligibilityRules') = 'array'
        AND jsonb_typeof(items_json->'tasks') = 'array' AND jsonb_typeof(items_json->'citations') = 'array')),
    CHECK (extraction_status <> 'CLAIMED' OR (lease_owner IS NOT NULL AND lease_until IS NOT NULL)),
    CHECK (extraction_status NOT IN ('REJECTED', 'FAILED') OR error_code IS NOT NULL)
);
CREATE INDEX ix_notice_llm_extractions_revision ON notice_llm_extractions (opportunity_revision_id, extraction_status);

-- 성공한 추출은 분석 고정 입력이 가리키므로 바꾸거나 지울 수 없다. 그 밖의 상태는 재시도(점유)로 갱신한다.
CREATE FUNCTION fn_be3_notice_extraction_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        IF OLD.extraction_status = 'SUCCEEDED' THEN
            RAISE EXCEPTION 'Succeeded notice extraction is immutable' USING ERRCODE = '23514';
        END IF;
        RETURN OLD;
    END IF;
    IF TG_OP = 'UPDATE' THEN
        IF OLD.extraction_status = 'SUCCEEDED' THEN
            RAISE EXCEPTION 'Succeeded notice extraction is immutable' USING ERRCODE = '23514';
        END IF;
        IF (NEW.id, NEW.opportunity_revision_id, NEW.documents_checksum, NEW.model_version, NEW.prompt_version)
           IS DISTINCT FROM (OLD.id, OLD.opportunity_revision_id, OLD.documents_checksum, OLD.model_version, OLD.prompt_version) THEN
            RAISE EXCEPTION 'Notice extraction identity is immutable' USING ERRCODE = '23514';
        END IF;
        NEW.updated_at := statement_timestamp();
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER tg_be3_notice_extraction_guard BEFORE INSERT OR UPDATE OR DELETE ON notice_llm_extractions
FOR EACH ROW EXECUTE FUNCTION fn_be3_notice_extraction_guard();

-- 통합 항목 뷰. 추출 쪽은 SUCCEEDED 행만 보인다.
-- v_be3_* 세 뷰는 의도적으로 소유자 권한(security_invoker 아님)이다: 앱이 BE2 010·012·011과 추출 항목을 같은 모양으로 읽되 뷰가 고른
-- 열만 보게 한다. 기존 security_invoker 뷰(v_current_recommendation_detail 등)와 다르다(!608 인프라 리뷰).
CREATE VIEW v_be3_eligibility_rule AS
SELECT r.id, r.opportunity_revision_id, r.parent_rule_id, r.rule_kind::text AS rule_kind, r.logical_operator::text AS logical_operator,
       r.is_mandatory, r.rule_order, r.application_scope::text AS application_scope, r.predicate_json, 'BE2_010'::text AS source
FROM eligibility_rule r
UNION ALL
SELECT (e.value->>'id')::uuid, x.opportunity_revision_id, (e.value->>'parentId')::uuid, e.value->>'kind', e.value->>'logicalOperator',
       COALESCE((e.value->>'mandatory')::boolean, true), (e.value->>'order')::integer, COALESCE(e.value->>'applicationScope', 'UNKNOWN'),
       jsonb_strip_nulls(jsonb_build_object('comparison', e.value->'comparison', 'requiredValue', e.value->'requiredValue',
           'ruleType', e.value->'ruleType')),
       'BE3_NOTICE_EXTRACTION'::text
FROM notice_llm_extractions x CROSS JOIN LATERAL jsonb_array_elements(x.items_json->'eligibilityRules') e
WHERE x.extraction_status = 'SUCCEEDED';

CREATE VIEW v_be3_evaluation_criterion AS
SELECT c.id, c.opportunity_revision_id, c.official_points::numeric AS official_points, 'BE2_012'::text AS source
FROM evaluation_criterion c
UNION ALL
SELECT (e.value->>'id')::uuid, x.opportunity_revision_id, (e.value->>'points')::numeric, 'BE3_NOTICE_EXTRACTION'::text
FROM notice_llm_extractions x CROSS JOIN LATERAL jsonb_array_elements(x.items_json->'criteria') e
WHERE x.extraction_status = 'SUCCEEDED';

CREATE VIEW v_be3_requirement AS
SELECT q.id, q.opportunity_revision_id, 'BE2_011'::text AS source
FROM requirement q
UNION ALL
SELECT (e.value->>'id')::uuid, x.opportunity_revision_id, 'BE3_NOTICE_EXTRACTION'::text
FROM notice_llm_extractions x CROSS JOIN LATERAL jsonb_array_elements(x.items_json->'tasks') e
WHERE x.extraction_status = 'SUCCEEDED';

-- 102·103·104 결과 키는 BE2 행 또는 공고 추출 항목이다. 소속 확인은 결과 가드·최종화가 통합 뷰로 한다.
ALTER TABLE eligibility_results DROP CONSTRAINT fk_be3_102_eligibility_rule;
ALTER TABLE requirement_results DROP CONSTRAINT fk_be3_103_requirement;
ALTER TABLE evaluation_preparation_results DROP CONSTRAINT fk_be3_104_evaluation_criterion;

-- 분석 고정 입력의 채택 묶음이 이 분석 공고 버전의 성공한 공고 추출인지(포인터는 늘 1, 해시는 추출 항목 해시).
CREATE FUNCTION fn_be3_notice_extraction_input(revision uuid, fixed jsonb) RETURNS boolean
LANGUAGE sql STABLE SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
    SELECT COALESCE(EXISTS (
        SELECT FROM "${flyway:defaultSchema}".notice_llm_extractions x
        JOIN "${flyway:defaultSchema}".opportunity_revision n ON n.id = revision
        WHERE x.id::text = fixed#>>'{adoption,bundleId}' AND x.extraction_status = 'SUCCEEDED'
          AND x.items_checksum = fixed#>>'{adoption,contentHash}' AND fixed#>>'{adoption,pointerSeq}' = '1'
          AND x.opportunity_revision_id = COALESCE(n.parent_opportunity_revision_id, n.id)), false)
$$;

ALTER FUNCTION fn_be3_check_finalization_inputs(uuid) RENAME TO fn_be3_check_adopted_finalization_inputs;

-- 최종화 입력 검사 진입점: 공고 추출 입력이면 추출 행으로, 아니면 BE2 채택 검사(이름만 바뀐 V202611121600_03 본문)로 간다.
CREATE FUNCTION fn_be3_check_finalization_inputs(analysis uuid)
RETURNS void LANGUAGE plpgsql
SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE a record; fixed jsonb; area_status text; expected uuid[]; actual uuid[]; tasks jsonb;
BEGIN
    SELECT a0.fixed_input_json AS fixed, a0.opportunity_revision_id, a0.task_fit_summary, a0.task_fit_total_count,
           a0.task_fit_comparable_count, a0.primary_reason, a0.eligibility_summary
    INTO STRICT a FROM company_opportunity_analyses a0 WHERE a0.id = analysis;
    fixed := a.fixed;
    IF NOT EXISTS (SELECT FROM notice_llm_extractions x WHERE x.id::text = fixed#>>'{adoption,bundleId}') THEN
        PERFORM fn_be3_check_adopted_finalization_inputs(analysis);
        RETURN;
    END IF;
    -- 추출 행과 직렬화한다(성공 행은 가드로 바뀌지 않지만 같은 잠금 아래에서 다시 확인한다).
    PERFORM 1 FROM notice_llm_extractions x WHERE x.id::text = fixed#>>'{adoption,bundleId}' FOR SHARE;
    IF NOT fn_be3_notice_extraction_input(a.opportunity_revision_id, fixed) THEN
        RAISE EXCEPTION 'ADOPTION_NOT_CURRENT' USING ERRCODE = '23514';
    END IF;
    SELECT x.items_json->'tasks' INTO STRICT tasks FROM notice_llm_extractions x WHERE x.id::text = fixed#>>'{adoption,bundleId}';
    area_status := fixed#>>'{adoption,tasksArea,status}';
    IF area_status = 'EMPTY_CONFIRMED' THEN
        IF fixed#>>'{adoption,tasksArea,proofRef}' IS DISTINCT FROM fixed#>>'{adoption,bundleId}' OR jsonb_array_length(tasks) <> 0 THEN
            RAISE EXCEPTION 'EMPTY_PROOF_MISMATCH' USING ERRCODE = '23514';
        END IF;
        IF EXISTS (SELECT FROM requirement_results WHERE analysis_id = analysis) THEN
            RAISE EXCEPTION 'TASK_SET_MISMATCH' USING ERRCODE = '23514';
        END IF;
        IF a.task_fit_summary IS DISTINCT FROM 'UNDETERMINED' OR coalesce(a.task_fit_total_count, 0) <> 0
           OR coalesce(a.task_fit_comparable_count, 0) <> 0 OR a.primary_reason IS DISTINCT FROM 'NO_CORE_TASKS' THEN
            RAISE EXCEPTION 'EMPTY_TASK_RESULT_MISMATCH' USING ERRCODE = '23514';
        END IF;
        RETURN;
    ELSIF area_status IS DISTINCT FROM 'READY_DATA' THEN
        RAISE EXCEPTION 'TASK_AREA_NOT_READY' USING ERRCODE = '23514';
    END IF;
    IF a.primary_reason = 'NO_CORE_TASKS' THEN
        RAISE EXCEPTION 'EMPTY_TASK_RESULT_MISMATCH' USING ERRCODE = '23514';
    END IF;
    IF a.eligibility_summary = 'PARTICIPATION_RESTRICTED' AND NOT EXISTS (SELECT FROM requirement_results WHERE analysis_id = analysis) THEN
        IF a.task_fit_summary IS DISTINCT FROM 'UNDETERMINED' OR coalesce(a.task_fit_total_count, 0) <> 0
           OR coalesce(a.task_fit_comparable_count, 0) <> 0 THEN
            RAISE EXCEPTION 'RESTRICTED_TASK_RESULT_MISMATCH' USING ERRCODE = '23514';
        END IF;
        RETURN;
    END IF;
    SELECT coalesce(array_agg((t.value->>'id')::uuid ORDER BY (t.value->>'id')::uuid), ARRAY[]::uuid[]) INTO expected
    FROM jsonb_array_elements(tasks) t;
    SELECT coalesce(array_agg(rr.requirement_id ORDER BY rr.requirement_id), ARRAY[]::uuid[]) INTO actual
    FROM requirement_results rr WHERE rr.analysis_id = analysis;
    IF cardinality(expected) = 0 OR expected IS DISTINCT FROM actual THEN
        RAISE EXCEPTION 'TASK_SET_MISMATCH' USING ERRCODE = '23514';
    END IF;
END;
$$;

DO $$
DECLARE f record;
BEGIN
    FOR f IN SELECT p.oid,p.oid::regprocedure AS signature FROM pg_proc p
        WHERE p.pronamespace='${flyway:defaultSchema}'::regnamespace
          AND p.proname IN ('fn_be3_check_finalization_inputs','fn_be3_check_adopted_finalization_inputs') LOOP
        EXECUTE format('REVOKE ALL ON FUNCTION %s FROM PUBLIC',f.signature);
        IF EXISTS (SELECT FROM pg_roles WHERE rolname='sai42_app') THEN
            EXECUTE format('REVOKE ALL ON FUNCTION %s FROM sai42_app',f.signature);
            IF has_function_privilege('sai42_app',f.oid,'EXECUTE') THEN
                RAISE EXCEPTION 'Inactive BE3 function executable through role inheritance: %',f.signature USING ERRCODE='42501';
            END IF;
        END IF;
    END LOOP;
END $$;

-- 결과 가드: V202611102330_03 본문 그대로, 항목 소속 공고 버전만 통합 뷰에서 읽는다.
CREATE OR REPLACE FUNCTION "${flyway:defaultSchema}".fn_be3_result_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE parent "${flyway:defaultSchema}".company_opportunity_analyses%ROWTYPE; old_status text; related_revision uuid;
        related_analysis uuid; related_profile uuid; parent_revision uuid; content_columns text[];
BEGIN
    -- 11-10 기업 이탈 정리(BE1 217 #2): 정리 무효화와 같은 트랜잭션의 소유자 작업만 사유·근거 내용 칸을 정해진 값으로 비운다.
    content_columns:=CASE TG_TABLE_NAME
        WHEN 'eligibility_results' THEN ARRAY['reason_text','company_value_json']
        WHEN 'requirement_results' THEN ARRAY['reason_text','missing_information_json']
        WHEN 'evaluation_preparation_results' THEN ARRAY['reason_text','missing_information_json']
        WHEN 'analysis_evidence_links' THEN ARRAY['reason_text','citation_json']
        ELSE ARRAY['reason_text'] END;
    IF TG_OP='UPDATE' AND fn_be3_is_table_owner(TG_RELID)
       AND COALESCE(current_setting('sai42.be3_abandonment_purge',true),'')<>'' THEN
        IF EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_invalidations purge_event
               WHERE purge_event.id=NULLIF(current_setting('sai42.be3_abandonment_purge',true),'')::uuid
                 AND purge_event.reason='COMPANY_ABANDONED' AND purge_event.company_id=(SELECT p.company_id FROM "${flyway:defaultSchema}".company_opportunity_analyses a JOIN "${flyway:defaultSchema}".company_profile_revisions p ON p.id=a.company_profile_revision_id WHERE a.id=OLD.analysis_id))
           AND (to_jsonb(NEW)-content_columns) IS NOT DISTINCT FROM (to_jsonb(OLD)-content_columns)
           AND NEW.reason_text='CONTENT_PURGED'
           AND (to_jsonb(NEW)->'company_value_json' IS NULL OR to_jsonb(NEW)->'company_value_json'='null'::jsonb)
           AND (to_jsonb(NEW)->'citation_json' IS NULL OR to_jsonb(NEW)->'citation_json'='null'::jsonb)
           AND (to_jsonb(NEW)->'missing_information_json' IS NULL OR to_jsonb(NEW)->'missing_information_json'='[]'::jsonb) THEN
            RETURN NEW;
        END IF;
    END IF;
    IF TG_OP<>'INSERT' THEN
        SELECT analysis_status INTO old_status FROM "${flyway:defaultSchema}".company_opportunity_analyses WHERE id=OLD.analysis_id FOR SHARE;
        IF old_status='SUCCEEDED' THEN
            RAISE EXCEPTION 'Children of successful analysis are immutable' USING ERRCODE='23514';
        END IF;
        IF TG_OP='DELETE' THEN RETURN OLD; END IF;
        IF NEW.analysis_id<>OLD.analysis_id THEN
            RAISE EXCEPTION 'Analysis result cannot be reparented' USING ERRCODE='23514';
        END IF;
    END IF;
    SELECT * INTO STRICT parent FROM "${flyway:defaultSchema}".company_opportunity_analyses WHERE id=NEW.analysis_id FOR SHARE;
    IF parent.content_purged_at IS NOT NULL THEN
        RAISE EXCEPTION 'Results of a purged analysis cannot be written' USING ERRCODE='23514';
    END IF;
    IF parent.analysis_status='SUCCEEDED' THEN
        RAISE EXCEPTION 'Children of successful analysis are immutable' USING ERRCODE='23514';
    END IF;
    CASE TG_TABLE_NAME
      WHEN 'eligibility_results' THEN
        SELECT opportunity_revision_id INTO related_revision FROM "${flyway:defaultSchema}".v_be3_eligibility_rule WHERE id=NEW.eligibility_rule_id;
      WHEN 'requirement_results' THEN
        SELECT opportunity_revision_id INTO related_revision FROM "${flyway:defaultSchema}".v_be3_requirement WHERE id=NEW.requirement_id;
      WHEN 'evaluation_preparation_results' THEN
        SELECT opportunity_revision_id INTO related_revision FROM "${flyway:defaultSchema}".v_be3_evaluation_criterion WHERE id=NEW.evaluation_criterion_id;
      WHEN 'analysis_evidence_links' THEN
        IF NEW.eligibility_result_id IS NOT NULL THEN
            SELECT analysis_id INTO related_analysis FROM "${flyway:defaultSchema}".eligibility_results WHERE id=NEW.eligibility_result_id;
        ELSIF NEW.requirement_result_id IS NOT NULL THEN
            SELECT analysis_id INTO related_analysis FROM "${flyway:defaultSchema}".requirement_results WHERE id=NEW.requirement_result_id;
        ELSE
            SELECT analysis_id INTO related_analysis FROM "${flyway:defaultSchema}".evaluation_preparation_results WHERE id=NEW.evaluation_preparation_result_id;
        END IF;
        SELECT company_profile_revision_id INTO related_profile FROM "${flyway:defaultSchema}".company_profile_revision_evidence
        WHERE id=NEW.company_profile_revision_evidence_id;
        IF related_analysis IS DISTINCT FROM parent.id OR related_profile IS DISTINCT FROM parent.company_profile_revision_id THEN
            RAISE EXCEPTION 'Evidence/result belongs to another analysis/profile' USING ERRCODE='23514';
        END IF;
      ELSE NULL;
    END CASE;
    IF TG_TABLE_NAME IN ('eligibility_results','requirement_results','evaluation_preparation_results') THEN
        SELECT parent_opportunity_revision_id INTO parent_revision FROM "${flyway:defaultSchema}".opportunity_revision
        WHERE id=parent.opportunity_revision_id;
        IF related_revision IS NULL OR (related_revision<>parent.opportunity_revision_id
            AND related_revision IS DISTINCT FROM parent_revision) THEN
            RAISE EXCEPTION 'Result item belongs to another notice revision' USING ERRCODE='23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

-- 규칙 판정 재조합: V202611052108_03 본문 그대로, 규칙 트리만 통합 뷰에서 읽는다.
CREATE OR REPLACE FUNCTION fn_be3_rule_judgment(analysis uuid, rule uuid) RETURNS text
LANGUAGE plpgsql STABLE SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE node record; stored record; children text[]; composed text;
BEGIN
    SELECT r.rule_kind,r.logical_operator INTO STRICT node FROM "${flyway:defaultSchema}".v_be3_eligibility_rule r WHERE r.id=rule;
    SELECT e.judgment_status,e.is_not_applicable INTO stored FROM "${flyway:defaultSchema}".eligibility_results e
    WHERE e.analysis_id=analysis AND e.eligibility_rule_id=rule;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Eligibility result missing for rule %',rule USING ERRCODE='23514';
    END IF;
    IF stored.is_not_applicable THEN RETURN NULL; END IF;
    IF node.rule_kind<>'LOGICAL' THEN RETURN stored.judgment_status; END IF;
    SELECT array_agg(j ORDER BY c.rule_order,c.id) INTO children
    FROM (SELECT id,rule_order FROM "${flyway:defaultSchema}".v_be3_eligibility_rule WHERE parent_rule_id=rule) c
    CROSS JOIN LATERAL "${flyway:defaultSchema}".fn_be3_rule_judgment(analysis,c.id) j WHERE j IS NOT NULL;
    composed:="${flyway:defaultSchema}".fn_be3_combine_judgments(children,node.logical_operator);
    IF composed IS NULL THEN
        RAISE EXCEPTION 'Applicable logical group % has no applicable child',rule USING ERRCODE='23514';
    END IF;
    IF composed IS DISTINCT FROM stored.judgment_status THEN
        RAISE EXCEPTION 'Stored group judgment differs from recomposition for rule %',rule USING ERRCODE='23514';
    END IF;
    RETURN composed;
END;
$$;

-- LLM 분석 가드: V202611161900_03 본문 그대로, 자격 전용 원문 확인의 허용 입력에 공고 추출 입력만 더한다.
CREATE OR REPLACE FUNCTION fn_be3_llm_analysis_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE scoped_source_review boolean := false; adopted_source_review boolean := false; empty_source_review boolean := false; p "${flyway:defaultSchema}".analysis_llm_ledger%ROWTYPE; c "${flyway:defaultSchema}".analysis_llm_ledger%ROWTYPE;
BEGIN
    IF TG_OP='UPDATE' AND OLD.execution_manifest_checksum IS NOT NULL AND NEW.execution_manifest_checksum IS DISTINCT FROM OLD.execution_manifest_checksum THEN
        RAISE EXCEPTION 'LLM configuration cannot change' USING ERRCODE='23514'; END IF;
    IF TG_OP='UPDATE' AND NEW.adopted_plan_id IS DISTINCT FROM OLD.adopted_plan_id AND NOT "${flyway:defaultSchema}".fn_be3_is_table_owner(TG_RELID) THEN
        RAISE EXCEPTION 'Only finalization adopts plans' USING ERRCODE='42501'; END IF;
    -- 11-10 기업 이탈 정리: 채택 결과 비우기는 101 가드가 정리 무효화 조건을 검사한다. 계획·설정 지문은 그대로여야 한다.
    IF TG_OP='UPDATE' AND NEW.content_purged_at IS NOT NULL AND OLD.content_purged_at IS NULL
       AND "${flyway:defaultSchema}".fn_be3_is_table_owner(TG_RELID)
       AND (NEW.adopted_plan_id,NEW.execution_manifest_checksum) IS NOT DISTINCT FROM (OLD.adopted_plan_id,OLD.execution_manifest_checksum)
       AND NEW.model_output_json IS NULL AND NEW.recommendation_reason IS NULL THEN
        RETURN NEW;
    END IF;
    -- Invalidation must still work after CALL purge; adopted data stays immutable.
    IF TG_OP='UPDATE' AND OLD.analysis_status='SUCCEEDED' THEN
        IF (NEW.adopted_plan_id,NEW.model_output_json,NEW.execution_manifest_checksum,NEW.recommendation_reason) IS DISTINCT FROM
           (OLD.adopted_plan_id,OLD.model_output_json,OLD.execution_manifest_checksum,OLD.recommendation_reason) THEN
            RAISE EXCEPTION 'Adopted result is immutable' USING ERRCODE='23514'; END IF;
        RETURN NEW;
    END IF;
    IF NEW.execution_manifest_checksum IS NOT NULL AND NEW.analysis_status='SUCCEEDED' THEN
        IF NOT "${flyway:defaultSchema}".fn_be3_is_table_owner(TG_RELID) OR "${flyway:defaultSchema}".fn_check_model_output_json(NEW.model_output_json) IS DISTINCT FROM true THEN
            RAISE EXCEPTION 'LLM success requires trusted finalization/output' USING ERRCODE='42501'; END IF;
        SELECT * INTO p FROM "${flyway:defaultSchema}".analysis_llm_ledger WHERE id=(NEW.model_output_json->>'planRowId')::uuid;
        -- 기준 0건 예외만 허용한다. 원문 확인 판정과 원장 지문 검사는 유지한다.
        empty_source_review := COALESCE(NEW.model_output_json->>'result_kind'='NOT_SCORED'
            AND (NEW.eligibility_summary='SOURCE_REVIEW_REQUIRED'
                OR (NEW.eligibility_summary='PARTICIPATION_RESTRICTED'
                    AND EXISTS(SELECT FROM analysis_filter_results f WHERE f.analysis_id=NEW.id AND f.application_status='EXCLUDED')))
            AND p.plan_json#>>'{eligibility,summary}'='SOURCE_REVIEW_REQUIRED'
            AND p.plan_json->>'status'='BLOCKED'
            AND p.plan_json->'officialItems'='[]'::jsonb
            AND p.plan_json->'bonusItems'='[]'::jsonb
            AND p.plan_json->'deferredItems'='[]'::jsonb
            AND NOT EXISTS(SELECT FROM jsonb_array_elements_text(NEW.target_item_ids_json) t(id)
                JOIN "${flyway:defaultSchema}".evaluation_criterion ec ON ec.id=t.id::uuid)
            AND NOT EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_llm_ledger s
                WHERE s.analysis_id=NEW.id AND s.kind='CALL' AND s.stage IN ('EXTRACTION','CLASSIFICATION','SCORING')), false);
        IF EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_llm_ledger l WHERE l.analysis_id=NEW.id AND l.kind='PLAN'
            AND l.plan_json#>'{eligibility,reviewRequired}'='true'::jsonb
            AND NOT (empty_source_review AND l.id=p.id)) THEN
            RAISE EXCEPTION 'Unresolved gate review prevents LLM finalization' USING ERRCODE='23514'; END IF;
            scoped_source_review := COALESCE(
                p.plan_json#>>'{eligibility,summary}' IN ('SATISFIED','SOURCE_REVIEW_REQUIRED','COMPANY_INFO_REQUIRED','ACTION_REQUIRED','PARTICIPATION_RESTRICTED')
                AND p.plan_json#>'{eligibility,reviewRequired}'='false'::jsonb
                AND p.plan_json->>'status'='BLOCKED'
                AND p.plan_json->'officialItems'='[]'::jsonb AND p.plan_json->'bonusItems'='[]'::jsonb
                AND (NEW.eligibility_summary::text=p.plan_json#>>'{eligibility,summary}' OR
                    (NEW.eligibility_summary='PARTICIPATION_RESTRICTED' AND EXISTS(
                        SELECT FROM "${flyway:defaultSchema}".analysis_filter_results f WHERE f.analysis_id=NEW.id AND f.application_status='EXCLUDED')))
                AND NOT EXISTS(SELECT FROM jsonb_array_elements(p.plan_json->'deferredItems') d
                    WHERE d->>'kind' IS NULL OR d->>'reason' IS NULL OR d->>'kind' NOT IN ('OFFICIAL','BONUS') OR d->>'reason' NOT LIKE 'SOURCE_REVIEW_REQUIRED:%')
                AND NOT EXISTS(SELECT FROM jsonb_array_elements_text(NEW.target_item_ids_json) target(id)
                    JOIN "${flyway:defaultSchema}".evaluation_criterion ec ON ec.id=target.id::uuid
                    WHERE ec.official_points IS NOT NULL AND NOT EXISTS(SELECT FROM jsonb_array_elements(p.plan_json->'deferredItems') d
                        WHERE d->>'kind'='OFFICIAL' AND d->>'itemRef'=ec.id::text
                        AND d->>'reason' LIKE 'SOURCE_REVIEW_REQUIRED:%'))
                AND NOT EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_llm_ledger s
                    WHERE s.analysis_id=NEW.id AND s.kind='CALL' AND s.stage='SCORING')
                AND EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_llm_ledger cl
                    WHERE cl.analysis_id=NEW.id AND cl.kind='CALL' AND cl.stage='CLASSIFICATION'
                    AND cl.request_id::text=p.plan_json->>'classificationRequestId'
                    AND cl.manifest_checksum=p.manifest_checksum AND cl.input_hash=p.input_hash
                    AND cl.transport_status='RECEIVED' AND cl.validation_status='VALIDATED' AND cl.response_capture_complete
                    AND cl.access_blocked_at IS NULL AND cl.purged_at IS NULL)
                AND EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_llm_ledger e
                    WHERE e.analysis_id=NEW.id AND e.kind='CALL' AND e.stage='EXTRACTION'
                    AND e.request_id::text=NEW.fixed_input_json#>>'{execution,extractionRequestId}'
                    AND e.manifest_checksum=NEW.fixed_input_json#>>'{execution,manifestChecksum}'
                    AND (e.manifest_json#>>'{extraction,promptVersion}',e.manifest_json#>>'{extraction,responseSchemaVersion}') IN
                        (('extraction-v6','extraction-response-v4-scoped'),('notice-methods-v2','notice-methods-response-v2-scoped'),('notice-methods-v3','notice-methods-response-v2-scoped'))
                    AND e.input_hash=p.input_hash AND e.transport_status='RECEIVED' AND e.validation_status='VALIDATED'
                    AND e.response_capture_complete AND e.access_blocked_at IS NULL AND e.purged_at IS NULL
                    AND e.validated_result_json->'unresolved'='[]'::jsonb
                    AND jsonb_typeof(e.validated_result_json->'documents')='array'
                    AND jsonb_array_length(e.validated_result_json->'documents')>0
                    AND NOT EXISTS(SELECT FROM jsonb_array_elements(e.validated_result_json->'documents') doc
                        WHERE doc->>'status' IS DISTINCT FROM 'COMPLETE')
                    AND jsonb_typeof(e.validated_result_json#>'{review,issues}')='array'
                    AND jsonb_array_length(e.validated_result_json#>'{review,issues}')>0
                    AND NOT EXISTS(SELECT FROM jsonb_array_elements(e.validated_result_json#>'{review,issues}') issue
                        WHERE issue->>'scope' IS NULL OR issue->>'scope' NOT IN ('ELIGIBILITY','OFFICIAL_SCORING')
                            OR issue->>'reason' IS NULL OR issue->>'reason' NOT IN ('SOURCE_CONFLICT','SOURCE_MISSING','INTERPRETATION_REQUIRED')
                            OR jsonb_typeof(issue->'candidateIds') IS DISTINCT FROM 'array' OR jsonb_array_length(issue->'candidateIds')=0
                            OR jsonb_typeof(issue->'citations') IS DISTINCT FROM 'array' OR jsonb_array_length(issue->'citations')=0))
                AND EXISTS(SELECT FROM "${flyway:defaultSchema}".notice_adoption_pointer ap
                    JOIN "${flyway:defaultSchema}".opportunity_revision n ON n.id=NEW.opportunity_revision_id
                    AND ap.opportunity_revision_id=COALESCE(n.parent_opportunity_revision_id,n.id)
                    WHERE ap.adoption_bundle_id::text=NEW.fixed_input_json#>>'{adoption,bundleId}'
                    AND ap.pointer_seq::text=NEW.fixed_input_json#>>'{adoption,pointerSeq}'),false);
        IF NEW.model_output_json->>'result_kind'='ELIGIBILITY_ONLY' THEN
            -- Only the new adopted-input mode, a matching VALIDATED classification and method-only CALL.
            -- Server SOURCE_REVIEW_REQUIRED remains unknown. No SCORING attempt may be hidden by this result.
            adopted_source_review := COALESCE(
                p.plan_json#>>'{eligibility,summary}'='SOURCE_REVIEW_REQUIRED'
                AND p.plan_json#>'{eligibility,reviewRequired}'='false'::jsonb
                AND p.manifest_json#>>'{classification,promptVersion}' IN ('classification-v5','classification-v6')
                AND (NEW.eligibility_summary='SOURCE_REVIEW_REQUIRED'
                    OR (NEW.eligibility_summary='PARTICIPATION_RESTRICTED' AND EXISTS(
                        SELECT FROM "${flyway:defaultSchema}".analysis_filter_results f WHERE f.analysis_id=NEW.id AND f.application_status='EXCLUDED')))
                AND NOT EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_llm_ledger s
                    WHERE s.analysis_id=NEW.id AND s.kind='CALL' AND s.stage='SCORING')
                AND NOT EXISTS(SELECT FROM jsonb_array_elements(p.plan_json->'deferredItems') d WHERE d->>'kind'='GATE_REVIEW')
                AND EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_llm_ledger cl
                    WHERE cl.analysis_id=NEW.id AND cl.kind='CALL' AND cl.stage='CLASSIFICATION'
                    AND cl.request_id::text=p.plan_json->>'classificationRequestId'
                    AND cl.manifest_checksum=p.manifest_checksum AND cl.input_hash=p.input_hash
                    AND cl.transport_status='RECEIVED' AND cl.validation_status='VALIDATED' AND cl.response_capture_complete
                    AND cl.access_blocked_at IS NULL AND cl.purged_at IS NULL)
                AND ((EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_llm_ledger m
                    WHERE m.analysis_id=NEW.id AND m.kind='CALL' AND m.stage='EXTRACTION'
                    AND m.request_id::text=NEW.fixed_input_json#>>'{execution,extractionRequestId}'
                    AND m.manifest_checksum=NEW.fixed_input_json#>>'{execution,manifestChecksum}'
                    AND ((m.manifest_json#>>'{extraction,promptVersion}',m.manifest_json#>>'{extraction,responseSchemaVersion}')
                            =('notice-methods-v1','notice-methods-response-v1')
                        -- v2: only a fully read call with no source issue may publish the server-only source review here.
                        OR ((m.manifest_json#>>'{extraction,promptVersion}',m.manifest_json#>>'{extraction,responseSchemaVersion}')
                            IN (('notice-methods-v2','notice-methods-response-v2-scoped'),('notice-methods-v3','notice-methods-response-v2-scoped'))
                            AND m.validated_result_json->'unresolved'='[]'::jsonb
                            AND jsonb_typeof(m.validated_result_json->'documents')='array'
                            AND jsonb_array_length(m.validated_result_json->'documents')>0
                            AND NOT EXISTS(SELECT FROM jsonb_array_elements(m.validated_result_json->'documents') doc
                                WHERE doc->>'status' IS DISTINCT FROM 'COMPLETE')
                            AND m.validated_result_json#>'{review,issues}'='[]'::jsonb))
                    AND m.input_hash=p.input_hash AND m.transport_status='RECEIVED' AND m.validation_status='VALIDATED'
                    AND m.response_capture_complete AND m.access_blocked_at IS NULL AND m.purged_at IS NULL
                    AND jsonb_typeof(m.validated_result_json->'methods')='array'
                    AND jsonb_array_length(m.validated_result_json->'methods')>0
                    AND NOT EXISTS(SELECT FROM jsonb_array_elements(m.validated_result_json->'methods') method
                        WHERE method->>'method' NOT IN ('QUALITATIVE','QUANTITATIVE')))
                AND EXISTS(SELECT FROM "${flyway:defaultSchema}".notice_adoption_pointer ap
                    JOIN "${flyway:defaultSchema}".opportunity_revision n ON n.id=NEW.opportunity_revision_id
                    AND ap.opportunity_revision_id=COALESCE(n.parent_opportunity_revision_id,n.id)
                    WHERE ap.adoption_bundle_id::text=NEW.fixed_input_json#>>'{adoption,bundleId}'
                    AND ap.pointer_seq::text=NEW.fixed_input_json#>>'{adoption,pointerSeq}'))
                    -- 11-17 원문 추출 모드: 분석별 1단계 호출 없이 공고 추출(성공·같은 해시·같은 공고 버전)을 고정한 입력
                    OR ("${flyway:defaultSchema}".fn_be3_notice_extraction_input(NEW.opportunity_revision_id,NEW.fixed_input_json)
                        AND NOT EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_llm_ledger m2
                            WHERE m2.analysis_id=NEW.id AND m2.kind='CALL' AND m2.stage='EXTRACTION'))), false);
            -- 11-10 자격 전용 결과: 채점 호출 없이 계획의 자격 판정만으로 닫는다. 자격 충족 계획과 이미 채점된 분석에는 쓸 수 없다.
            IF p.kind IS DISTINCT FROM 'PLAN' OR p.analysis_id<>NEW.id
               OR p.plan_id::text<>NEW.model_output_json->>'planId' OR p.plan_hash<>NEW.model_output_json->>'planHash'
               OR p.manifest_checksum<>NEW.execution_manifest_checksum
               OR NEW.model_output_json->>'manifestChecksum' IS DISTINCT FROM NEW.execution_manifest_checksum
               OR p.input_hash<>NEW.input_hash OR p.access_blocked_at IS NOT NULL OR p.purged_at IS NOT NULL
               OR (COALESCE(p.plan_json#>>'{eligibility,summary}','') NOT IN ('COMPANY_INFO_REQUIRED','ACTION_REQUIRED','PARTICIPATION_RESTRICTED') AND NOT adopted_source_review)
               OR NEW.eligibility_summary IS NOT DISTINCT FROM 'SATISFIED'
               OR EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_llm_ledger s WHERE s.analysis_id=NEW.id AND s.kind='CALL'
                         AND s.stage='SCORING' AND s.validation_status='VALIDATED') THEN
                RAISE EXCEPTION 'Eligibility-only result/plan mismatch' USING ERRCODE='23514'; END IF;
            NEW.adopted_plan_id:=p.id;
            NEW.recommendation_reason:=NULL;
            RETURN NEW;
        END IF;
        IF NEW.model_output_json->>'result_kind'='NOT_SCORED' THEN
            -- 11-12 미평가 결과(AI 합의 5번): 자격은 충족했지만 모델에 보낼 채점 대상이 없어(가격만·정성 전부 평가 불가) 채점 호출을
            -- 하지 않은 분석. 점수 없이 닫는다. 어떤 SCORING 호출이라도 있으면(실패·결과 모름 포함) 이 결과로 덮을 수 없고,
            -- 가산 항목이 있는 계획에도 쓸 수 없다(가산은 늘 모델 채점 대상).
            IF p.kind IS DISTINCT FROM 'PLAN' OR p.analysis_id<>NEW.id
               OR p.plan_id::text<>NEW.model_output_json->>'planId' OR p.plan_hash<>NEW.model_output_json->>'planHash'
               OR p.manifest_checksum<>NEW.execution_manifest_checksum
               OR NEW.model_output_json->>'manifestChecksum' IS DISTINCT FROM NEW.execution_manifest_checksum
               OR p.input_hash<>NEW.input_hash OR p.access_blocked_at IS NOT NULL OR p.purged_at IS NOT NULL
               OR (NOT empty_source_review AND NOT scoped_source_review AND (COALESCE(p.plan_json#>>'{eligibility,summary}','') <> 'SATISFIED'
                   OR NEW.eligibility_summary IS DISTINCT FROM 'SATISFIED'))
               OR COALESCE(jsonb_array_length(p.plan_json->'bonusItems'),0) <> 0
               OR EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_llm_ledger s WHERE s.analysis_id=NEW.id AND s.kind='CALL'
                         AND s.stage='SCORING') THEN
                RAISE EXCEPTION 'Not-scored result/plan mismatch' USING ERRCODE='23514'; END IF;
            NEW.adopted_plan_id:=p.id;
            NEW.recommendation_reason:=NULL;
            RETURN NEW;
        END IF;
        SELECT * INTO c FROM "${flyway:defaultSchema}".analysis_llm_ledger WHERE id=(NEW.model_output_json->>'scoringCallId')::uuid;
        IF p.kind IS DISTINCT FROM 'PLAN' OR c.kind IS DISTINCT FROM 'CALL' OR c.stage<>'SCORING'
           OR p.analysis_id<>NEW.id OR c.analysis_id<>NEW.id OR c.plan_row_id<>p.id
           OR p.plan_id::text<>NEW.model_output_json->>'planId' OR p.plan_hash<>NEW.model_output_json->>'planHash'
           OR p.manifest_checksum<>NEW.execution_manifest_checksum OR c.manifest_checksum<>p.manifest_checksum
           OR NEW.model_output_json->>'manifestChecksum' IS DISTINCT FROM NEW.execution_manifest_checksum
           OR p.input_hash<>NEW.input_hash OR c.validation_status<>'VALIDATED' OR c.access_blocked_at IS NOT NULL
           OR c.purged_at IS NOT NULL OR "${flyway:defaultSchema}".fn_be3_llm_sources_usable(NEW.id,c.source_refs_json) IS DISTINCT FROM true
           OR (c.validated_result_json-ARRAY['scoringRequestId','planHash']) IS DISTINCT FROM
              (NEW.model_output_json-ARRAY['schema_version','result_kind','planRowId','planId','planHash','manifestChecksum','scoringCallId']) THEN
            RAISE EXCEPTION 'LLM adopted result/plan/source mismatch' USING ERRCODE='23514'; END IF;
        NEW.adopted_plan_id:=p.id;
        -- 추천 이유는 채택된 채점 결과에서만 온다. 호출자가 넣은 값은 쓰지 않는다.
        NEW.recommendation_reason:=NEW.model_output_json#>>'{recommendationSummary,text}';
    ELSIF NEW.recommendation_reason IS NOT NULL THEN
        RAISE EXCEPTION 'Recommendation reason comes only from an adopted scoring result' USING ERRCODE='23514';
    ELSIF NEW.adopted_plan_id IS NOT NULL THEN
        RAISE EXCEPTION 'A running analysis has no adopted plan' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;

-- 최종화: V202611161900_03 본문 그대로, 고정 대상의 소속 확인과 대표 자격 재조합만 통합 뷰를 읽는다.
CREATE OR REPLACE FUNCTION sp_finalize_analysis(analysis uuid, pointer_id uuid, change_id uuid, event_key text)
RETURNS text LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE a company_opportunity_analyses%ROWTYPE; initial_identity record;
        pr company_profile_revisions%ROWTYPE; rev opportunity_revision%ROWTYPE;
        old_pointer current_recommendations%ROWTYPE; final_seq bigint;
        allowed boolean; outcome text; declared uuid[]; actual uuid[];
        old_id uuid; latest_sequence bigint; previous_version bigint; next_version bigint;
        summary_item jsonb; result_ref jsonb; result_id uuid; result_found boolean;
        deadline_text text; group_statuses text[]; expected_summary text;
        needs_company_input boolean; needs_source_review boolean;
BEGIN
    IF analysis IS NULL OR pointer_id IS NULL OR change_id IS NULL OR event_key IS NULL OR btrim(event_key) = '' THEN
        RAISE EXCEPTION 'Finalization arguments are required' USING ERRCODE = '22023';
    END IF;
    -- 하위 잠금 없이 식별자를 읽은 뒤 ERD 5.3 순서로 잠근다(공고 체인 → 기업 → 기업·공고·basis → 113 → 101).
    SELECT x.opportunity_revision_id,x.company_profile_revision_id,p.company_id,r.opportunity_id,x.data_basis
    INTO STRICT initial_identity FROM company_opportunity_analyses x
    JOIN company_profile_revisions p ON p.id=x.company_profile_revision_id
    JOIN opportunity_revision r ON r.id=x.opportunity_revision_id WHERE x.id=analysis;
    PERFORM fn_be3_lock_revision_chain(ARRAY[initial_identity.opportunity_revision_id],false);
    PERFORM 1 FROM companies WHERE id=initial_identity.company_id FOR UPDATE;
    PERFORM fn_lock_company_opportunity_basis(initial_identity.company_id,initial_identity.opportunity_id,initial_identity.data_basis);
    SELECT * INTO old_pointer FROM current_recommendations
    WHERE company_id=initial_identity.company_id AND opportunity_id=initial_identity.opportunity_id
      AND data_basis=initial_identity.data_basis FOR UPDATE;
    old_id:=old_pointer.analysis_id;
    PERFORM id FROM company_opportunity_analyses WHERE id IN (analysis,old_id) ORDER BY id FOR UPDATE;
    SELECT * INTO STRICT a FROM company_opportunity_analyses WHERE id=analysis;
    IF (a.opportunity_revision_id,a.company_profile_revision_id,a.data_basis) IS DISTINCT FROM
       (initial_identity.opportunity_revision_id,initial_identity.company_profile_revision_id,initial_identity.data_basis) THEN
        RAISE EXCEPTION 'Analysis identity changed during lock acquisition' USING ERRCODE='40001';
    END IF;
    IF a.analysis_status='SUCCEEDED' THEN
        IF EXISTS (SELECT 1 FROM recommendation_changes WHERE new_analysis_id=a.id AND publication_event_key=event_key)
           AND old_id=a.id AND a.publication_outcome='PUBLISHED' THEN RETURN 'PUBLISHED'; END IF;
        RAISE EXCEPTION 'Analysis already finalized; never re-expose it' USING ERRCODE='23514';
    END IF;
    IF a.analysis_status<>'RUNNING' THEN RAISE EXCEPTION 'Analysis must be RUNNING' USING ERRCODE='23514'; END IF;
    -- 공통 상위 잠금이 BE2 취소와 이 검사를 직렬화한다. 취소된 공고를 되살리지 않는다.
    IF NOT EXISTS (SELECT 1 FROM opportunity WHERE id=initial_identity.opportunity_id AND record_status='ACTIVE') THEN
        RAISE EXCEPTION 'Notice is not ACTIVE; analysis cannot be finalized' USING ERRCODE='23514';
    END IF;
    SELECT * INTO STRICT pr FROM company_profile_revisions WHERE id=a.company_profile_revision_id;
    SELECT * INTO STRICT rev FROM opportunity_revision WHERE id=a.opportunity_revision_id;
    IF pr.profile_status<>'FINALIZED' OR rev.revision_status<>'FINALIZED' OR pr.data_basis<>a.data_basis THEN
        RAISE EXCEPTION 'Analysis sources must be finalized and scope-consistent' USING ERRCODE='23514';
    END IF;
    SELECT transition_seq INTO final_seq FROM processing_run
    WHERE id=a.final_quality_transition_id AND opportunity_revision_id=rev.id AND event_type='QUALITY_TRANSITION';
    IF final_seq IS DISTINCT FROM rev.current_transition_seq THEN
        RAISE EXCEPTION 'Refresh final quality decision before finalization' USING ERRCODE='23514';
    END IF;
    -- 채택 포인터·묶음·해시와 대표 011 집합(같은 잠금 아래).
    PERFORM fn_be3_check_finalization_inputs(a.id);

    -- 대상은 UUID 문자열 배열이다. 다른 표현은 건너뛰지 않고 거절한다.
    IF jsonb_typeof(a.target_item_ids_json) IS DISTINCT FROM 'array'
       OR EXISTS (SELECT 1 FROM jsonb_array_elements(a.target_item_ids_json) v WHERE jsonb_typeof(v)<>'string') THEN
        RAISE EXCEPTION 'target_item_ids_json requires UUID strings; agree contract before using another representation' USING ERRCODE='22023';
    END IF;
    SELECT COALESCE(array_agg(value::uuid ORDER BY value::uuid),ARRAY[]::uuid[])
    INTO declared FROM jsonb_array_elements_text(a.target_item_ids_json);
    -- V202611121600_03: 참가 제한(과업 적합도 의도적 미실행)은 103이 0행이다. 위 입력 검사(fn_be3_check_finalization_inputs)가
    -- 그 모양(101 적합도 UNDETERMINED·과업 0·비교 0)을 이미 확인했으므로, 고정 대상 가운데 과업(011)은 결과 없이 둔다. 자격·평가 대상은 그대로 대조한다
    IF a.eligibility_summary='PARTICIPATION_RESTRICTED' AND NOT EXISTS (SELECT 1 FROM requirement_results WHERE analysis_id=a.id) THEN
        SELECT COALESCE(array_agg(x ORDER BY x),ARRAY[]::uuid[]) INTO declared FROM unnest(declared) x
        WHERE NOT EXISTS (SELECT 1 FROM v_be3_requirement q WHERE q.id=x);
    END IF;
    SELECT COALESCE(array_agg(id ORDER BY id),ARRAY[]::uuid[]) INTO actual FROM (
        SELECT eligibility_rule_id id FROM eligibility_results WHERE analysis_id=a.id
        UNION ALL SELECT requirement_id FROM requirement_results WHERE analysis_id=a.id
        UNION ALL SELECT evaluation_criterion_id FROM evaluation_preparation_results WHERE analysis_id=a.id) t;
    IF actual IS DISTINCT FROM declared THEN
        RAISE EXCEPTION 'Every fixed target requires exactly one result; no missing/extra targets' USING ERRCODE='23514';
    END IF;
    IF EXISTS (SELECT 1 FROM eligibility_results r JOIN v_be3_eligibility_rule e ON e.id=r.eligibility_rule_id
               WHERE r.analysis_id=a.id AND e.opportunity_revision_id NOT IN (rev.id,coalesce(rev.parent_opportunity_revision_id,rev.id))) OR
       EXISTS (SELECT 1 FROM eligibility_results r WHERE r.analysis_id=a.id
               AND NOT EXISTS (SELECT 1 FROM v_be3_eligibility_rule e WHERE e.id=r.eligibility_rule_id)) OR
       EXISTS (SELECT 1 FROM evaluation_preparation_results r WHERE r.analysis_id=a.id AND NOT EXISTS (
               SELECT 1 FROM v_be3_evaluation_criterion c WHERE c.id=r.evaluation_criterion_id
                 AND c.opportunity_revision_id IN (rev.id,coalesce(rev.parent_opportunity_revision_id,rev.id)))) THEN
        RAISE EXCEPTION 'Eligibility or evaluation target is outside the analysed notice' USING ERRCODE='23514';
    END IF;
    IF EXISTS (SELECT 1 FROM eligibility_results r WHERE r.analysis_id=a.id AND r.judgment_status='SATISFIED'
        AND NOT r.is_not_applicable AND NOT EXISTS (SELECT 1 FROM analysis_evidence_links e WHERE e.eligibility_result_id=r.id AND e.evidence_role='SUPPORTING')) OR
       EXISTS (SELECT 1 FROM requirement_results r WHERE r.analysis_id=a.id AND r.relevance_status IN ('DIRECT','PARTIAL','INDIRECT')
        AND NOT EXISTS (SELECT 1 FROM analysis_evidence_links e WHERE e.requirement_result_id=r.id AND e.evidence_role='SUPPORTING')) OR
       EXISTS (SELECT 1 FROM evaluation_preparation_results r WHERE r.analysis_id=a.id AND r.preparation_status='READY'
        AND NOT EXISTS (SELECT 1 FROM analysis_evidence_links e WHERE e.evaluation_preparation_result_id=r.id AND e.evidence_role='SUPPORTING')) THEN
        RAISE EXCEPTION 'Positive result requires supporting evidence' USING ERRCODE='23514';
    END IF;
    IF EXISTS (SELECT 1 FROM analysis_evidence_links l WHERE l.analysis_id=a.id
        AND fn_be3_profile_evidence_usable(l.company_profile_revision_evidence_id,pr.company_id,pr.id,a.data_basis) IS DISTINCT FROM true) THEN
        RAISE EXCEPTION 'Analysis evidence is unavailable or outside permitted scope' USING ERRCODE='23514';
    END IF;
    IF fn_check_result_summary_json(a.result_summary_json) IS DISTINCT FROM true THEN
        RAISE EXCEPTION 'Invalid result summary structure' USING ERRCODE='23514';
    END IF;
    -- 대표 자격: 선언된 자격 대상 중 최상위 필수 규칙별로 먼저 조합하고 규칙 사이는 AND(기능명세 3.2). 해당 없음은 제외.
    SELECT array_agg(j ORDER BY r.rule_order,r.id),bool_or(j='COMPANY_INFO_REQUIRED'),bool_or(j='SOURCE_REVIEW_REQUIRED')
    INTO group_statuses,needs_company_input,needs_source_review
    FROM (SELECT id,rule_order FROM v_be3_eligibility_rule
          WHERE id=ANY(declared) AND parent_rule_id IS NULL AND is_mandatory) r
    CROSS JOIN LATERAL fn_be3_rule_judgment(a.id,r.id) j WHERE j IS NOT NULL;
    IF group_statuses IS NULL THEN
        IF a.result_summary_json#>'{sorting_basis,eligibility_confirmation_ratio}' IS DISTINCT FROM 'null'::jsonb THEN
            RAISE EXCEPTION 'Zero applicable groups require a null confirmation ratio' USING ERRCODE='23514';
        END IF;
        -- 자격 0조건의 세 증명(검토 완료·누락 없음·적용 확인) 계약 전에는 원문 확인 필요로 둔다.
        expected_summary:='SOURCE_REVIEW_REQUIRED';
    ELSE
        expected_summary:=fn_be3_combine_judgments(group_statuses,'AND');
    END IF;
    IF EXISTS (SELECT 1 FROM analysis_filter_results f WHERE f.analysis_id=a.id AND f.application_status='EXCLUDED') THEN
        expected_summary:='PARTICIPATION_RESTRICTED';
        IF a.recommendation_group IS DISTINCT FROM 'EXCLUDED_ELIGIBILITY' THEN
            RAISE EXCEPTION 'Excluded filter requires EXCLUDED_ELIGIBILITY' USING ERRCODE='23514';
        END IF;
    END IF;
    IF expected_summary IS DISTINCT FROM a.eligibility_summary THEN
        RAISE EXCEPTION 'Representative eligibility % differs from recomposition %',a.eligibility_summary,expected_summary
            USING ERRCODE='23514';
    END IF;
    IF a.task_fit_summary='UNDETERMINED' AND
       a.result_summary_json#>'{sorting_basis,task_fit_score}' IS DISTINCT FROM 'null'::jsonb THEN
        RAISE EXCEPTION 'Undetermined task fit requires a null sorting score' USING ERRCODE='23514';
    END IF;
    IF a.recommendation_group IN ('PRIORITY_REVIEW','FIT_REVIEW') AND
       a.result_summary_json#>'{sorting_basis,eligibility_confirmation_ratio}' IS DISTINCT FROM 'null'::jsonb THEN
        RAISE EXCEPTION 'Priority and fit review groups require a null confirmation ratio' USING ERRCODE='23514';
    END IF;
    needs_company_input:=COALESCE(needs_company_input,false);
    needs_source_review:=COALESCE(needs_source_review,false) OR expected_summary='SOURCE_REVIEW_REQUIRED';
    -- New scoped contract only: a resolved OR/AND summary must not hide remaining source uncertainty.
    needs_source_review:=needs_source_review OR EXISTS(
        SELECT FROM analysis_llm_ledger e WHERE e.analysis_id=a.id AND e.kind='CALL' AND e.stage='EXTRACTION'
        AND e.request_id::text=a.fixed_input_json#>>'{execution,extractionRequestId}'
        AND e.manifest_checksum=a.fixed_input_json#>>'{execution,manifestChecksum}'
        AND (e.manifest_json#>>'{extraction,promptVersion}',e.manifest_json#>>'{extraction,responseSchemaVersion}') IN
            (('extraction-v6','extraction-response-v4-scoped'),('notice-methods-v2','notice-methods-response-v2-scoped'),('notice-methods-v3','notice-methods-response-v2-scoped'))
        AND e.transport_status='RECEIVED' AND e.validation_status='VALIDATED' AND e.response_capture_complete
        AND e.access_blocked_at IS NULL AND e.purged_at IS NULL
        AND jsonb_typeof(e.validated_result_json#>'{review,issues}')='array'
        AND jsonb_array_length(e.validated_result_json#>'{review,issues}')>0);

    IF a.result_summary_json#>'{flags,needs_company_input}' IS DISTINCT FROM to_jsonb(needs_company_input) OR
       a.result_summary_json#>'{flags,needs_source_review}' IS DISTINCT FROM to_jsonb(needs_source_review) THEN
        RAISE EXCEPTION 'Summary flags differ from recomputation' USING ERRCODE='23514';
    END IF;
    FOR summary_item IN
        SELECT value FROM jsonb_array_elements(a.result_summary_json->'reasons')
        UNION ALL SELECT value FROM jsonb_array_elements(a.result_summary_json->'company_strengths')
        UNION ALL SELECT value FROM jsonb_array_elements(a.result_summary_json->'required_actions')
    LOOP
        result_ref:=summary_item->'ref';
        IF result_ref IS NULL OR result_ref='null'::jsonb THEN
            -- API 3.15 고정 문구 6종의 발생 증명은 BE2 선택·검수 스냅숏 계약 뒤에 받는다. 문구만으로 허용하지 않는다.
            RAISE EXCEPTION 'Generic summary occurrence proof validation is not configured' USING ERRCODE='55000';
        END IF;
        result_id:=(result_ref->>'id')::uuid;
        result_found:=false;
        CASE result_ref->>'type'
            WHEN 'ELIGIBILITY_RESULT' THEN
                SELECT EXISTS(SELECT 1 FROM eligibility_results WHERE id=result_id AND analysis_id=a.id) INTO result_found;
            WHEN 'REQUIREMENT_RESULT' THEN
                SELECT EXISTS(SELECT 1 FROM requirement_results WHERE id=result_id AND analysis_id=a.id) INTO result_found;
            WHEN 'EVALUATION_PREPARATION_RESULT' THEN
                SELECT EXISTS(SELECT 1 FROM evaluation_preparation_results WHERE id=result_id AND analysis_id=a.id) INTO result_found;
            ELSE result_found:=false;
        END CASE;
        IF NOT result_found THEN
            RAISE EXCEPTION 'Summary reference does not belong to this analysis' USING ERRCODE='23514';
        END IF;
    END LOOP;
    deadline_text:=a.result_summary_json#>>'{sorting_basis,effective_deadline_at}';
    IF deadline_text IS NOT NULL THEN
        BEGIN
            PERFORM deadline_text::timestamptz;
        EXCEPTION WHEN invalid_datetime_format OR datetime_field_overflow OR invalid_time_zone_displacement_value THEN
            RAISE EXCEPTION 'Summary deadline is not a valid timestamp' USING ERRCODE='23514';
        END;
    END IF;
    SELECT p.allowed_for_publication INTO allowed FROM fn_quality_policy(rev.overall_status::text,rev.quality_state_json) p;
    outcome:='PUBLISHED';
    IF allowed IS DISTINCT FROM true THEN outcome:='QUALITY_NOT_ALLOWED'; END IF;
    IF EXISTS (SELECT 1 FROM opportunity_revision r WHERE r.opportunity_id=rev.opportunity_id
               AND r.revision_status='FINALIZED' AND r.revision_no>rev.revision_no) OR
       EXISTS (SELECT 1 FROM company_profile_revisions p WHERE p.company_id=pr.company_id
               AND p.data_basis=pr.data_basis AND p.profile_status='FINALIZED' AND p.revision_no>pr.revision_no) THEN
        outcome:='SUPERSEDED';
    END IF;
    IF a.analysis_job_item_id IS NOT NULL THEN
        SELECT max(i.request_sequence) INTO latest_sequence FROM analysis_job_items i
        JOIN analysis_jobs j ON j.id=i.analysis_job_id
        JOIN analysis_jobs own_job ON own_job.id=a.analysis_job_id
        WHERE i.company_id=pr.company_id AND i.opportunity_id=rev.opportunity_id AND i.data_basis=a.data_basis
          AND j.application_context_hash=own_job.application_context_hash AND j.rules_version=own_job.rules_version
          AND j.application_context_json=own_job.application_context_json;
        IF latest_sequence>a.request_sequence THEN outcome:='SUPERSEDED'; END IF;
    END IF;
    -- PUBLIC_ONLY 게시 직전 기업 잠금 안에서 활성 관리자 후보를 다시 확인한다.
    IF a.data_basis='PUBLIC_ONLY' AND NOT fn_be3_has_active_admin_candidate(pr.company_id) THEN
        outcome:='QUALITY_NOT_ALLOWED';
    END IF;
    IF outcome='PUBLISHED' THEN
        IF old_id IS NULL THEN
            next_version:=1;
        ELSE
            SELECT analysis_version INTO previous_version FROM company_opportunity_analyses WHERE id=old_id;
            IF previous_version IS NULL OR previous_version<1 OR previous_version=9223372036854775807 THEN
                RAISE EXCEPTION 'Invalid or exhausted previous publication number' USING ERRCODE='23514';
            END IF;
            next_version:=previous_version+1;
        END IF;
    END IF;
    IF outcome='PUBLISHED' AND old_id IS NOT NULL AND old_id<>a.id THEN
        UPDATE company_opportunity_analyses SET publication_outcome='SUPERSEDED' WHERE id=old_id;
    END IF;
    UPDATE company_opportunity_analyses SET analysis_status='SUCCEEDED',publication_outcome=outcome,analysis_version=next_version,
        current_validity=CASE WHEN outcome='PUBLISHED' THEN 'CURRENT' ELSE 'NO_RESULT' END,
        completed_at=COALESCE(completed_at,statement_timestamp()),finalized_at=statement_timestamp() WHERE id=a.id;
    IF a.analysis_job_item_id IS NOT NULL THEN
        UPDATE analysis_job_items SET item_status='SUCCEEDED',completed_at=statement_timestamp()
        WHERE id=a.analysis_job_item_id;
    END IF;
    IF outcome<>'PUBLISHED' THEN RETURN outcome; END IF;
    INSERT INTO current_recommendations
        (id,company_id,opportunity_id,data_basis,analysis_id,publication_status,published_at,
         published_request_sequence,published_quality_transition_seq,valid_until)
    VALUES (pointer_id,pr.company_id,rev.opportunity_id,a.data_basis,a.id,'VISIBLE',statement_timestamp(),
            a.request_sequence,final_seq,a.valid_until)
    ON CONFLICT (company_id,opportunity_id,data_basis) DO UPDATE SET
        analysis_id=EXCLUDED.analysis_id,publication_status='VISIBLE',published_at=EXCLUDED.published_at,
        published_request_sequence=EXCLUDED.published_request_sequence,
        published_quality_transition_seq=EXCLUDED.published_quality_transition_seq,
        valid_until=EXCLUDED.valid_until,blocked_at=NULL,block_reason=NULL;
    INSERT INTO recommendation_changes
        (id,new_analysis_id,previous_analysis_id,change_type,change_reason,changed_at,publication_event_key,company_id,opportunity_id,data_basis)
    VALUES (change_id,a.id,old_id,CASE WHEN old_id IS NULL THEN 'INITIAL' ELSE 'REPLACE' END,
            'Analysis finalized',statement_timestamp(),event_key,pr.company_id,rev.opportunity_id,a.data_basis);
    RETURN outcome;
END;
$$;

-- 설정기: V202611122100_03 본문 그대로, 공고 추출 표(읽기·쓰기)·통합 뷰(읽기)·추출 입력 확인 함수(실행)를 더한다.
CREATE OR REPLACE FUNCTION sp_configure_be3_runtime_role(runtime_role name)
RETURNS void LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE principal record; owner_name name; table_name text; f record;
BEGIN
    SELECT pg_get_userbyid(relowner) INTO owner_name FROM pg_class WHERE oid='"${flyway:defaultSchema}".company_opportunity_analyses'::regclass;
    IF session_user<>owner_name THEN RAISE EXCEPTION 'Only the BE3 object owner configures the runtime role' USING ERRCODE='42501'; END IF;
    SELECT * INTO principal FROM pg_roles WHERE rolname=runtime_role;
    IF NOT FOUND THEN RAISE EXCEPTION 'Unknown runtime role' USING ERRCODE='22023'; END IF;
    IF principal.rolsuper OR principal.rolcreaterole OR principal.rolcreatedb OR principal.rolbypassrls
       OR has_schema_privilege(runtime_role,'${flyway:defaultSchema}','CREATE')
       OR pg_has_role(runtime_role,owner_name,'MEMBER') THEN
        RAISE EXCEPTION 'Runtime role must be non-owner, non-privileged and unable to CREATE in the schema' USING ERRCODE='42501';
    END IF;
    EXECUTE format('GRANT USAGE ON SCHEMA %I TO %I','${flyway:defaultSchema}',runtime_role);
    FOREACH table_name IN ARRAY ARRAY['quality_policies','company_opportunity_analyses','eligibility_results','requirement_results',
        'evaluation_preparation_results','analysis_evidence_links','analysis_filter_results','analysis_jobs','analysis_job_items',
        'analysis_job_dispatches','analysis_invalidations','current_recommendations','recommendation_changes',
        'analysis_correction_observations','notice_llm_extractions','v_be3_eligibility_rule','v_be3_evaluation_criterion',
        'v_be3_requirement'] LOOP
        EXECUTE format('REVOKE ALL ON TABLE %I.%I FROM %I','${flyway:defaultSchema}',table_name,runtime_role);
        EXECUTE format('GRANT SELECT ON TABLE %I.%I TO %I','${flyway:defaultSchema}',table_name,runtime_role);
    END LOOP;
    FOREACH table_name IN ARRAY ARRAY['company_opportunity_analyses','eligibility_results','requirement_results',
        'evaluation_preparation_results','analysis_evidence_links','analysis_filter_results','notice_llm_extractions'] LOOP
        EXECUTE format('GRANT INSERT,UPDATE ON TABLE %I.%I TO %I','${flyway:defaultSchema}',table_name,runtime_role);
    END LOOP;
    FOREACH table_name IN ARRAY ARRAY['analysis_jobs','analysis_job_items'] LOOP
        EXECUTE format('GRANT UPDATE ON TABLE %I.%I TO %I','${flyway:defaultSchema}',table_name,runtime_role);
    END LOOP;
    EXECUTE format('GRANT SELECT ON %I.v_operational_readiness TO %I','${flyway:defaultSchema}',runtime_role);
    EXECUTE format('GRANT SELECT ON %I.v_analysis_identity TO %I','${flyway:defaultSchema}',runtime_role);
    EXECUTE format('GRANT SELECT ON %I.v_current_recommendation_detail TO %I','${flyway:defaultSchema}',runtime_role);
    FOR f IN SELECT p.oid::regprocedure AS signature FROM pg_proc p
        WHERE p.pronamespace='${flyway:defaultSchema}'::regnamespace AND p.proname IN
            ('sp_accept_reanalysis_request','sp_invalidate_analyses','sp_block_recommendations','sp_be3_observe_correction_draft',
             'sp_finalize_analysis','sp_be3_postpone_analysis_item','sp_be3_hold_analysis_item_for_operator','fn_be3_lock_revision_chain','fn_lock_company_opportunity_basis','fn_quality_policy',
             'fn_be3_normalize_application_context','fn_be3_invalidation_targets','fn_be3_is_table_owner',
             'fn_be3_application_context_hash','fn_be3_check_json_api_refs','fn_be3_evidence_matches_invalidation','fn_be3_llm_keys',
             'fn_be3_llm_sources_usable','fn_be3_profile_evidence_usable','fn_check_application_context_json','fn_check_model_output_json',
             'fn_check_quality_decision_json','fn_check_result_summary_json','fn_be3_adopted_output','fn_be3_notice_extraction_input') LOOP
        EXECUTE format('GRANT EXECUTE ON FUNCTION %s TO %I',f.signature,runtime_role);
    END LOOP;
    IF has_table_privilege(runtime_role,'"${flyway:defaultSchema}".current_recommendations','INSERT,UPDATE,DELETE,TRUNCATE')
       OR has_table_privilege(runtime_role,'"${flyway:defaultSchema}".recommendation_changes','INSERT,UPDATE,DELETE,TRUNCATE')
       OR has_table_privilege(runtime_role,'"${flyway:defaultSchema}".analysis_job_dispatches','INSERT')
       OR has_table_privilege(runtime_role,'"${flyway:defaultSchema}".analysis_correction_observations','INSERT,UPDATE,DELETE,TRUNCATE')
       OR has_function_privilege(runtime_role,'"${flyway:defaultSchema}".fn_be3_check_finalization_inputs(uuid)','EXECUTE')
       OR has_function_privilege(runtime_role,'"${flyway:defaultSchema}".sp_configure_be3_runtime_role(name)','EXECUTE') THEN
        RAISE EXCEPTION 'Inherited/default ACL defeats the BE3 privilege boundary' USING ERRCODE='42501';
    END IF;
END;
$$;
REVOKE ALL ON FUNCTION sp_configure_be3_runtime_role(name) FROM PUBLIC;
REVOKE ALL ON FUNCTION fn_be3_notice_extraction_input(uuid,jsonb) FROM PUBLIC;

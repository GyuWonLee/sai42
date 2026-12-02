-- BE3 §2(11-10 A안): 채점 계획에 자격 충족 판정의 회사 근거(056 ID)를 함께 봉인한다.
-- 같은 분석을 다시 실행할 때(재시작 복구 등) 원장 계획을 재사용하면 유료 2단계(분류)를 다시 부르지 않는다. 충족 판정의 근거는
-- 분류 응답에만 있어 지금까지는 재사용 실행이 "근거 없음"으로 보류됐다. 계획 해시가 근거까지 덮으므로 재사용 때 그대로 꺼내 쓴다.
--   plan.eligibility.evidence = { "<충족 규칙 ID>": ["<056 ID>", ...], ... }  (선택 키, 충족 판정에만)
-- sp_be3_llm_register_plan만 같은 시그니처로 교체한다. 권한(ACL)과 운영 권한 목록은 바뀌지 않는다. 근거 칸이 없는 계획도 그대로 받는다.
-- 계획 본문 크기는 근거 ID 수 × 약 40바이트만 늘어난다(본문 상한 1MiB 검사는 그대로).

CREATE OR REPLACE FUNCTION sp_be3_llm_register_plan(analysis uuid,plan jsonb,canonical_text text,
    manifest jsonb,manifest_text text) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE a "${flyway:defaultSchema}".company_opportunity_analyses%ROWTYPE; existing "${flyway:defaultSchema}".analysis_llm_ledger%ROWTYPE;
        item jsonb; ref jsonb; digest text; manifest_digest text; result uuid; seen text[]:=ARRAY[]::text[];
BEGIN
    IF "${flyway:defaultSchema}".fn_be3_llm_role_allowed('WORKER') IS DISTINCT FROM true THEN RAISE EXCEPTION 'LLM worker permission required' USING ERRCODE='42501'; END IF;
    IF octet_length(canonical_text)>1048576 OR octet_length(manifest_text)>262144 THEN RAISE EXCEPTION 'Plan/configuration too large' USING ERRCODE='22023'; END IF;
    PERFORM "${flyway:defaultSchema}".fn_be3_llm_lock_analysis(analysis);
    SELECT * INTO STRICT a FROM "${flyway:defaultSchema}".company_opportunity_analyses WHERE id=analysis;
    IF a.analysis_status<>'RUNNING' THEN RAISE EXCEPTION 'Plan requires running draft' USING ERRCODE='23514'; END IF;
    IF NOT "${flyway:defaultSchema}".fn_be3_llm_keys(plan,ARRAY['planId','planVersion','planHash','analysisId','inputHash',
        'classificationRequestId','fixedVersions','manifestChecksum','rubricVersion','eligibility','officialItems','bonusItems','deferredItems','status'])
       OR NOT "${flyway:defaultSchema}".fn_be3_llm_keys(canonical_text::jsonb,ARRAY['planId','planVersion','planHash','analysisId','inputHash',
        'classificationRequestId','fixedVersions','manifestChecksum','rubricVersion','eligibility','officialItems','bonusItems','deferredItems','status'])
       OR canonical_text::jsonb->'planHash' IS DISTINCT FROM 'null'::jsonb
       OR canonical_text::jsonb IS DISTINCT FROM jsonb_set(plan,'{planHash}','null'::jsonb,false)
       OR plan->>'analysisId' IS DISTINCT FROM analysis::text OR plan->>'inputHash' IS DISTINCT FROM a.input_hash
       OR plan#>>'{fixedVersions,profileRevisionId}' IS DISTINCT FROM a.company_profile_revision_id::text
       OR plan#>>'{fixedVersions,noticeVersionId}' IS DISTINCT FROM a.opportunity_revision_id::text
       OR COALESCE(plan->>'status','') NOT IN ('READY','READY_WITH_DEFERRED','BLOCKED') THEN
        RAISE EXCEPTION 'Plan schema/identity mismatch (planHash:null required)' USING ERRCODE='23514'; END IF;
    digest:="${flyway:defaultSchema}".fn_be3_llm_sha(convert_to(canonical_text,'UTF8'));
    manifest_digest:="${flyway:defaultSchema}".fn_be3_llm_sha(convert_to(manifest_text,'UTF8'));
    IF plan->>'planHash' IS DISTINCT FROM digest OR plan->>'manifestChecksum' IS DISTINCT FROM manifest_digest
       OR manifest_text::jsonb IS DISTINCT FROM manifest OR jsonb_typeof(manifest)<>'object' THEN
        RAISE EXCEPTION 'Plan/manifest fingerprint mismatch' USING ERRCODE='23514'; END IF;
    IF "${flyway:defaultSchema}".fn_be3_llm_keys(plan->'fixedVersions',ARRAY['profileRevisionId','profileVersion','profileHash',
          'noticeVersionId','noticeVersionNo','adoptionGeneration','noticeInputHash','structureVersion','canonicalHash']) IS DISTINCT FROM true
       OR NOT EXISTS(SELECT FROM "${flyway:defaultSchema}".company_profile_revisions p JOIN "${flyway:defaultSchema}".opportunity_revision n ON n.id=a.opportunity_revision_id
          WHERE p.id=a.company_profile_revision_id AND (p.revision_no::text,p.profile_hash,n.revision_no::text,n.input_hash,n.structure_version,n.canonical_hash)
          IS NOT DISTINCT FROM (plan#>>'{fixedVersions,profileVersion}',plan#>>'{fixedVersions,profileHash}',
             plan#>>'{fixedVersions,noticeVersionNo}',plan#>>'{fixedVersions,noticeInputHash}',
             plan#>>'{fixedVersions,structureVersion}',plan#>>'{fixedVersions,canonicalHash}'))
       OR "${flyway:defaultSchema}".fn_be3_llm_keys(plan->'eligibility',ARRAY['summary','judgments','reviewRequired'],ARRAY['evidence']) IS DISTINCT FROM true
       OR (plan->'eligibility' ? 'evidence' AND jsonb_typeof(plan#>'{eligibility,evidence}') IS DISTINCT FROM 'object')
       OR jsonb_typeof(plan#>'{eligibility,judgments}') IS DISTINCT FROM 'object'
       OR jsonb_typeof(plan#>'{eligibility,reviewRequired}') IS DISTINCT FROM 'boolean'
       OR COALESCE(plan#>>'{eligibility,summary}','') NOT IN ('SATISFIED','PARTICIPATION_RESTRICTED','ACTION_REQUIRED','COMPANY_INFO_REQUIRED','SOURCE_REVIEW_REQUIRED')
       OR jsonb_typeof(plan->'officialItems') IS DISTINCT FROM 'array' OR jsonb_typeof(plan->'bonusItems') IS DISTINCT FROM 'array'
       OR jsonb_typeof(plan->'deferredItems') IS DISTINCT FROM 'array'
       OR COALESCE(plan->>'planVersion','') !~ '^[A-Za-z0-9_:/.-]{1,120}$'
       OR COALESCE(plan->>'rubricVersion','') !~ '^[A-Za-z0-9_:/.-]{1,120}$' THEN
        RAISE EXCEPTION 'Closed plan metadata/fixed revisions invalid' USING ERRCODE='23514'; END IF;
    FOR item IN SELECT jsonb_build_object('key',key,'value',value) FROM jsonb_each(plan#>'{eligibility,judgments}') LOOP
        PERFORM (item->>'key')::uuid;
        IF item->'value'<>'null'::jsonb AND item->>'value' NOT IN ('SATISFIED','PARTICIPATION_RESTRICTED','ACTION_REQUIRED','COMPANY_INFO_REQUIRED','SOURCE_REVIEW_REQUIRED') THEN
            RAISE EXCEPTION 'Invalid gate judgment metadata' USING ERRCODE='23514'; END IF;
    END LOOP;
    -- 11-10 A안: 충족 판정의 회사 근거(056 ID) 봉인. 충족 판정에만, 비지 않은 UUID 배열로만 붙는다(본문 없음, 참조만).
    FOR item IN SELECT jsonb_build_object('key',key,'value',value) FROM jsonb_each(COALESCE(plan#>'{eligibility,evidence}','{}'::jsonb)) LOOP
        PERFORM (item->>'key')::uuid;
        IF plan#>>ARRAY['eligibility','judgments',item->>'key'] IS DISTINCT FROM 'SATISFIED'
           OR jsonb_typeof(item->'value') IS DISTINCT FROM 'array' OR jsonb_array_length(item->'value')=0
           OR EXISTS(SELECT FROM jsonb_array_elements(item->'value') e(v)
                     WHERE jsonb_typeof(e.v) IS DISTINCT FROM 'string' OR (e.v#>>'{}') !~ '^[0-9a-f-]{36}$') THEN
            RAISE EXCEPTION 'Plan eligibility evidence must reference satisfied judgments only' USING ERRCODE='23514'; END IF;
    END LOOP;
    FOR item IN SELECT value FROM jsonb_array_elements(plan->'officialItems') LOOP
        IF "${flyway:defaultSchema}".fn_be3_llm_keys(item,ARRAY['criterionId','maxScore','method','rubricId','allowedEvidence','evaluable']) IS DISTINCT FROM true
           OR jsonb_typeof(item->'maxScore') IS DISTINCT FROM 'number' OR (item->>'maxScore')::numeric<0
           OR COALESCE(item->>'method','') !~ '^[A-Z][A-Z0-9_]{0,79}$'
           OR COALESCE(item->>'rubricId','') !~ '^[A-Za-z0-9_:/.-]{1,120}$'
           OR jsonb_typeof(item->'allowedEvidence') IS DISTINCT FROM 'array' OR jsonb_typeof(item->'evaluable') IS DISTINCT FROM 'boolean'
           OR item->>'criterionId'=ANY(seen) THEN RAISE EXCEPTION 'Invalid official plan item' USING ERRCODE='23514'; END IF;
        PERFORM (item->>'criterionId')::uuid;
        seen:=array_append(seen,item->>'criterionId');
    END LOOP;
    -- Closed plan metadata: no copied company text or model prose in free-form fields.
    FOR item IN SELECT value FROM jsonb_array_elements(plan->'deferredItems') LOOP
        IF "${flyway:defaultSchema}".fn_be3_llm_keys(item,ARRAY['itemRef','kind','reason']) IS DISTINCT FROM true
           OR COALESCE(item->>'itemRef','') !~ '^[A-Za-z0-9_:/.-]{1,120}$' OR item->>'itemRef'=ANY(seen)
           OR COALESCE(item->>'kind','') NOT IN ('OFFICIAL','BONUS','GATE_REVIEW')
           OR COALESCE(item->>'reason','') !~ '^[A-Z][A-Z0-9_:/.-]{0,255}$' THEN RAISE EXCEPTION 'Plan reason must be a policy code' USING ERRCODE='23514'; END IF;
        seen:=array_append(seen,item->>'itemRef');
    END LOOP;
    FOR item IN SELECT value FROM jsonb_array_elements(plan->'bonusItems') LOOP
        IF "${flyway:defaultSchema}".fn_be3_llm_keys(item,ARRAY['criterionCode','targetScope','cap','rubricId','allowedEvidence','approvalBasis']) IS DISTINCT FROM true
           OR COALESCE(item->>'criterionCode','') !~ '^[A-Z][A-Z0-9_]{0,119}$' OR item->>'criterionCode'=ANY(seen)
           OR COALESCE(item->>'targetScope','') !~ '^[A-Za-z0-9_:/.-]{1,120}$'
           OR COALESCE(item->>'rubricId','') !~ '^[A-Za-z0-9_:/.-]{1,120}$'
           OR jsonb_typeof(item->'allowedEvidence') IS DISTINCT FROM 'array'
           OR jsonb_typeof(item->'cap') IS DISTINCT FROM 'number' OR (item->>'cap')::numeric<=0
           OR COALESCE(item->>'approvalBasis','') !~ '^[A-Z][A-Z0-9_:/.-]{0,255}$' THEN RAISE EXCEPTION 'Bonus approval must be a policy code' USING ERRCODE='23514'; END IF;
        seen:=array_append(seen,item->>'criterionCode');
    END LOOP;
    FOR ref IN SELECT e.v FROM (
        SELECT value v FROM jsonb_array_elements(plan->'officialItems')
        UNION ALL SELECT value FROM jsonb_array_elements(plan->'bonusItems')) items,
        LATERAL jsonb_array_elements(items.v->'allowedEvidence') e(v) LOOP
        IF NOT "${flyway:defaultSchema}".fn_be3_llm_keys(ref,ARRAY['domain','evidenceId','fragmentId','textSha256'])
           OR ref->>'domain' IS DISTINCT FROM 'COMPANY' OR COALESCE(ref->>'evidenceId','') !~ '^[0-9a-f-]{36}$'
           OR COALESCE(ref->>'textSha256','') !~ '^[0-9a-f]{64}$' OR COALESCE(ref->>'fragmentId','') !~ '^[A-Za-z0-9_:/.-]{1,180}$' THEN
            RAISE EXCEPTION 'Plan evidence must contain references only' USING ERRCODE='23514'; END IF;
    END LOOP;
    IF NOT EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_llm_ledger c WHERE c.kind='CALL' AND c.stage='CLASSIFICATION'
       AND c.request_id=(plan->>'classificationRequestId')::uuid AND c.analysis_id=analysis
       AND c.manifest_checksum=manifest_digest AND c.input_hash=a.input_hash AND c.validation_status='VALIDATED'
       AND c.access_blocked_at IS NULL AND c.purged_at IS NULL
       AND "${flyway:defaultSchema}".fn_be3_llm_sources_usable(analysis,c.source_refs_json) IS TRUE) THEN
        RAISE EXCEPTION 'Plan requires a validated, reusable classification call' USING ERRCODE='23514'; END IF;
    SELECT * INTO existing FROM "${flyway:defaultSchema}".analysis_llm_ledger WHERE kind='PLAN' AND plan_id=(plan->>'planId')::uuid;
    IF FOUND THEN
        IF (existing.analysis_id,existing.plan_hash,existing.plan_json,existing.plan_canonical_text,existing.manifest_json)
          IS DISTINCT FROM (analysis,digest,plan,canonical_text,manifest) THEN
            RAISE EXCEPTION 'Plan ID reused with different content' USING ERRCODE='23514'; END IF;
        RETURN existing.id;
    END IF;
    IF a.execution_manifest_checksum IS NOT NULL AND a.execution_manifest_checksum<>manifest_digest THEN
        RAISE EXCEPTION 'Analysis configuration already fixed' USING ERRCODE='23514'; END IF;
    UPDATE "${flyway:defaultSchema}".company_opportunity_analyses SET execution_manifest_checksum=manifest_digest WHERE id=analysis;
    INSERT INTO "${flyway:defaultSchema}".analysis_llm_ledger(analysis_id,kind,input_hash,manifest_checksum,manifest_json,
        manifest_canonical_text,plan_id,plan_hash,plan_json,plan_canonical_text)
      VALUES(analysis,'PLAN',a.input_hash,manifest_digest,manifest,manifest_text,(plan->>'planId')::uuid,digest,plan,canonical_text)
      RETURNING id INTO result;
    RETURN result;
END;
$$;

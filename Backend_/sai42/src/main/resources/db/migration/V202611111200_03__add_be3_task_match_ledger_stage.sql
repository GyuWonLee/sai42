-- BE3 원장: 과업 적합도(9.6) 전용 단계 TASK_MATCH (11-11).
-- 9.6을 SCORING으로 기록하면 같은 계획에 검증된 채점 CALL이 둘이 되어(결과 저장·성공 가드는 "정확히 1건") 맞지 않고, 채점하지 않는
-- 자격 미충족 분석에도 9.6이 필요하다. 그래서:
--  1) 단계 값에 TASK_MATCH를 더한다. 계획을 참조하지 않는다(planRowId는 지금처럼 SCORING만).
--  2) TASK_MATCH CALL은 분석 실행 구성 체크섬을 고정·대조하지 않는다(9.6 구성은 채점 구성과 다르다. EXTRACTION과 같은 취급).
--  3) TASK_MATCH 검증 결과는 AI 후처리 응답이며 송신 지문(wireRequestSha256, 소문자 hex 64)이 있어야 한다.
--  4) 단계 한도 설정기는 TASK_MATCH 한도를 선택으로 받는다. 주지 않으면 9.6만 한도 없음으로 닫힌다(fail closed, 기존 호출 그대로 유효).
--  5) VALIDATE는 WORKER 외에 RECOVERY도 할 수 있다(저장 응답 재검증, RESUME_VALIDATION으로 점유한 시도만 — 점유 토큰 검사 그대로).
-- sp_be3_llm_record_call 본문은 V202611111100_03과 같고 아래 세 곳(체크섬 고정 단계, TASK_MATCH 결과 검사, VALIDATE 권한)만 다르다. 설정기 본문은 V202611052302_03과 같고 한도 검사만 다르다.

DO $$
DECLARE c record;
BEGIN
    FOR c IN SELECT conname FROM pg_constraint WHERE conrelid='"${flyway:defaultSchema}".analysis_llm_ledger'::regclass AND contype='c'
        AND pg_get_constraintdef(oid) LIKE '%EVIDENCE_SELECTION%' AND pg_get_constraintdef(oid) LIKE '%stage%' LOOP
        EXECUTE format('ALTER TABLE "${flyway:defaultSchema}".analysis_llm_ledger DROP CONSTRAINT %I',c.conname);
    END LOOP;
END $$;
ALTER TABLE analysis_llm_ledger ADD CONSTRAINT ck_llm_stage
    CHECK(stage IS NULL OR stage IN ('EXTRACTION','EVIDENCE_SELECTION','CLASSIFICATION','PLAN','SCORING','TASK_MATCH'));

CREATE OR REPLACE FUNCTION sp_be3_llm_record_call(p_request_id uuid,p_attempt_no integer,p_transition text,payload jsonb)
RETURNS uuid LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE a "${flyway:defaultSchema}".company_opportunity_analyses%ROWTYPE; row "${flyway:defaultSchema}".analysis_llm_ledger%ROWTYPE;
        prior "${flyway:defaultSchema}".analysis_llm_ledger%ROWTYPE; plan "${flyway:defaultSchema}".analysis_llm_ledger%ROWTYPE;
        analysis uuid; result uuid; bytes bytea; body text; status text; limits jsonb; next_fence bigint;
        permission text; allowed text[];
BEGIN
    permission:=CASE WHEN p_transition='APPROVE_REPLAY' THEN 'COST_APPROVAL'
        WHEN p_transition IN ('RESUME_VALIDATION','MARK_UNKNOWN') THEN 'RECOVERY' ELSE 'WORKER' END;
    -- 저장 응답 재검증(11-11): RECOVERY가 RESUME_VALIDATION으로 점유한 시도는 RECOVERY가 검증을 끝낸다. 점유 토큰·세대 검사는 그대로라
    -- 자기가 점유한 시도만 바꿀 수 있고, RECOVERY는 송신 전 점유(CLAIM)를 할 수 없으므로 보관 응답 검증에만 쓰인다.
    IF "${flyway:defaultSchema}".fn_be3_llm_role_allowed(permission) IS DISTINCT FROM true
       AND NOT (p_transition='VALIDATE' AND "${flyway:defaultSchema}".fn_be3_llm_role_allowed('RECOVERY') IS TRUE) THEN
        RAISE EXCEPTION 'LLM transition permission denied' USING ERRCODE='42501'; END IF;
    IF p_request_id IS NULL OR p_attempt_no IS NULL OR p_attempt_no<1 OR jsonb_typeof(payload) IS DISTINCT FROM 'object'
       OR p_transition IS NULL OR EXISTS(SELECT FROM jsonb_each(payload) WHERE value='null'::jsonb) THEN
       RAISE EXCEPTION 'Invalid/null LLM command' USING ERRCODE='22023'; END IF;
    SELECT * INTO row FROM "${flyway:defaultSchema}".analysis_llm_ledger WHERE request_id=p_request_id AND attempt_no=p_attempt_no AND kind='CALL';
    analysis:=CASE WHEN p_transition='REGISTER' THEN (payload->>'analysisId')::uuid ELSE row.analysis_id END;
    IF analysis IS NULL THEN RAISE EXCEPTION 'Unknown call' USING ERRCODE='23503'; END IF;
    PERFORM "${flyway:defaultSchema}".fn_be3_llm_lock_analysis(analysis);
    PERFORM "${flyway:defaultSchema}".fn_be3_llm_request_lock(p_request_id);
    SELECT * INTO STRICT a FROM "${flyway:defaultSchema}".company_opportunity_analyses WHERE id=analysis;
    SELECT * INTO row FROM "${flyway:defaultSchema}".analysis_llm_ledger WHERE request_id=p_request_id AND attempt_no=p_attempt_no AND kind='CALL' FOR UPDATE;
    IF row.access_blocked_at IS NOT NULL THEN RAISE EXCEPTION 'LLM call access blocked' USING ERRCODE='42501'; END IF;
    IF p_transition IN ('REGISTER','CLAIM','PREPARE_SEND') AND EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_llm_ledger l
       WHERE l.analysis_id=analysis AND l.kind='PLAN' AND l.plan_json#>'{eligibility,reviewRequired}'='true'::jsonb) THEN
        RAISE EXCEPTION 'Gate disagreement requires domain review before another paid call' USING ERRCODE='23514'; END IF;
    IF p_transition='REGISTER' THEN
        IF NOT "${flyway:defaultSchema}".fn_be3_llm_keys(payload,ARRAY['analysisId','stage','inputHash','inputChecksum','manifestChecksum',
            'manifestJson','manifestCanonicalText','sourceRefs'],ARRAY['planRowId']) THEN RAISE EXCEPTION 'Closed REGISTER payload required' USING ERRCODE='22023'; END IF;
        IF a.analysis_status<>'RUNNING' OR payload->>'inputHash' IS DISTINCT FROM a.input_hash
            OR "${flyway:defaultSchema}".fn_be3_llm_sources_usable(analysis,payload->'sourceRefs') IS DISTINCT FROM true THEN
            RAISE EXCEPTION 'Call input/source is unavailable' USING ERRCODE='23514'; END IF;
        IF (payload->>'manifestCanonicalText')::jsonb IS DISTINCT FROM payload->'manifestJson' OR
           "${flyway:defaultSchema}".fn_be3_llm_sha(convert_to(payload->>'manifestCanonicalText','UTF8')) IS DISTINCT FROM payload->>'manifestChecksum' THEN
            RAISE EXCEPTION 'Call manifest body/checksum mismatch' USING ERRCODE='23514'; END IF;
        IF payload->>'stage' NOT IN ('EXTRACTION','TASK_MATCH') THEN
            IF a.execution_manifest_checksum IS NOT NULL AND a.execution_manifest_checksum IS DISTINCT FROM payload->>'manifestChecksum' THEN
                RAISE EXCEPTION 'Analysis manifest changed' USING ERRCODE='23514'; END IF;
            UPDATE "${flyway:defaultSchema}".company_opportunity_analyses SET execution_manifest_checksum=payload->>'manifestChecksum' WHERE id=analysis;
        END IF;
        IF row.id IS NOT NULL THEN
            IF (row.analysis_id,row.stage,row.input_checksum,row.manifest_checksum,row.source_refs_json,row.plan_row_id)
                IS DISTINCT FROM (analysis,payload->>'stage',payload->>'inputChecksum',payload->>'manifestChecksum',payload->'sourceRefs',(payload->>'planRowId')::uuid) THEN
                RAISE EXCEPTION 'Request identity conflict' USING ERRCODE='23514'; END IF;
            RETURN row.id;
        END IF;
        SELECT * INTO prior FROM "${flyway:defaultSchema}".analysis_llm_ledger WHERE request_id=p_request_id AND kind='CALL' ORDER BY attempt_no DESC LIMIT 1;
        IF prior.id IS NOT NULL THEN
            IF (prior.analysis_id,prior.stage,prior.input_checksum,prior.manifest_checksum,prior.source_refs_json,prior.plan_row_id)
                IS DISTINCT FROM (analysis,payload->>'stage',payload->>'inputChecksum',payload->>'manifestChecksum',payload->'sourceRefs',(payload->>'planRowId')::uuid)
                OR p_attempt_no<>prior.attempt_no+1 OR prior.access_blocked_at IS NOT NULL THEN
                RAISE EXCEPTION 'Request identity/attempt conflict' USING ERRCODE='23514'; END IF;
            IF prior.transport_status<>'FAILED_NOT_SENT' AND prior.recovery_approval_json IS NULL THEN
                RAISE EXCEPTION 'No automatic paid replay, including UNKNOWN/RECEIVED' USING ERRCODE='42501'; END IF;
        ELSIF p_attempt_no<>1 THEN RAISE EXCEPTION 'First attempt must be 1' USING ERRCODE='22023'; END IF;
        IF payload->>'stage'='SCORING' THEN
            SELECT * INTO plan FROM "${flyway:defaultSchema}".analysis_llm_ledger WHERE id=(payload->>'planRowId')::uuid;
            IF plan.kind IS DISTINCT FROM 'PLAN' OR plan.analysis_id<>analysis OR plan.input_hash<>a.input_hash
               OR plan.manifest_checksum<>payload->>'manifestChecksum' OR plan.plan_json->>'status'='BLOCKED'
               OR plan.plan_json#>'{eligibility,reviewRequired}' IS DISTINCT FROM 'false'::jsonb THEN
                RAISE EXCEPTION 'Scoring plan scope/not-ready' USING ERRCODE='23514'; END IF;
            IF EXISTS(SELECT FROM (
               SELECT value FROM jsonb_array_elements(plan.plan_json->'officialItems')
               UNION ALL SELECT value FROM jsonb_array_elements(plan.plan_json->'bonusItems')) i,
               LATERAL jsonb_array_elements(i.value->'allowedEvidence') e
               WHERE NOT (payload#>'{sourceRefs,evidence}') @> jsonb_build_array(e.value)) THEN
                RAISE EXCEPTION 'Scoring sources omit plan evidence' USING ERRCODE='23514'; END IF;
        ELSIF payload->>'planRowId' IS NOT NULL THEN RAISE EXCEPTION 'Only scoring references plan' USING ERRCODE='23514'; END IF;
        INSERT INTO "${flyway:defaultSchema}".analysis_llm_ledger(analysis_id,kind,input_hash,manifest_checksum,manifest_json,manifest_canonical_text,
            stage,request_id,attempt_no,input_checksum,plan_row_id,source_refs_json,transport_status,validation_status,fencing_seq,
            updated_at,response_capture_complete,replay_approval_call_id)
        VALUES(analysis,'CALL',a.input_hash,payload->>'manifestChecksum',payload->'manifestJson',payload->>'manifestCanonicalText',
            payload->>'stage',p_request_id,p_attempt_no,payload->>'inputChecksum',(payload->>'planRowId')::uuid,payload->'sourceRefs',
            'PREPARED','NOT_VALIDATED',COALESCE(prior.fencing_seq,0),statement_timestamp(),false,
            CASE WHEN prior.recovery_approval_json IS NOT NULL THEN prior.id END) RETURNING id INTO result;
        RETURN result;
    END IF;
    IF row.id IS NULL THEN RAISE EXCEPTION 'Unknown LLM attempt' USING ERRCODE='23503'; END IF;
    IF "${flyway:defaultSchema}".fn_be3_llm_sources_usable(analysis,row.source_refs_json) IS DISTINCT FROM true THEN
        RAISE EXCEPTION 'Call sources are no longer usable' USING ERRCODE='42501'; END IF;
    IF p_transition IN ('CLAIM','RESUME_VALIDATION') THEN
        IF NOT "${flyway:defaultSchema}".fn_be3_llm_keys(payload,ARRAY['claimOwner','claimToken','leaseSeconds'])
            OR (payload->>'leaseSeconds')::integer NOT BETWEEN 1 AND 900 OR btrim(payload->>'claimOwner')='' THEN
            RAISE EXCEPTION 'Invalid claim payload' USING ERRCODE='22023'; END IF;
        IF p_transition='CLAIM' AND row.transport_status<>'PREPARED' OR p_transition='RESUME_VALIDATION' AND
            (row.transport_status<>'RECEIVED' OR row.validation_status<>'NOT_VALIDATED' OR NOT row.response_capture_complete) THEN
            RAISE EXCEPTION 'Claim cannot replay or replace a response' USING ERRCODE='23514'; END IF;
        IF row.claim_token IS NOT NULL AND row.lease_expires_at>clock_timestamp() THEN RAISE EXCEPTION 'Call already claimed' USING ERRCODE='55P03'; END IF;
        SELECT COALESCE(max(fencing_seq),0)+1 INTO next_fence FROM "${flyway:defaultSchema}".analysis_llm_ledger WHERE request_id=p_request_id;
        UPDATE "${flyway:defaultSchema}".analysis_llm_ledger SET transport_status=CASE WHEN p_transition='CLAIM' THEN 'CLAIMED' ELSE transport_status END,
            claim_owner=payload->>'claimOwner',claim_token=(payload->>'claimToken')::uuid,
            lease_expires_at=clock_timestamp()+make_interval(secs=>(payload->>'leaseSeconds')::integer),
            fencing_seq=next_fence,updated_at=statement_timestamp() WHERE id=row.id;
        RETURN row.id;
    ELSIF p_transition='MARK_UNKNOWN' THEN
        IF NOT "${flyway:defaultSchema}".fn_be3_llm_keys(payload,ARRAY[]::text[]) OR row.transport_status NOT IN ('DISPATCHING','SENT','CLAIMED')
            OR row.lease_expires_at IS NULL OR row.lease_expires_at>clock_timestamp() THEN RAISE EXCEPTION 'Only expired ownership can be recovered' USING ERRCODE='23514'; END IF;
        UPDATE "${flyway:defaultSchema}".analysis_llm_ledger SET transport_status='UNKNOWN',failure_kind='OUTCOME_UNKNOWN',
            wait_reason='RECOVERY_REQUIRED',wait_since=statement_timestamp(),claim_owner=NULL,claim_token=NULL,lease_expires_at=NULL,
            updated_at=statement_timestamp() WHERE id=row.id;
        RETURN row.id;
    ELSIF p_transition='APPROVE_REPLAY' THEN
        IF NOT "${flyway:defaultSchema}".fn_be3_llm_keys(payload,ARRAY['approvalReason','budgetApprovalId']) OR
            (payload->>'approvalReason') !~ '^[A-Z][A-Z0-9_]{0,79}$' OR (payload->>'budgetApprovalId') !~ '^[A-Za-z0-9_:/.-]{1,180}$'
            OR row.transport_status NOT IN ('UNKNOWN','RECEIVED_NOT_STORED') OR row.recovery_approval_json IS NOT NULL THEN
            RAISE EXCEPTION 'Replay approval requires unresolved outcome and budget evidence' USING ERRCODE='23514'; END IF;
        UPDATE "${flyway:defaultSchema}".analysis_llm_ledger SET recovery_approval_json=payload||jsonb_build_object(
            'approvedByDbRole',session_user,'approvedAt',statement_timestamp(),'callId',row.id),updated_at=statement_timestamp() WHERE id=row.id;
        RETURN row.id;
    END IF;
    IF row.claim_token IS DISTINCT FROM (payload->>'claimToken')::uuid OR row.fencing_seq IS DISTINCT FROM (payload->>'fencingSeq')::bigint
        OR row.claim_token IS NULL OR row.lease_expires_at<=clock_timestamp() THEN RAISE EXCEPTION 'Stale LLM ownership' USING ERRCODE='42501'; END IF;
    limits:="${flyway:defaultSchema}".fn_be3_llm_limits(row.stage);
    IF limits IS NULL THEN RAISE EXCEPTION 'LLM byte budgets not configured' USING ERRCODE='55000'; END IF;
    IF octet_length(payload::text)>2*greatest((limits->>'requestMaxBytes')::bigint,(limits->>'responseMaxBytes')::bigint)+8192 THEN
        RAISE EXCEPTION 'LLM transition payload exceeds local budget' USING ERRCODE='22023'; END IF;
    IF p_transition='PREPARE_SEND' THEN
        IF NOT "${flyway:defaultSchema}".fn_be3_llm_keys(payload,ARRAY['claimToken','fencingSeq','requestBodyBase64','requestSha256'])
            OR row.transport_status<>'CLAIMED' OR row.request_body_bytes IS NOT NULL THEN RAISE EXCEPTION 'Send already prepared/invalid' USING ERRCODE='23514'; END IF;
        bytes:=decode(payload->>'requestBodyBase64','base64');
        IF octet_length(bytes)>(limits->>'requestMaxBytes')::bigint OR "${flyway:defaultSchema}".fn_be3_llm_sha(bytes) IS DISTINCT FROM payload->>'requestSha256' THEN
            RAISE EXCEPTION 'Request bytes/hash/budget mismatch; do not send' USING ERRCODE='22023'; END IF;
        body:=convert_from(bytes,'UTF8');
        UPDATE "${flyway:defaultSchema}".analysis_llm_ledger SET transport_status='DISPATCHING',request_body_bytes=bytes,request_body=body,
            request_sha256=payload->>'requestSha256',dispatching_at=statement_timestamp(),updated_at=statement_timestamp() WHERE id=row.id;
    ELSIF p_transition IN ('RECEIVE','RECEIVE_NOT_STORED') THEN
        allowed:=ARRAY['claimToken','fencingSeq'];
        IF row.transport_status NOT IN ('DISPATCHING','SENT') THEN RAISE EXCEPTION 'Response cannot refill or replace a call' USING ERRCODE='23514'; END IF;
        IF p_transition='RECEIVE_NOT_STORED' THEN
            IF NOT "${flyway:defaultSchema}".fn_be3_llm_keys(payload,allowed,ARRAY['providerRequestId','observedBytes']) THEN RAISE EXCEPTION 'Closed failure payload required' USING ERRCODE='22023'; END IF;
            UPDATE "${flyway:defaultSchema}".analysis_llm_ledger SET transport_status='RECEIVED_NOT_STORED',failure_kind='RESPONSE_STORAGE_FAILED',
                provider_request_id=payload->>'providerRequestId',response_observed_bytes=(payload->>'observedBytes')::bigint,
                wait_reason='RECOVERY_REQUIRED',wait_since=statement_timestamp(),claim_owner=NULL,claim_token=NULL,
                lease_expires_at=NULL,updated_at=statement_timestamp() WHERE id=row.id;
        ELSE
            IF NOT "${flyway:defaultSchema}".fn_be3_llm_keys(payload,allowed||ARRAY['responseBodyBase64','captureComplete','observedBytes'],
                ARRAY['contentEncoding','providerRequestId','actualModel','usage','finishReason'])
                OR jsonb_typeof(payload->'captureComplete') IS DISTINCT FROM 'boolean'
                OR jsonb_typeof(payload->'observedBytes') IS DISTINCT FROM 'number' THEN RAISE EXCEPTION 'Closed response payload required' USING ERRCODE='22023'; END IF;
            bytes:=decode(payload->>'responseBodyBase64','base64');
            IF octet_length(bytes)>(limits->>'responseMaxBytes')::bigint OR (payload->>'observedBytes')::bigint<octet_length(bytes)
                OR (payload->>'captureComplete')::boolean AND (payload->>'observedBytes')::bigint<>octet_length(bytes) THEN
                RAISE EXCEPTION 'Response capture budget/length mismatch' USING ERRCODE='22023'; END IF;
            BEGIN body:=convert_from(bytes,'UTF8'); EXCEPTION WHEN data_exception THEN body:=NULL; END;
            UPDATE "${flyway:defaultSchema}".analysis_llm_ledger SET transport_status='RECEIVED',response_body_bytes=bytes,response_envelope=body,
                response_capture_complete=(payload->>'captureComplete')::boolean,response_capture_sha256="${flyway:defaultSchema}".fn_be3_llm_sha(bytes),
                response_sha256=CASE WHEN (payload->>'captureComplete')::boolean THEN "${flyway:defaultSchema}".fn_be3_llm_sha(bytes) END,
                response_observed_bytes=(payload->>'observedBytes')::bigint,response_content_encoding=payload->>'contentEncoding',
                received_at=statement_timestamp(),updated_at=statement_timestamp(),provider_request_id=payload->>'providerRequestId',
                actual_model=payload->>'actualModel',usage_json=payload->'usage',finish_reason=payload->>'finishReason',
                validation_status=CASE WHEN body IS NULL OR NOT (payload->>'captureComplete')::boolean THEN 'REJECTED' ELSE 'NOT_VALIDATED' END,
                failure_kind=CASE WHEN body IS NULL THEN 'RESPONSE_ENCODING_INVALID' WHEN NOT (payload->>'captureComplete')::boolean THEN 'RESPONSE_TOO_LARGE' END
              WHERE id=row.id;
        END IF;
    ELSIF p_transition='VALIDATE' THEN
        IF NOT "${flyway:defaultSchema}".fn_be3_llm_keys(payload,ARRAY['claimToken','fencingSeq','validationStatus'],ARRAY['result','modelContent','failureKind'])
            OR row.transport_status<>'RECEIVED' OR row.validation_status<>'NOT_VALIDATED' OR NOT row.response_capture_complete THEN
            RAISE EXCEPTION 'Only a complete stored response can be validated' USING ERRCODE='23514'; END IF;
        status:=payload->>'validationStatus';
        IF COALESCE(status,'') NOT IN ('VALIDATED','REVIEW_REQUIRED','REJECTED') OR
            status='VALIDATED' AND jsonb_typeof(payload->'result') IS DISTINCT FROM 'object' THEN RAISE EXCEPTION 'Invalid validation outcome' USING ERRCODE='23514'; END IF;
        IF octet_length(COALESCE((payload->'result')::text,''))>(limits->>'responseMaxBytes')::bigint OR
           octet_length(COALESCE(payload->>'modelContent',''))>(limits->>'responseMaxBytes')::bigint THEN
            RAISE EXCEPTION 'Validated result/content exceeds local budget' USING ERRCODE='22023'; END IF;
        IF status='VALIDATED' AND row.stage='SCORING' THEN
            SELECT * INTO STRICT plan FROM "${flyway:defaultSchema}".analysis_llm_ledger WHERE id=row.plan_row_id;
            IF "${flyway:defaultSchema}".fn_be3_llm_scoring_valid(plan.plan_json,payload->'result') IS DISTINCT FROM true
                OR payload#>>'{result,scoringRequestId}'<>p_request_id::text THEN RAISE EXCEPTION 'Scoring result violates fixed plan' USING ERRCODE='23514'; END IF;
        END IF;
        IF status='VALIDATED' AND row.stage='TASK_MATCH' AND
           COALESCE(payload#>>'{result,wireRequestSha256}','') !~ '^[0-9a-f]{64}$' THEN
            RAISE EXCEPTION 'Task match result needs its wire request fingerprint' USING ERRCODE='23514'; END IF;
        IF status='VALIDATED' AND row.stage='CLASSIFICATION' AND
           (payload#>>'{result,classificationRequestId}' IS DISTINCT FROM p_request_id::text OR
            payload#>>'{result,inputHash}' IS DISTINCT FROM row.input_hash) THEN
            RAISE EXCEPTION 'Classification result identity mismatch' USING ERRCODE='23514'; END IF;
        UPDATE "${flyway:defaultSchema}".analysis_llm_ledger SET validation_status=status,validated_result_json=payload->'result',
            validated_result_sha256=CASE WHEN payload ? 'result' THEN "${flyway:defaultSchema}".fn_be3_llm_sha(convert_to((payload->'result')::text,'UTF8')) END,
            model_content=payload->>'modelContent',model_content_sha256=CASE WHEN payload ? 'modelContent' THEN "${flyway:defaultSchema}".fn_be3_llm_sha(convert_to(payload->>'modelContent','UTF8')) END,
            failure_kind=payload->>'failureKind',completed_at=statement_timestamp(),updated_at=statement_timestamp(),
            wait_reason=CASE WHEN status='REVIEW_REQUIRED' THEN 'DOMAIN_REVIEW_REQUIRED' END,
            wait_since=CASE WHEN status='REVIEW_REQUIRED' THEN statement_timestamp() END,
            claim_owner=NULL,claim_token=NULL,lease_expires_at=NULL WHERE id=row.id;
    ELSIF p_transition='FAIL_NOT_SENT' THEN
        IF NOT "${flyway:defaultSchema}".fn_be3_llm_keys(payload,ARRAY['claimToken','fencingSeq','failureKind']) OR row.transport_status<>'CLAIMED'
            OR row.dispatching_at IS NOT NULL THEN RAISE EXCEPTION 'A dispatched call is never proved unsent' USING ERRCODE='23514'; END IF;
        UPDATE "${flyway:defaultSchema}".analysis_llm_ledger SET transport_status='FAILED_NOT_SENT',failure_kind=payload->>'failureKind',
            completed_at=statement_timestamp(),updated_at=statement_timestamp(),claim_owner=NULL,claim_token=NULL,lease_expires_at=NULL WHERE id=row.id;
    ELSE RAISE EXCEPTION 'Unsupported LLM transition' USING ERRCODE='22023';
    END IF;
    RETURN row.id;
END;
$$;

-- Definition only. No activation, no credentials and no invented provider limits.
-- Separate LOGIN principals are required for worker/recovery/cost approval.
CREATE OR REPLACE FUNCTION sp_configure_be3_llm_runtime_roles(worker_role name,recovery_role name,cost_role name,stage_limits jsonb)
RETURNS void LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE owner_name name; principal name; r record; col record; stage_name text; limits jsonb;
BEGIN
 SELECT pg_get_userbyid(relowner) INTO owner_name FROM pg_class WHERE oid='"${flyway:defaultSchema}".analysis_llm_ledger'::regclass;
 IF session_user<>owner_name THEN RAISE EXCEPTION 'Only ledger owner configures runtime roles' USING ERRCODE='42501'; END IF;
 IF worker_role IS NULL OR recovery_role IS NULL OR cost_role IS NULL OR
    worker_role=recovery_role OR worker_role=cost_role OR recovery_role=cost_role THEN
   RAISE EXCEPTION 'Three distinct runtime principals required' USING ERRCODE='22023'; END IF;
 IF "${flyway:defaultSchema}".fn_be3_llm_keys(stage_limits,ARRAY['EXTRACTION','EVIDENCE_SELECTION','CLASSIFICATION','PLAN','SCORING'],ARRAY['TASK_MATCH']) IS DISTINCT FROM true THEN
   RAISE EXCEPTION 'Explicit local byte budgets required for every stage' USING ERRCODE='22023'; END IF;
 FOREACH stage_name IN ARRAY ARRAY['EXTRACTION','EVIDENCE_SELECTION','CLASSIFICATION','PLAN','SCORING','TASK_MATCH'] LOOP
   CONTINUE WHEN stage_name='TASK_MATCH' AND NOT stage_limits ? 'TASK_MATCH';
   limits:=stage_limits->stage_name;
   IF "${flyway:defaultSchema}".fn_be3_llm_keys(limits,ARRAY['requestMaxBytes','responseMaxBytes']) IS DISTINCT FROM true
      OR jsonb_typeof(limits->'requestMaxBytes') IS DISTINCT FROM 'number'
      OR jsonb_typeof(limits->'responseMaxBytes') IS DISTINCT FROM 'number'
      OR (limits->>'requestMaxBytes') !~ '^[1-9][0-9]*$' OR (limits->>'responseMaxBytes') !~ '^[1-9][0-9]*$'
      OR (limits->>'requestMaxBytes')::numeric>67108864 OR (limits->>'responseMaxBytes')::numeric>67108864 THEN
     RAISE EXCEPTION 'Invalid local byte budget (1..64 MiB)' USING ERRCODE='22023'; END IF;
 END LOOP;
 FOREACH principal IN ARRAY ARRAY[worker_role,recovery_role,cost_role] LOOP
   SELECT * INTO r FROM pg_roles WHERE rolname=principal;
   IF NOT FOUND THEN RAISE EXCEPTION 'Unknown runtime role' USING ERRCODE='22023'; END IF;
   IF r.rolsuper OR r.rolcreaterole OR r.rolcreatedb OR r.rolbypassrls OR NOT r.rolcanlogin
      OR pg_has_role(principal,owner_name,'MEMBER') OR has_schema_privilege(principal,'${flyway:defaultSchema}','CREATE')
      OR principal<>worker_role AND pg_has_role(worker_role,principal,'MEMBER')
      OR principal<>recovery_role AND pg_has_role(recovery_role,principal,'MEMBER')
      OR principal<>cost_role AND pg_has_role(cost_role,principal,'MEMBER') THEN
     RAISE EXCEPTION 'Runtime roles must not inherit privileged/other workflow roles' USING ERRCODE='42501'; END IF;
   EXECUTE format('REVOKE ALL ON TABLE "${flyway:defaultSchema}".analysis_llm_ledger FROM %I',principal);
   -- Remove any old column grants too; table-level REVOKE does not remove them.
   FOR col IN SELECT attname FROM pg_attribute WHERE attrelid='"${flyway:defaultSchema}".analysis_llm_ledger'::regclass AND attnum>0 AND NOT attisdropped LOOP
     EXECUTE format('REVOKE ALL (%I) ON TABLE "${flyway:defaultSchema}".analysis_llm_ledger FROM %I',col.attname,principal);
   END LOOP;
   EXECUTE format('GRANT USAGE ON SCHEMA %I TO %I','${flyway:defaultSchema}',principal);
   EXECUTE format('GRANT SELECT(id,analysis_id,kind,stage,request_id,attempt_no,input_hash,input_checksum,manifest_checksum,plan_id,plan_hash,transport_status,
     validation_status,failure_kind,fencing_seq,lease_expires_at,access_blocked_at,purged_at,created_at,updated_at)
     ON "${flyway:defaultSchema}".analysis_llm_ledger TO %I',principal);
   EXECUTE format('GRANT EXECUTE ON FUNCTION "${flyway:defaultSchema}".sp_be3_llm_record_call(uuid,integer,text,jsonb) TO %I',principal);
   IF has_table_privilege(principal,'"${flyway:defaultSchema}".analysis_llm_ledger','INSERT,UPDATE,DELETE,TRUNCATE')
      OR has_column_privilege(principal,'"${flyway:defaultSchema}".analysis_llm_ledger','request_body','SELECT')
      OR has_column_privilege(principal,'"${flyway:defaultSchema}".analysis_llm_ledger','response_body_bytes','SELECT') THEN
     RAISE EXCEPTION 'Inherited/default ACL defeats ledger privilege boundary' USING ERRCODE='42501'; END IF;
 END LOOP;
 EXECUTE format('GRANT EXECUTE ON FUNCTION "${flyway:defaultSchema}".sp_be3_llm_register_plan(uuid,jsonb,text,jsonb,text) TO %I',worker_role);
 EXECUTE format('GRANT EXECUTE ON FUNCTION "${flyway:defaultSchema}".sp_be3_llm_read_call(uuid) TO %I,%I',worker_role,recovery_role);
 EXECUTE format('GRANT EXECUTE ON FUNCTION "${flyway:defaultSchema}".sp_be3_llm_read_plan(uuid) TO %I,%I',worker_role,recovery_role);
 -- Protected owner-managed configuration, not caller-settable session variables or payload flags.
 EXECUTE format('CREATE OR REPLACE FUNCTION "${flyway:defaultSchema}".fn_be3_llm_role_allowed(action text) RETURNS boolean
   LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS %L',
   format('SELECT session_user=%L OR CASE action WHEN ''WORKER'' THEN session_user=%L
      WHEN ''RECOVERY'' THEN session_user=%L WHEN ''COST_APPROVAL'' THEN session_user=%L ELSE false END',
      owner_name,worker_role,recovery_role,cost_role));
 EXECUTE format('CREATE OR REPLACE FUNCTION "${flyway:defaultSchema}".fn_be3_llm_limits(stage text) RETURNS jsonb
   LANGUAGE sql STABLE SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS %L',format('SELECT %L::jsonb->stage',stage_limits::text));
END $$;
REVOKE ALL ON FUNCTION sp_configure_be3_llm_runtime_roles(name,name,name,jsonb) FROM PUBLIC;

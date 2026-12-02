-- BE3 원장: 추출(EXTRACTION) CALL은 분석의 실행 구성 체크섬(execution_manifest_checksum)을 고정·대조하지 않는다(11-11).
-- 추출은 상위 결과를 알기 전에 3단계 전체 실행 구성으로 등록되고, 분류·채점 계획·채점·9.6은 추출 결과를 묶은 하위 실행 구성
-- (upstream 포함)으로 등록된다. 둘 다 같은 칸을 고정하면 계획 등록이 'Analysis configuration already fixed'로 막힌다.
-- 추출 결과 재사용은 지금처럼 CALL의 manifest_checksum으로 대조하고(LedgerCallAdapter), 성공 가드(계획·채점 CALL·101 체크섬 일치)는 그대로다.
-- 바뀌는 곳은 REGISTER의 체크섬 고정 두 줄뿐이며 나머지 본문은 V202611052301_03과 같다.
CREATE OR REPLACE FUNCTION sp_be3_llm_record_call(p_request_id uuid,p_attempt_no integer,p_transition text,payload jsonb)
RETURNS uuid LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE a "${flyway:defaultSchema}".company_opportunity_analyses%ROWTYPE; row "${flyway:defaultSchema}".analysis_llm_ledger%ROWTYPE;
        prior "${flyway:defaultSchema}".analysis_llm_ledger%ROWTYPE; plan "${flyway:defaultSchema}".analysis_llm_ledger%ROWTYPE;
        analysis uuid; result uuid; bytes bytea; body text; status text; limits jsonb; next_fence bigint;
        permission text; allowed text[];
BEGIN
    permission:=CASE WHEN p_transition='APPROVE_REPLAY' THEN 'COST_APPROVAL'
        WHEN p_transition IN ('RESUME_VALIDATION','MARK_UNKNOWN') THEN 'RECOVERY' ELSE 'WORKER' END;
    IF "${flyway:defaultSchema}".fn_be3_llm_role_allowed(permission) IS DISTINCT FROM true THEN RAISE EXCEPTION 'LLM transition permission denied' USING ERRCODE='42501'; END IF;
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
        IF payload->>'stage' IS DISTINCT FROM 'EXTRACTION' THEN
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

-- BE3 phase 2 / user-authorized PLAN/CALL design, PostgreSQL 16.
-- NOT a Flyway migration or runtime activation. Run after 11_expand_be3_invalidation_targets.sql.
-- Exactly one new table. Runtime roles/byte budgets are separately configured by 13.

CREATE FUNCTION fn_be3_llm_role_allowed(action text) RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
    SELECT session_user=pg_get_userbyid(relowner)
    FROM pg_class WHERE oid=to_regclass('"${flyway:defaultSchema}".analysis_llm_ledger')
$$;

-- Fail closed until a deployment owner supplies local limits, not provider-limit guesses.
CREATE FUNCTION fn_be3_llm_limits(stage text) RETURNS jsonb
LANGUAGE sql STABLE SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$ SELECT NULL::jsonb $$;

CREATE FUNCTION fn_be3_llm_sha(bytes bytea) RETURNS text
LANGUAGE sql IMMUTABLE STRICT SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
    SELECT encode(sha256(bytes),'hex')
$$;

CREATE FUNCTION fn_be3_llm_keys(doc jsonb,required text[],optional text[] DEFAULT ARRAY[]::text[])
RETURNS boolean LANGUAGE sql IMMUTABLE SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
    SELECT COALESCE(jsonb_typeof(doc)='object' AND doc ?& required
        AND (doc-(required||optional))='{}'::jsonb,false)
$$;

CREATE TABLE analysis_llm_ledger (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    analysis_id uuid NOT NULL REFERENCES company_opportunity_analyses(id) ON DELETE RESTRICT,
    kind text NOT NULL CHECK(kind IN ('PLAN','CALL')),
    ledger_schema_version integer NOT NULL DEFAULT 1 CHECK(ledger_schema_version=1),
    created_at timestamptz NOT NULL DEFAULT statement_timestamp(),
    input_hash text NOT NULL CHECK(btrim(input_hash)<>''),
    manifest_checksum text NOT NULL CHECK(manifest_checksum ~ '^[0-9a-f]{64}$'),
    manifest_json jsonb NOT NULL CHECK(jsonb_typeof(manifest_json)='object'),
    manifest_canonical_text text NOT NULL,
    plan_id uuid,
    plan_hash text CHECK(plan_hash IS NULL OR plan_hash ~ '^[0-9a-f]{64}$'),
    plan_json jsonb,
    plan_canonical_text text,
    stage text CHECK(stage IS NULL OR stage IN ('EXTRACTION','EVIDENCE_SELECTION','CLASSIFICATION','PLAN','SCORING')),
    request_id uuid,
    attempt_no integer CHECK(attempt_no>0),
    input_checksum text CHECK(input_checksum IS NULL OR input_checksum ~ '^[0-9a-f]{64}$'),
    plan_row_id uuid REFERENCES analysis_llm_ledger(id) ON DELETE RESTRICT,
    source_refs_json jsonb,
    transport_status text CHECK(transport_status IS NULL OR transport_status IN
        ('PREPARED','CLAIMED','DISPATCHING','SENT','RECEIVED','RECEIVED_NOT_STORED',
         'FAILED_NOT_SENT','UNKNOWN','CANCELLED','NOT_APPLICABLE')),
    validation_status text CHECK(validation_status IS NULL OR validation_status IN
        ('NOT_VALIDATED','VALIDATED','REVIEW_REQUIRED','REJECTED','NOT_APPLICABLE')),
    failure_kind text CHECK(failure_kind IS NULL OR failure_kind ~ '^[A-Z][A-Z0-9_]{0,79}$'),
    claim_owner text CHECK(claim_owner IS NULL OR claim_owner ~ '^[A-Za-z0-9_:/.-]{1,180}$'),
    claim_token uuid,
    lease_expires_at timestamptz,
    fencing_seq bigint CHECK(fencing_seq>=0),
    updated_at timestamptz,
    dispatching_at timestamptz,
    received_at timestamptz,
    completed_at timestamptz,
    wait_reason text,
    wait_since timestamptz,
    recovery_due_at timestamptz,
    recovery_approval_json jsonb,
    replay_approval_call_id uuid REFERENCES analysis_llm_ledger(id) ON DELETE RESTRICT,
    request_body_bytes bytea,
    request_body text,
    request_sha256 text CHECK(request_sha256 IS NULL OR request_sha256 ~ '^[0-9a-f]{64}$'),
    response_body_bytes bytea,
    response_envelope text,
    response_sha256 text CHECK(response_sha256 IS NULL OR response_sha256 ~ '^[0-9a-f]{64}$'),
    response_capture_complete boolean,
    response_capture_sha256 text,
    response_observed_bytes bigint CHECK(response_observed_bytes>=0),
    response_content_encoding text,
    model_content text,
    model_content_sha256 text,
    validated_result_json jsonb,
    validated_result_sha256 text,
    provider_request_id text CHECK(provider_request_id IS NULL OR provider_request_id ~ '^[A-Za-z0-9_:/.-]{1,200}$'),
    actual_model text CHECK(actual_model IS NULL OR actual_model ~ '^[A-Za-z0-9_:/.-]{1,200}$'),
    -- Normalized actual counts only; unknown provider metadata stays inside the purgeable envelope.
    usage_json jsonb CHECK(usage_json IS NULL OR (jsonb_typeof(usage_json)='object'
      AND usage_json-ARRAY['input_tokens','output_tokens','total_tokens','prompt_tokens','completion_tokens']='{}'::jsonb
      AND NOT jsonb_path_exists(usage_json,'$.* ? (@.type() != "number" || @ < 0 || @ % 1 != 0)'))),
    finish_reason text CHECK(finish_reason IS NULL OR finish_reason ~ '^[A-Za-z0-9_:/.-]{1,80}$'),
    access_blocked_at timestamptz,
    purge_invalidation_id uuid REFERENCES analysis_invalidations(id) ON DELETE RESTRICT,
    purged_at timestamptz,
    purge_reason text,
    CONSTRAINT ck_llm_manifest CHECK (
        manifest_canonical_text::jsonb=manifest_json AND
        fn_be3_llm_sha(convert_to(manifest_canonical_text,'UTF8'))=manifest_checksum),
    CONSTRAINT ck_llm_kind CHECK ((
        (kind='PLAN' AND plan_id IS NOT NULL AND plan_hash IS NOT NULL AND plan_json IS NOT NULL
         AND plan_canonical_text IS NOT NULL AND request_id IS NULL AND stage IS NULL
         AND attempt_no IS NULL AND input_checksum IS NULL AND plan_row_id IS NULL
         AND source_refs_json IS NULL AND transport_status IS NULL AND validation_status IS NULL
         AND fencing_seq IS NULL AND response_capture_complete IS NULL)
        OR (kind='CALL' AND plan_id IS NULL AND plan_hash IS NULL AND plan_json IS NULL
         AND plan_canonical_text IS NULL AND request_id IS NOT NULL AND stage IS NOT NULL
         AND attempt_no IS NOT NULL AND input_checksum IS NOT NULL AND source_refs_json IS NOT NULL
         AND transport_status IS NOT NULL AND validation_status IS NOT NULL AND fencing_seq IS NOT NULL
         AND updated_at IS NOT NULL AND response_capture_complete IS NOT NULL
         AND ((stage='SCORING' AND plan_row_id IS NOT NULL) OR (stage<>'SCORING' AND plan_row_id IS NULL)))) IS TRUE),
    CONSTRAINT ck_llm_claim CHECK ((num_nonnulls(claim_owner,claim_token,lease_expires_at) IN (0,3)) IS TRUE),
    CONSTRAINT ck_llm_purge CHECK ((purged_at IS NULL OR
        (kind='CALL' AND access_blocked_at IS NOT NULL AND purge_invalidation_id IS NOT NULL
         AND purge_reason IS NOT NULL AND request_body_bytes IS NULL AND request_body IS NULL
         AND response_body_bytes IS NULL AND response_envelope IS NULL AND model_content IS NULL
         AND validated_result_json IS NULL AND claim_token IS NULL)) IS TRUE),
    CONSTRAINT ck_llm_request_bytes CHECK ((request_body_bytes IS NULL OR
        (fn_be3_llm_sha(request_body_bytes)=request_sha256
         AND convert_to(request_body,'UTF8')=request_body_bytes)) IS TRUE),
    CONSTRAINT ck_llm_response_bytes CHECK ((response_body_bytes IS NULL OR
        fn_be3_llm_sha(response_body_bytes)=response_capture_sha256) IS TRUE),
    CONSTRAINT ck_llm_complete_response CHECK ((NOT COALESCE(response_capture_complete,false) OR
        (response_sha256 IS NOT NULL AND response_sha256=response_capture_sha256
         AND (response_body_bytes IS NOT NULL OR purged_at IS NOT NULL))) IS TRUE),
    CONSTRAINT ck_llm_validated CHECK ((validation_status IS DISTINCT FROM 'VALIDATED' OR
        (response_capture_complete AND (validated_result_json IS NOT NULL OR purged_at IS NOT NULL))) IS TRUE)
);

CREATE UNIQUE INDEX uq_llm_plan_id ON analysis_llm_ledger(plan_id) WHERE kind='PLAN';
CREATE UNIQUE INDEX uq_llm_plan_hash ON analysis_llm_ledger(plan_hash) WHERE kind='PLAN';
CREATE UNIQUE INDEX uq_llm_request_attempt ON analysis_llm_ledger(request_id,attempt_no) WHERE kind='CALL';
CREATE UNIQUE INDEX uq_llm_logical_attempt ON analysis_llm_ledger(analysis_id,stage,input_checksum,manifest_checksum,attempt_no) WHERE kind='CALL';
CREATE UNIQUE INDEX uq_llm_active_request ON analysis_llm_ledger(request_id)
    WHERE kind='CALL' AND transport_status IN ('CLAIMED','DISPATCHING','SENT');
CREATE UNIQUE INDEX uq_llm_consumed_approval ON analysis_llm_ledger(replay_approval_call_id) WHERE replay_approval_call_id IS NOT NULL;
CREATE INDEX ix_llm_plan_reuse ON analysis_llm_ledger(analysis_id,input_hash,manifest_checksum) WHERE kind='PLAN';
CREATE INDEX ix_llm_analysis ON analysis_llm_ledger(analysis_id);
CREATE INDEX ix_llm_request ON analysis_llm_ledger(request_id,attempt_no DESC) WHERE kind='CALL';
CREATE INDEX ix_llm_sources ON analysis_llm_ledger USING gin(source_refs_json) WHERE kind='CALL';
CREATE INDEX ix_llm_reuse ON analysis_llm_ledger(analysis_id,stage,input_checksum,manifest_checksum)
    WHERE kind='CALL' AND validation_status='VALIDATED' AND access_blocked_at IS NULL AND purged_at IS NULL;

ALTER TABLE company_opportunity_analyses
    ADD COLUMN execution_manifest_checksum text CHECK(execution_manifest_checksum IS NULL OR execution_manifest_checksum ~ '^[0-9a-f]{64}$'),
    ADD COLUMN adopted_plan_id uuid REFERENCES analysis_llm_ledger(id) ON DELETE RESTRICT;

CREATE FUNCTION fn_be3_llm_lock_analysis(analysis uuid) RETURNS void
LANGUAGE plpgsql VOLATILE SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE identity record;
BEGIN
    SELECT a.opportunity_revision_id,p.company_id,r.opportunity_id,a.data_basis
      INTO STRICT identity FROM "${flyway:defaultSchema}".company_opportunity_analyses a
      JOIN "${flyway:defaultSchema}".company_profile_revisions p ON p.id=a.company_profile_revision_id
      JOIN "${flyway:defaultSchema}".opportunity_revision r ON r.id=a.opportunity_revision_id WHERE a.id=analysis;
    PERFORM "${flyway:defaultSchema}".fn_be3_lock_revision_chain(ARRAY[identity.opportunity_revision_id],false);
    PERFORM id FROM "${flyway:defaultSchema}".companies WHERE id=identity.company_id FOR UPDATE;
    PERFORM "${flyway:defaultSchema}".fn_lock_company_opportunity_basis(identity.company_id,identity.opportunity_id,identity.data_basis);
    PERFORM id FROM "${flyway:defaultSchema}".current_recommendations WHERE company_id=identity.company_id
        AND opportunity_id=identity.opportunity_id AND data_basis=identity.data_basis FOR UPDATE;
    PERFORM id FROM "${flyway:defaultSchema}".company_opportunity_analyses WHERE id=analysis FOR UPDATE;
END;
$$;

CREATE FUNCTION fn_be3_llm_request_lock(request uuid) RETURNS void
LANGUAGE sql VOLATILE STRICT SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
    SELECT pg_advisory_xact_lock(hashtextextended('sai42/be3/llm/request/'||request::text,0))
$$;

CREATE FUNCTION fn_be3_llm_sources_usable(analysis uuid,refs jsonb) RETURNS boolean
LANGUAGE plpgsql STABLE SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE a record; entry jsonb; evidence uuid; available boolean;
BEGIN
    IF NOT "${flyway:defaultSchema}".fn_be3_llm_keys(refs,ARRAY['schema_version','companyProfile','evidence','resources'])
       OR refs->'schema_version' IS DISTINCT FROM '1'::jsonb
       OR "${flyway:defaultSchema}".fn_be3_llm_keys(refs->'companyProfile',ARRAY['revisionId','revisionEvidenceIds'],ARRAY['performanceRecordIds','usedValues']) IS DISTINCT FROM true
       OR jsonb_typeof(refs->'evidence') IS DISTINCT FROM 'array' OR jsonb_typeof(refs->'resources') IS DISTINCT FROM 'array'
       OR jsonb_typeof(refs#>'{companyProfile,revisionEvidenceIds}') IS DISTINCT FROM 'array' THEN RETURN false; END IF;
    SELECT x.*,p.company_id,p.profile_status,p.data_basis profile_basis INTO STRICT a
      FROM "${flyway:defaultSchema}".company_opportunity_analyses x JOIN "${flyway:defaultSchema}".company_profile_revisions p ON p.id=x.company_profile_revision_id
      WHERE x.id=analysis;
    IF refs#>>'{companyProfile,revisionId}' IS DISTINCT FROM a.company_profile_revision_id::text
       OR a.profile_status<>'FINALIZED' OR a.profile_basis<>a.data_basis THEN RETURN false; END IF;
    FOR entry IN SELECT value FROM jsonb_array_elements(refs#>'{companyProfile,revisionEvidenceIds}') LOOP
        evidence:=(entry#>>'{}')::uuid;
        IF NOT EXISTS(SELECT FROM "${flyway:defaultSchema}".company_profile_revision_evidence re JOIN "${flyway:defaultSchema}".company_evidence e ON e.id=re.company_evidence_id
            WHERE re.id=evidence AND re.company_profile_revision_id=a.company_profile_revision_id AND e.company_id=a.company_id)
           OR "${flyway:defaultSchema}".fn_be3_profile_evidence_usable(evidence,a.company_id,a.company_profile_revision_id,a.data_basis) IS DISTINCT FROM true
           THEN RETURN false; END IF;
        -- A currently excluded public source is blocked even when 055 remains AVAILABLE.
        IF to_regclass('"${flyway:defaultSchema}".company_profile_exclusions') IS NOT NULL THEN
            EXECUTE 'SELECT EXISTS(SELECT FROM "${flyway:defaultSchema}".company_profile_exclusions x WHERE x.company_id=$1
                AND "${flyway:defaultSchema}".fn_be3_evidence_matches_invalidation($2,$1,''COMPANY_COLLECTED_ITEM'',x.target_type||'':''||x.target_key))'
                INTO available USING a.company_id,evidence;
            IF available THEN RETURN false; END IF;
        END IF;
        -- Evidence may reference an old ACTIVE row while the stable item has since been deleted.
        IF EXISTS(SELECT FROM "${flyway:defaultSchema}".company_profile_revision_evidence re JOIN "${flyway:defaultSchema}".company_evidence e ON e.id=re.company_evidence_id
            JOIN "${flyway:defaultSchema}".user_supplements s ON s.id=e.user_supplement_id
            JOIN LATERAL (SELECT n.item_status FROM "${flyway:defaultSchema}".user_supplements n WHERE n.company_id=s.company_id AND n.item_id=s.item_id
                ORDER BY n.item_version DESC LIMIT 1) current_item ON true
            WHERE re.id=evidence AND current_item.item_status='DELETED') THEN RETURN false; END IF;
    END LOOP;
    FOR entry IN SELECT value FROM jsonb_array_elements(refs->'evidence') LOOP
        IF NOT "${flyway:defaultSchema}".fn_be3_llm_keys(entry,ARRAY['domain','evidenceId','fragmentId','textSha256'])
            OR COALESCE(entry->>'domain','') NOT IN ('COMPANY','NOTICE') OR COALESCE(btrim(entry->>'fragmentId'),'')=''
            OR COALESCE(entry->>'textSha256','') !~ '^[0-9a-f]{64}$'
            OR COALESCE(entry->>'evidenceId','') !~ '^[0-9a-f-]{36}$' THEN RETURN false; END IF;
        IF entry->>'domain'='COMPANY' AND NOT (refs#>'{companyProfile,revisionEvidenceIds}') @> jsonb_build_array(entry->>'evidenceId') THEN RETURN false; END IF;
    END LOOP;
    IF refs->'companyProfile' ? 'performanceRecordIds' THEN
        IF jsonb_typeof(refs#>'{companyProfile,performanceRecordIds}') IS DISTINCT FROM 'array' THEN RETURN false; END IF;
        FOR entry IN SELECT value FROM jsonb_array_elements(refs#>'{companyProfile,performanceRecordIds}') LOOP
            IF NOT EXISTS(SELECT FROM "${flyway:defaultSchema}".company_projects p WHERE p.id=(entry#>>'{}')::uuid AND p.company_id=a.company_id)
               OR EXISTS(SELECT FROM "${flyway:defaultSchema}".company_profile_exclusions x WHERE x.company_id=a.company_id
                    AND x.target_type='PERFORMANCE_RECORD' AND x.target_key=entry#>>'{}') THEN RETURN false; END IF;
        END LOOP;
    END IF;
    IF refs->'companyProfile' ? 'usedValues' THEN
        IF jsonb_typeof(refs#>'{companyProfile,usedValues}') IS DISTINCT FROM 'array' THEN RETURN false; END IF;
        FOR entry IN SELECT value FROM jsonb_array_elements(refs#>'{companyProfile,usedValues}') LOOP
            IF NOT "${flyway:defaultSchema}".fn_be3_llm_keys(entry,ARRAY['field','scope']) OR COALESCE(entry->>'field','')=''
               OR jsonb_typeof(entry->'scope') IS DISTINCT FROM 'object'
               OR EXISTS(SELECT FROM "${flyway:defaultSchema}".company_profile_exclusions x WHERE x.company_id=a.company_id AND
                 x.target_type='PROFILE_VALUE' AND x.target_key=entry->>'field'||'|'||"${flyway:defaultSchema}".fn_scope_key(entry->'scope')) THEN RETURN false; END IF;
        END LOOP;
    END IF;
    FOR entry IN SELECT value FROM jsonb_array_elements(refs->'resources') LOOP
        IF NOT "${flyway:defaultSchema}".fn_be3_llm_keys(entry,ARRAY['type','id']) OR COALESCE(entry->>'id','')='' THEN RETURN false; END IF;
        IF entry->>'type' IN ('COMPANY_DOCUMENT','COMPANY_PROFILE_ITEM') THEN
            IF a.data_basis<>'COMPANY_SHARED' THEN RETURN false; END IF;
            IF entry->>'type'='COMPANY_DOCUMENT' THEN
                SELECT EXISTS(SELECT FROM "${flyway:defaultSchema}".company_documents WHERE id=(entry->>'id')::uuid
                    AND company_id=a.company_id AND document_status<>'DELETED') INTO available;
            ELSE
                SELECT EXISTS(SELECT FROM "${flyway:defaultSchema}".user_supplements s WHERE s.company_id=a.company_id AND s.item_id=(entry->>'id')::uuid
                    AND s.item_status='ACTIVE' AND NOT EXISTS(SELECT FROM "${flyway:defaultSchema}".user_supplements n
                        WHERE n.company_id=s.company_id AND n.item_id=s.item_id AND n.item_version>s.item_version)) INTO available;
            END IF;
            IF NOT available THEN RETURN false; END IF;
        ELSIF entry->>'type'='COMPANY_COLLECTED_ITEM' THEN
            IF position(':' in entry->>'id')=0 OR EXISTS(SELECT FROM "${flyway:defaultSchema}".company_profile_exclusions x WHERE x.company_id=a.company_id
                AND x.target_type||':'||x.target_key=entry->>'id') THEN RETURN false; END IF;
        ELSIF entry->>'type'='NOTICE_DOCUMENT' THEN
            SELECT EXISTS(SELECT FROM "${flyway:defaultSchema}".document d JOIN "${flyway:defaultSchema}".stored_object o ON o.id=d.stored_object_id
                WHERE d.id=(entry->>'id')::uuid AND d.opportunity_revision_id=a.opportunity_revision_id
                  AND d.download_status='DOWNLOADED' AND o.storage_status='STORED') INTO available;
            IF NOT available THEN RETURN false; END IF;
        ELSE RETURN false;
        END IF;
    END LOOP;
    RETURN true;
EXCEPTION WHEN invalid_text_representation OR no_data_found THEN RETURN false;
END;
$$;

-- Restarts resume validation/reuse of the stored response, not a second paid request.
-- Private backend role only; normal metadata SELECT cannot expose artifacts.
CREATE FUNCTION sp_be3_llm_read_call(call_id uuid) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE c "${flyway:defaultSchema}".analysis_llm_ledger%ROWTYPE;
BEGIN
    IF "${flyway:defaultSchema}".fn_be3_llm_role_allowed('WORKER') IS DISTINCT FROM true AND
       "${flyway:defaultSchema}".fn_be3_llm_role_allowed('RECOVERY') IS DISTINCT FROM true THEN
        RAISE EXCEPTION 'LLM artifact access denied' USING ERRCODE='42501'; END IF;
    SELECT * INTO STRICT c FROM "${flyway:defaultSchema}".analysis_llm_ledger WHERE id=call_id AND kind='CALL';
    PERFORM "${flyway:defaultSchema}".fn_be3_llm_lock_analysis(c.analysis_id);
    PERFORM "${flyway:defaultSchema}".fn_be3_llm_request_lock(c.request_id);
    SELECT * INTO STRICT c FROM "${flyway:defaultSchema}".analysis_llm_ledger WHERE id=call_id FOR SHARE;
    IF c.access_blocked_at IS NOT NULL OR c.purged_at IS NOT NULL OR
       "${flyway:defaultSchema}".fn_be3_llm_sources_usable(c.analysis_id,c.source_refs_json) IS DISTINCT FROM true THEN
        RAISE EXCEPTION 'LLM artifact source/access blocked' USING ERRCODE='42501'; END IF;
    RETURN to_jsonb(c);
END $$;

CREATE FUNCTION sp_be3_llm_read_plan(plan_row uuid) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE p "${flyway:defaultSchema}".analysis_llm_ledger%ROWTYPE;
BEGIN
    IF "${flyway:defaultSchema}".fn_be3_llm_role_allowed('WORKER') IS DISTINCT FROM true AND
       "${flyway:defaultSchema}".fn_be3_llm_role_allowed('RECOVERY') IS DISTINCT FROM true THEN
        RAISE EXCEPTION 'LLM plan access denied' USING ERRCODE='42501'; END IF;
    SELECT * INTO STRICT p FROM "${flyway:defaultSchema}".analysis_llm_ledger WHERE id=plan_row AND kind='PLAN';
    PERFORM "${flyway:defaultSchema}".fn_be3_llm_lock_analysis(p.analysis_id);
    SELECT * INTO STRICT p FROM "${flyway:defaultSchema}".analysis_llm_ledger WHERE id=plan_row FOR SHARE;
    IF NOT EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_llm_ledger c WHERE c.kind='CALL' AND c.stage='CLASSIFICATION'
        AND c.analysis_id=p.analysis_id AND c.request_id=(p.plan_json->>'classificationRequestId')::uuid
        AND c.validation_status='VALIDATED' AND c.purged_at IS NULL AND c.access_blocked_at IS NULL
        AND c.manifest_checksum=p.manifest_checksum
        AND "${flyway:defaultSchema}".fn_be3_llm_sources_usable(p.analysis_id,c.source_refs_json) IS TRUE) THEN
        RAISE EXCEPTION 'Retained plan cannot reuse blocked/deleted input' USING ERRCODE='42501'; END IF;
    RETURN jsonb_build_object('id',p.id,'plan_json',p.plan_json,'plan_canonical_text',p.plan_canonical_text,
        'plan_hash',p.plan_hash,'manifest_json',p.manifest_json,'manifest_canonical_text',p.manifest_canonical_text,
        'manifest_checksum',p.manifest_checksum);
END $$;

CREATE FUNCTION fn_be3_llm_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE immutable_columns text[]:=ARRAY['updated_at','transport_status','validation_status','failure_kind',
    'claim_owner','claim_token','lease_expires_at','fencing_seq','dispatching_at','received_at','completed_at',
    'wait_reason','wait_since','recovery_due_at','recovery_approval_json','request_body_bytes','request_body','request_sha256',
    'response_body_bytes','response_envelope','response_sha256','response_capture_complete','response_capture_sha256',
    'response_observed_bytes','response_content_encoding','model_content','model_content_sha256','validated_result_json',
    'validated_result_sha256','provider_request_id','actual_model','usage_json','finish_reason',
    'access_blocked_at','purge_invalidation_id','purged_at','purge_reason']; col text;
BEGIN
    IF NOT "${flyway:defaultSchema}".fn_be3_is_table_owner(TG_RELID) THEN RAISE EXCEPTION 'LLM ledger requires trusted workflow' USING ERRCODE='42501'; END IF;
    IF TG_OP='DELETE' THEN RAISE EXCEPTION 'LLM metadata cannot be deleted' USING ERRCODE='23514'; END IF;
    IF TG_OP='UPDATE' THEN
        IF OLD.kind='PLAN' OR (to_jsonb(OLD)-immutable_columns) IS DISTINCT FROM (to_jsonb(NEW)-immutable_columns) THEN
            RAISE EXCEPTION 'Immutable LLM identity/plan changed' USING ERRCODE='23514'; END IF;
        IF OLD.access_blocked_at IS NOT NULL AND NEW.access_blocked_at IS DISTINCT FROM OLD.access_blocked_at THEN
            RAISE EXCEPTION 'LLM access cannot be restored' USING ERRCODE='23514'; END IF;
        IF OLD.purged_at IS NOT NULL AND (NEW.purged_at IS DISTINCT FROM OLD.purged_at OR
            num_nonnulls(NEW.request_body_bytes,NEW.request_body,NEW.response_body_bytes,NEW.response_envelope,
                NEW.model_content,NEW.validated_result_json)>0) THEN
            RAISE EXCEPTION 'Purged LLM payload cannot be refilled' USING ERRCODE='23514'; END IF;
        IF NEW.fencing_seq<OLD.fencing_seq THEN RAISE EXCEPTION 'Fence cannot decrease' USING ERRCODE='23514'; END IF;
        IF NEW.purged_at IS NULL THEN
            FOREACH col IN ARRAY ARRAY['request_body_bytes','request_body','request_sha256','response_body_bytes',
                'response_envelope','response_sha256','model_content','model_content_sha256',
                'validated_result_json','validated_result_sha256','recovery_approval_json'] LOOP
                IF to_jsonb(OLD)->col IS DISTINCT FROM 'null'::jsonb AND (to_jsonb(OLD)->col) IS DISTINCT FROM (to_jsonb(NEW)->col) THEN
                    RAISE EXCEPTION 'LLM payload/approval is write-once' USING ERRCODE='23514'; END IF;
            END LOOP;
        END IF;
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER tg_be3_llm_ledger_guard BEFORE INSERT OR UPDATE OR DELETE ON analysis_llm_ledger
    FOR EACH ROW EXECUTE FUNCTION fn_be3_llm_guard();

CREATE FUNCTION sp_be3_llm_register_plan(analysis uuid,plan jsonb,canonical_text text,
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
       OR "${flyway:defaultSchema}".fn_be3_llm_keys(plan->'eligibility',ARRAY['summary','judgments','reviewRequired']) IS DISTINCT FROM true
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

CREATE FUNCTION fn_be3_llm_scoring_valid(plan jsonb,result jsonb) RETURNS boolean
LANGUAGE plpgsql IMMUTABLE SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE item jsonb; expected jsonb; official boolean; array_name text; seen text[]; cap numeric; ref jsonb;
BEGIN
    IF NOT "${flyway:defaultSchema}".fn_be3_llm_keys(result,ARRAY['scoringRequestId','planHash','officialScores','bonusScores','inputLimitations'])
       OR result->>'planHash' IS DISTINCT FROM plan->>'planHash' OR jsonb_typeof(result->'inputLimitations') IS DISTINCT FROM 'array'
       OR COALESCE(result->>'scoringRequestId','') !~ '^[0-9a-f-]{36}$' THEN RETURN false; END IF;
    PERFORM (result->>'scoringRequestId')::uuid;
    IF EXISTS(SELECT FROM jsonb_array_elements(result->'inputLimitations') WHERE
       jsonb_typeof(value)<>'string' OR COALESCE(btrim(value#>>'{}'),'')='') THEN RETURN false; END IF;
    FOREACH array_name IN ARRAY ARRAY['officialScores','bonusScores'] LOOP
        official:=array_name='officialScores'; seen:=ARRAY[]::text[];
        IF jsonb_typeof(result->array_name)<>'array' THEN RETURN false; END IF;
        FOR item IN SELECT value FROM jsonb_array_elements(result->array_name) LOOP
            IF NOT "${flyway:defaultSchema}".fn_be3_llm_keys(item,ARRAY['itemRef','status','score','reason','evidence'])
               OR item->>'itemRef'=ANY(seen) OR COALESCE(btrim(item->>'reason'),'')=''
               OR jsonb_typeof(item->'evidence') IS DISTINCT FROM 'array' THEN RETURN false; END IF;
            seen:=array_append(seen,item->>'itemRef');
            SELECT value INTO expected FROM jsonb_array_elements(plan->CASE WHEN official THEN 'officialItems' ELSE 'bonusItems' END)
             WHERE value->>CASE WHEN official THEN 'criterionId' ELSE 'criterionCode' END=item->>'itemRef'
               AND (NOT official OR value->'evaluable'='true'::jsonb);
            IF expected IS NULL THEN RETURN false; END IF;
            cap:=(expected->>CASE WHEN official THEN 'maxScore' ELSE 'cap' END)::numeric;
            IF item->>'status'='EVALUATED' THEN
                IF jsonb_typeof(item->'score')<>'number' OR (item->>'score')::numeric<0 OR (item->>'score')::numeric>cap
                   OR jsonb_array_length(item->'evidence')=0 OR official AND expected->>'evaluable'<>'true' THEN RETURN false; END IF;
            ELSIF item->>'status'='NOT_EVALUABLE' THEN
                IF item->'score' IS DISTINCT FROM 'null'::jsonb THEN RETURN false; END IF;
            ELSE RETURN false;
            END IF;
            FOR ref IN SELECT value FROM jsonb_array_elements(item->'evidence') LOOP
                IF ref->>'domain'<>'COMPANY' OR NOT (expected->'allowedEvidence') @> jsonb_build_array(ref) THEN RETURN false; END IF;
            END LOOP;
        END LOOP;
        IF cardinality(seen)<>(SELECT count(*) FROM jsonb_array_elements(plan->CASE WHEN official THEN 'officialItems' ELSE 'bonusItems' END)
             WHERE NOT official OR value->'evaluable'='true'::jsonb) THEN RETURN false; END IF;
    END LOOP;
    RETURN true;
EXCEPTION WHEN data_exception THEN RETURN false;
END;
$$;

CREATE FUNCTION sp_be3_llm_record_call(p_request_id uuid,p_attempt_no integer,p_transition text,payload jsonb)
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
        IF a.execution_manifest_checksum IS NOT NULL AND a.execution_manifest_checksum IS DISTINCT FROM payload->>'manifestChecksum' THEN
            RAISE EXCEPTION 'Analysis manifest changed' USING ERRCODE='23514'; END IF;
        UPDATE "${flyway:defaultSchema}".company_opportunity_analyses SET execution_manifest_checksum=payload->>'manifestChecksum' WHERE id=analysis;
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

CREATE FUNCTION fn_check_model_output_json(doc jsonb) RETURNS boolean
LANGUAGE plpgsql IMMUTABLE SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
BEGIN
    RETURN COALESCE("${flyway:defaultSchema}".fn_be3_llm_keys(doc,ARRAY['schema_version','result_kind','planRowId','planId','planHash',
        'manifestChecksum','scoringCallId','officialScores','bonusScores','inputLimitations'])
        AND doc->'schema_version'='1'::jsonb AND doc->>'result_kind'='LLM_ASSESSMENT'
        AND COALESCE(doc->>'planRowId','') ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        AND COALESCE(doc->>'planId','') ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        AND COALESCE(doc->>'scoringCallId','') ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        AND (doc->>'planHash') ~ '^[0-9a-f]{64}$' AND (doc->>'manifestChecksum') ~ '^[0-9a-f]{64}$'
        AND jsonb_typeof(doc->'officialScores')='array' AND jsonb_typeof(doc->'bonusScores')='array'
        AND jsonb_typeof(doc->'inputLimitations')='array',false);
END;
$$;
ALTER TABLE company_opportunity_analyses ADD CONSTRAINT ck_be3_llm_model_output CHECK
    ((model_output_json IS NULL OR
      execution_manifest_checksum IS NULL AND COALESCE(model_output_json->>'result_kind','')<>'LLM_ASSESSMENT' OR
      execution_manifest_checksum IS NOT NULL AND fn_check_model_output_json(model_output_json)) IS TRUE);
ALTER TABLE company_opportunity_analyses ADD CONSTRAINT ck_be3_adopted_manifest CHECK
    (adopted_plan_id IS NULL OR execution_manifest_checksum IS NOT NULL);

CREATE FUNCTION fn_be3_llm_analysis_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE p "${flyway:defaultSchema}".analysis_llm_ledger%ROWTYPE; c "${flyway:defaultSchema}".analysis_llm_ledger%ROWTYPE;
BEGIN
    IF TG_OP='UPDATE' AND OLD.execution_manifest_checksum IS NOT NULL AND NEW.execution_manifest_checksum IS DISTINCT FROM OLD.execution_manifest_checksum THEN
        RAISE EXCEPTION 'LLM configuration cannot change' USING ERRCODE='23514'; END IF;
    IF TG_OP='UPDATE' AND NEW.adopted_plan_id IS DISTINCT FROM OLD.adopted_plan_id AND NOT "${flyway:defaultSchema}".fn_be3_is_table_owner(TG_RELID) THEN
        RAISE EXCEPTION 'Only finalization adopts plans' USING ERRCODE='42501'; END IF;
    -- Invalidation must still work after CALL purge; adopted data stays immutable.
    IF TG_OP='UPDATE' AND OLD.analysis_status='SUCCEEDED' THEN
        IF (NEW.adopted_plan_id,NEW.model_output_json,NEW.execution_manifest_checksum) IS DISTINCT FROM
           (OLD.adopted_plan_id,OLD.model_output_json,OLD.execution_manifest_checksum) THEN
            RAISE EXCEPTION 'Adopted result is immutable' USING ERRCODE='23514'; END IF;
        RETURN NEW;
    END IF;
    IF NEW.execution_manifest_checksum IS NOT NULL AND NEW.analysis_status='SUCCEEDED' THEN
        IF NOT "${flyway:defaultSchema}".fn_be3_is_table_owner(TG_RELID) OR "${flyway:defaultSchema}".fn_check_model_output_json(NEW.model_output_json) IS DISTINCT FROM true THEN
            RAISE EXCEPTION 'LLM success requires trusted finalization/output' USING ERRCODE='42501'; END IF;
        IF EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_llm_ledger l WHERE l.analysis_id=NEW.id AND l.kind='PLAN'
            AND l.plan_json#>'{eligibility,reviewRequired}'='true'::jsonb) THEN
            RAISE EXCEPTION 'Unresolved gate review prevents LLM finalization' USING ERRCODE='23514'; END IF;
        SELECT * INTO p FROM "${flyway:defaultSchema}".analysis_llm_ledger WHERE id=(NEW.model_output_json->>'planRowId')::uuid;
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
    ELSIF NEW.adopted_plan_id IS NOT NULL THEN
        RAISE EXCEPTION 'A running analysis has no adopted plan' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER tg_be3_llm_analysis_guard BEFORE INSERT OR UPDATE ON company_opportunity_analyses
    FOR EACH ROW EXECUTE FUNCTION fn_be3_llm_analysis_guard();

CREATE OR REPLACE FUNCTION fn_be3_llm_invalidation_targets(kind text,target text,company uuid)
RETURNS TABLE(analysis_id uuid,company_id uuid,opportunity_id uuid,data_basis text,opportunity_revision_id uuid)
LANGUAGE sql STABLE SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
    SELECT DISTINCT a.id,p.company_id,r.opportunity_id,a.data_basis::text,a.opportunity_revision_id
    FROM "${flyway:defaultSchema}".analysis_llm_ledger l JOIN "${flyway:defaultSchema}".company_opportunity_analyses a ON a.id=l.analysis_id
    JOIN "${flyway:defaultSchema}".company_profile_revisions p ON p.id=a.company_profile_revision_id
    JOIN "${flyway:defaultSchema}".opportunity_revision r ON r.id=a.opportunity_revision_id
    WHERE l.kind='CALL' AND p.company_id=company AND
      (EXISTS(SELECT FROM jsonb_array_elements_text(l.source_refs_json#>'{companyProfile,revisionEvidenceIds}') e
          WHERE "${flyway:defaultSchema}".fn_be3_evidence_matches_invalidation(e.value::uuid,$3,$1,$2))
       OR EXISTS(SELECT FROM jsonb_array_elements(l.source_refs_json->'resources') e
          WHERE e->>'type'=$1 AND e->>'id'=$2)
       OR $1='COMPANY_COLLECTED_ITEM' AND split_part(target,':',1)='PERFORMANCE_RECORD'
          AND (l.source_refs_json#>'{companyProfile,performanceRecordIds}') @> jsonb_build_array(substr(target,position(':' in target)+1))
       OR $1='COMPANY_COLLECTED_ITEM' AND split_part(target,':',1)='PROFILE_VALUE' AND EXISTS(
          SELECT FROM jsonb_array_elements(COALESCE(l.source_refs_json#>'{companyProfile,usedValues}','[]'::jsonb)) v
          WHERE v->>'field'||'|'||"${flyway:defaultSchema}".fn_scope_key(v->'scope')=substr(target,position(':' in target)+1)))
$$;

CREATE FUNCTION sp_be3_llm_purge(p_invalidation_id uuid,p_reason text,p_company_id uuid,
    p_target_type text,p_target_id text,p_occurred_at timestamptz)
RETURNS TABLE(newly_blocked_call_count bigint,newly_purged_call_count bigint)
LANGUAGE plpgsql SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE request uuid; ids uuid[]; event "${flyway:defaultSchema}".analysis_invalidations%ROWTYPE;
BEGIN
    -- Internal only: never grant this entry point directly to the app/worker.
    IF session_user<>pg_get_userbyid((SELECT relowner FROM pg_class WHERE oid='"${flyway:defaultSchema}".analysis_llm_ledger'::regclass))
        AND current_user<>pg_get_userbyid((SELECT relowner FROM pg_class WHERE oid='"${flyway:defaultSchema}".analysis_llm_ledger'::regclass)) THEN
        RAISE EXCEPTION 'Trusted invalidation workflow required' USING ERRCODE='42501'; END IF;
    SELECT * INTO STRICT event FROM "${flyway:defaultSchema}".analysis_invalidations WHERE id=p_invalidation_id;
    IF (event.reason::text,event.company_id,event.target_type::text,event.target_id::text,event.occurred_at)
        IS DISTINCT FROM (p_reason,p_company_id,p_target_type,p_target_id,p_occurred_at) THEN
        RAISE EXCEPTION 'Purge event identity mismatch' USING ERRCODE='23514'; END IF;
    IF p_target_type NOT IN ('COMPANY_PROFILE_ITEM','COMPANY_DOCUMENT','COMPANY_COLLECTED_ITEM') THEN
        newly_blocked_call_count:=0; newly_purged_call_count:=0; RETURN NEXT; RETURN;
    END IF;
    SELECT array_agg(l.id ORDER BY l.id) INTO ids FROM "${flyway:defaultSchema}".analysis_llm_ledger l
    WHERE l.kind='CALL' AND l.analysis_id IN (
        SELECT analysis_id FROM "${flyway:defaultSchema}".fn_be3_llm_invalidation_targets(p_target_type,p_target_id,p_company_id));
    -- Filter each call, not every unrelated call in the same analysis.
    SELECT array_agg(l.id ORDER BY l.id) INTO ids FROM "${flyway:defaultSchema}".analysis_llm_ledger l WHERE l.id=ANY(ids) AND (
        EXISTS(SELECT FROM jsonb_array_elements_text(l.source_refs_json#>'{companyProfile,revisionEvidenceIds}') e
            WHERE "${flyway:defaultSchema}".fn_be3_evidence_matches_invalidation(e.value::uuid,p_company_id,p_target_type,p_target_id))
        OR EXISTS(SELECT FROM jsonb_array_elements(l.source_refs_json->'resources') e WHERE e->>'type'=p_target_type AND e->>'id'=p_target_id)
        OR p_target_type='COMPANY_COLLECTED_ITEM' AND split_part(p_target_id,':',1)='PERFORMANCE_RECORD'
            AND (l.source_refs_json#>'{companyProfile,performanceRecordIds}') @> jsonb_build_array(substr(p_target_id,position(':' in p_target_id)+1))
        OR p_target_type='COMPANY_COLLECTED_ITEM' AND split_part(p_target_id,':',1)='PROFILE_VALUE' AND EXISTS(
            SELECT FROM jsonb_array_elements(COALESCE(l.source_refs_json#>'{companyProfile,usedValues}','[]'::jsonb)) v
            WHERE v->>'field'||'|'||"${flyway:defaultSchema}".fn_scope_key(v->'scope')=substr(p_target_id,position(':' in p_target_id)+1)));
    FOR request IN SELECT DISTINCT request_id FROM "${flyway:defaultSchema}".analysis_llm_ledger WHERE id=ANY(ids) ORDER BY request_id LOOP
        PERFORM "${flyway:defaultSchema}".fn_be3_llm_request_lock(request);
    END LOOP;
    PERFORM id FROM "${flyway:defaultSchema}".analysis_llm_ledger WHERE id=ANY(ids) ORDER BY id FOR UPDATE;
    SELECT count(*) FILTER(WHERE access_blocked_at IS NULL),count(*) FILTER(WHERE purged_at IS NULL)
      INTO newly_blocked_call_count,newly_purged_call_count FROM "${flyway:defaultSchema}".analysis_llm_ledger WHERE id=ANY(ids);
    UPDATE "${flyway:defaultSchema}".analysis_llm_ledger SET access_blocked_at=COALESCE(access_blocked_at,statement_timestamp()),
        purge_invalidation_id=COALESCE(purge_invalidation_id,p_invalidation_id),purge_reason=COALESCE(purge_reason,p_reason),
        purged_at=COALESCE(purged_at,statement_timestamp()),request_body_bytes=NULL,request_body=NULL,
        response_body_bytes=NULL,response_envelope=NULL,model_content=NULL,validated_result_json=NULL,
        claim_owner=NULL,claim_token=NULL,lease_expires_at=NULL,fencing_seq=fencing_seq+1,updated_at=statement_timestamp()
      WHERE id=ANY(ids) AND purged_at IS NULL;
    RETURN NEXT;
END;
$$;

-- Installation remains inactive, including default-ACL grants. 13 is owner-only and opt-in.
REVOKE ALL ON TABLE analysis_llm_ledger FROM PUBLIC;
DO $llm_acl$
DECLARE f record; grant_row record;
BEGIN
    FOR grant_row IN SELECT DISTINCT pg_get_userbyid(x.grantee) role_name
      FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) x WHERE c.oid='"${flyway:defaultSchema}".analysis_llm_ledger'::regclass
        AND x.grantee<>0 AND x.grantee<>c.relowner LOOP
        EXECUTE format('REVOKE ALL ON TABLE "${flyway:defaultSchema}".analysis_llm_ledger FROM %I',grant_row.role_name);
    END LOOP;
    FOR f IN SELECT p.oid::regprocedure signature FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
      WHERE n.nspname='${flyway:defaultSchema}' AND (p.proname LIKE 'fn_be3_llm_%' OR p.proname LIKE 'sp_be3_llm_%' OR p.proname='fn_check_model_output_json') LOOP
        EXECUTE format('REVOKE ALL ON FUNCTION %s FROM PUBLIC',f.signature);
        FOR grant_row IN SELECT DISTINCT pg_get_userbyid(x.grantee) role_name FROM pg_proc p
          CROSS JOIN LATERAL aclexplode(p.proacl) x WHERE p.oid=f.signature::oid AND x.grantee<>0 AND x.grantee<>p.proowner LOOP
            EXECUTE format('REVOKE ALL ON FUNCTION %s FROM %I',f.signature,grant_row.role_name);
        END LOOP;
    END LOOP;
    IF EXISTS(SELECT FROM pg_roles WHERE rolname='sai42_app') THEN
        IF has_table_privilege('sai42_app','"${flyway:defaultSchema}".analysis_llm_ledger','SELECT,INSERT,UPDATE,DELETE,TRUNCATE') OR
           has_any_column_privilege('sai42_app','"${flyway:defaultSchema}".analysis_llm_ledger','SELECT,INSERT,UPDATE') THEN
            RAISE EXCEPTION 'Inherited app ACL prevents inactive ledger installation' USING ERRCODE='42501'; END IF;
        FOR f IN SELECT p.oid::regprocedure signature FROM pg_proc p WHERE p.pronamespace='${flyway:defaultSchema}'::regnamespace
            AND (p.proname LIKE 'fn_be3_llm_%' OR p.proname LIKE 'sp_be3_llm_%'
                 OR p.proname IN ('fn_check_model_output_json','sp_invalidate_analyses','fn_be3_evidence_matches_invalidation')) LOOP
            IF has_function_privilege('sai42_app',f.signature,'EXECUTE') THEN
                RAISE EXCEPTION 'Inherited app EXECUTE prevents inactive LLM installation: %',f.signature USING ERRCODE='42501'; END IF;
        END LOOP;
    END IF;
END;
$llm_acl$;

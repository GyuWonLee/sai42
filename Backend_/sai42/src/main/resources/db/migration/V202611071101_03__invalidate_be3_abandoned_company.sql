-- BE1 122: retire the old COMPANY_SHARED workspace before removing member data.
ALTER DOMAIN d_invalidation_reason DROP CONSTRAINT d_invalidation_reason_check;
ALTER DOMAIN d_invalidation_reason ADD CONSTRAINT d_invalidation_reason_check CHECK (VALUE IN
    ('COMPANY_EVIDENCE_DELETED','COMPANY_PROFILE_ITEM_DELETED','ADMIN_AUTHORITY_REVOKED','NOTICE_CANCELLED','COMPANY_ABANDONED'));
ALTER DOMAIN d_invalidation_target_type DROP CONSTRAINT ck_invalidation_target_type;
ALTER DOMAIN d_invalidation_target_type ADD CONSTRAINT ck_invalidation_target_type CHECK (VALUE IN
    ('COMPANY_DOCUMENT','COMPANY_PROFILE_ITEM','COMPANY_COLLECTED_ITEM','COMPANY_MEMBER','NOTICE','COMPANY'));
ALTER TABLE analysis_invalidations DROP CONSTRAINT ck_invalidation_reason_target;
ALTER TABLE analysis_invalidations
    ADD COLUMN abandoned_profile_revision_no bigint,
    ADD CONSTRAINT ck_invalidation_reason_target CHECK ((reason::text,target_type::text) IN (
        ('COMPANY_EVIDENCE_DELETED','COMPANY_DOCUMENT'),('COMPANY_PROFILE_ITEM_DELETED','COMPANY_PROFILE_ITEM'),
        ('COMPANY_PROFILE_ITEM_DELETED','COMPANY_COLLECTED_ITEM'),('ADMIN_AUTHORITY_REVOKED','COMPANY_MEMBER'),
        ('NOTICE_CANCELLED','NOTICE'),('COMPANY_ABANDONED','COMPANY'))),
    ADD CONSTRAINT ck_invalidation_abandoned_scope CHECK (
        (reason='COMPANY_ABANDONED')=(abandoned_profile_revision_no IS NOT NULL)
        AND (reason<>'COMPANY_ABANDONED' OR (
            company_id IS NOT NULL AND target_id=company_id::text
            AND data_basis IS NOT DISTINCT FROM 'COMPANY_SHARED' AND requested_by_module='BE1'
            AND abandoned_profile_revision_no>=0)));


CREATE OR REPLACE FUNCTION fn_be3_invalidation_targets(kind text,target text,company uuid)
RETURNS TABLE(analysis_id uuid,company_id uuid,opportunity_id uuid,data_basis text,opportunity_revision_id uuid)
LANGUAGE sql STABLE SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
 SELECT DISTINCT a.id,cr.company_id,cr.opportunity_id,cr.data_basis::text,a.opportunity_revision_id
 FROM "${flyway:defaultSchema}".current_recommendations cr JOIN "${flyway:defaultSchema}".company_opportunity_analyses a ON a.id=cr.analysis_id
 WHERE a.publication_outcome='PUBLISHED' AND a.current_validity IN ('CURRENT','REVIEW_REQUIRED') AND
 ((kind='NOTICE' AND cr.opportunity_id::text=target) OR
  (kind NOT IN ('NOTICE','COMPANY') AND cr.company_id=company
  AND (kind='COMPANY_COLLECTED_ITEM' OR cr.data_basis='COMPANY_SHARED') AND EXISTS(
   SELECT FROM "${flyway:defaultSchema}".analysis_evidence_links l WHERE l.analysis_id=a.id AND
    "${flyway:defaultSchema}".fn_be3_evidence_matches_invalidation(l.company_profile_revision_evidence_id,company,kind,target))))
 UNION
 SELECT a.id,p.company_id,r.opportunity_id,a.data_basis::text,a.opportunity_revision_id
 FROM "${flyway:defaultSchema}".company_opportunity_analyses a
 JOIN "${flyway:defaultSchema}".company_profile_revisions p ON p.id=a.company_profile_revision_id
 JOIN "${flyway:defaultSchema}".opportunity_revision r ON r.id=a.opportunity_revision_id
 WHERE kind='COMPANY' AND p.company_id=company AND target=company::text AND a.data_basis='COMPANY_SHARED'
   AND a.publication_outcome='PUBLISHED' AND a.current_validity IN ('CURRENT','REVIEW_REQUIRED')
$$;

CREATE OR REPLACE FUNCTION fn_be3_llm_invalidation_targets(kind text,target text,company uuid)
RETURNS TABLE(analysis_id uuid,company_id uuid,opportunity_id uuid,data_basis text,opportunity_revision_id uuid)
LANGUAGE sql STABLE SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
    SELECT DISTINCT a.id,p.company_id,r.opportunity_id,a.data_basis::text,a.opportunity_revision_id
    FROM "${flyway:defaultSchema}".analysis_llm_ledger l JOIN "${flyway:defaultSchema}".company_opportunity_analyses a ON a.id=l.analysis_id
    JOIN "${flyway:defaultSchema}".company_profile_revisions p ON p.id=a.company_profile_revision_id
    JOIN "${flyway:defaultSchema}".opportunity_revision r ON r.id=a.opportunity_revision_id
    WHERE l.kind='CALL' AND p.company_id=company AND
      (CASE WHEN $1='COMPANY' THEN target=company::text AND a.data_basis='COMPANY_SHARED' ELSE
       EXISTS(SELECT FROM jsonb_array_elements_text(l.source_refs_json#>'{companyProfile,revisionEvidenceIds}') e
          WHERE "${flyway:defaultSchema}".fn_be3_evidence_matches_invalidation(e.value::uuid,$3,$1,$2))
       OR EXISTS(SELECT FROM jsonb_array_elements(l.source_refs_json->'resources') e
          WHERE e->>'type'=$1 AND e->>'id'=$2)
       OR $1='COMPANY_COLLECTED_ITEM' AND split_part(target,':',1)='PERFORMANCE_RECORD'
          AND (l.source_refs_json#>'{companyProfile,performanceRecordIds}') @> jsonb_build_array(substr(target,position(':' in target)+1))
       OR $1='COMPANY_COLLECTED_ITEM' AND split_part(target,':',1)='PROFILE_VALUE' AND EXISTS(
          SELECT FROM jsonb_array_elements(COALESCE(l.source_refs_json#>'{companyProfile,usedValues}','[]'::jsonb)) v
          WHERE v->>'field'||'|'||"${flyway:defaultSchema}".fn_scope_key(v->'scope')=substr(target,position(':' in target)+1)) END)
$$;

CREATE OR REPLACE FUNCTION fn_be3_invalidation_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE target_company uuid; key text; category text;
BEGIN
 IF NOT "${flyway:defaultSchema}".fn_be3_is_table_owner(TG_RELID) THEN RAISE EXCEPTION 'Trusted invalidation required' USING ERRCODE='42501'; END IF;
 IF NEW.target_type='COMPANY_COLLECTED_ITEM' THEN
   category:=split_part(NEW.target_id,':',1); key:=substr(NEW.target_id,position(':' in NEW.target_id)+1);
   IF category NOT IN ('PERFORMANCE_RECORD','PATENT','PROFILE_VALUE') OR position(':' in NEW.target_id)=0
       OR btrim(key)='' OR key<>btrim(key) OR position(':' in key)>0 OR NEW.data_basis IS NOT NULL THEN
     RAISE EXCEPTION 'Invalid collected-item key/basis' USING ERRCODE='23514'; END IF;
   IF category='PERFORMANCE_RECORD' THEN
     IF key !~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$' THEN
       RAISE EXCEPTION 'Canonical record UUID required' USING ERRCODE='23514'; END IF;
     SELECT company_id INTO target_company FROM "${flyway:defaultSchema}".company_projects WHERE id=key::uuid;
   ELSE
     SELECT c.id INTO target_company FROM "${flyway:defaultSchema}".companies c WHERE c.id=NEW.company_id AND EXISTS(
       SELECT FROM "${flyway:defaultSchema}".source_observations o WHERE o.company_id=c.id AND
        ((category='PATENT' AND o.field_code='patent' AND o.scope_json->>'applicationNo'=key) OR
         (category='PROFILE_VALUE' AND o.field_code||'|'||o.scope_key=key)));
   END IF;
 ELSE
   IF NEW.target_id IS DISTINCT FROM (NEW.target_id::uuid)::text THEN
     RAISE EXCEPTION 'Canonical target UUID required' USING ERRCODE='23514'; END IF;
   CASE NEW.target_type
   WHEN 'COMPANY' THEN SELECT id INTO target_company FROM "${flyway:defaultSchema}".companies WHERE id=NEW.target_id::uuid;
   WHEN 'NOTICE' THEN
     IF NOT EXISTS(SELECT FROM "${flyway:defaultSchema}".opportunity WHERE id=NEW.target_id::uuid AND unit_type='APPLICATION_UNIT') THEN
       RAISE EXCEPTION 'Unknown application-unit notice' USING ERRCODE='23503'; END IF;
   WHEN 'COMPANY_DOCUMENT' THEN SELECT company_id INTO target_company FROM "${flyway:defaultSchema}".company_documents WHERE id=NEW.target_id::uuid;
   WHEN 'COMPANY_PROFILE_ITEM' THEN SELECT company_id INTO target_company FROM "${flyway:defaultSchema}".user_supplements WHERE item_id=NEW.target_id::uuid LIMIT 1;
   WHEN 'COMPANY_MEMBER' THEN SELECT company_id INTO target_company FROM "${flyway:defaultSchema}".company_members WHERE id=NEW.target_id::uuid;
   ELSE RAISE EXCEPTION 'Unknown target' USING ERRCODE='23514'; END CASE;
 END IF;
 IF NEW.target_type<>'NOTICE' AND (target_company IS DISTINCT FROM NEW.company_id OR target_company IS NULL
   OR NEW.target_type<>'COMPANY_COLLECTED_ITEM' AND NEW.data_basis IS NOT NULL AND NEW.data_basis<>'COMPANY_SHARED') THEN
   RAISE EXCEPTION 'Invalidation company/basis mismatch' USING ERRCODE='23514'; END IF;
 RETURN NEW;
END $$;

CREATE OR REPLACE FUNCTION sp_be3_llm_purge(p_invalidation_id uuid,p_reason text,p_company_id uuid,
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
    IF p_target_type NOT IN ('COMPANY_PROFILE_ITEM','COMPANY_DOCUMENT','COMPANY_COLLECTED_ITEM','COMPANY') THEN
        newly_blocked_call_count:=0; newly_purged_call_count:=0; RETURN NEXT; RETURN;
    END IF;
    SELECT array_agg(l.id ORDER BY l.id) INTO ids FROM "${flyway:defaultSchema}".analysis_llm_ledger l
    WHERE l.kind='CALL' AND l.analysis_id IN (
        SELECT analysis_id FROM "${flyway:defaultSchema}".fn_be3_llm_invalidation_targets(p_target_type,p_target_id,p_company_id));
    -- Filter each call, not every unrelated call in the same analysis.
    SELECT array_agg(l.id ORDER BY l.id) INTO ids FROM "${flyway:defaultSchema}".analysis_llm_ledger l WHERE l.id=ANY(ids) AND (
        p_target_type='COMPANY' OR EXISTS(SELECT FROM jsonb_array_elements_text(l.source_refs_json#>'{companyProfile,revisionEvidenceIds}') e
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

CREATE OR REPLACE FUNCTION fn_be3_item_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE job "${flyway:defaultSchema}".analysis_jobs%ROWTYPE;
BEGIN
    IF TG_OP='DELETE' THEN RAISE EXCEPTION 'Job items are retained' USING ERRCODE='23514'; END IF;
    SELECT * INTO STRICT job FROM "${flyway:defaultSchema}".analysis_jobs WHERE id=NEW.analysis_job_id FOR UPDATE;
    IF job.data_basis<>NEW.data_basis OR (job.company_id IS NOT NULL AND job.company_id<>NEW.company_id) OR
       NOT EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".opportunity WHERE id=NEW.opportunity_id AND unit_type='APPLICATION_UNIT') THEN
        RAISE EXCEPTION 'Job item company/basis/application unit mismatch' USING ERRCODE='23514';
    END IF;
    IF TG_OP='INSERT' THEN
        IF job.job_status<>'QUEUED' OR NEW.item_status<>'QUEUED' THEN
            RAISE EXCEPTION 'Add QUEUED items only to QUEUED jobs' USING ERRCODE='23514';
        END IF;
    ELSE
        IF (NEW.id,NEW.analysis_job_id,NEW.company_id,NEW.opportunity_id,NEW.data_basis) IS DISTINCT FROM
           (OLD.id,OLD.analysis_job_id,OLD.company_id,OLD.opportunity_id,OLD.data_basis) THEN
            RAISE EXCEPTION 'Job item identity is immutable' USING ERRCODE='23514';
        END IF;
        IF (NEW.request_sequence,NEW.target_notice_version_no,NEW.target_profile_version) IS DISTINCT FROM
           (OLD.request_sequence,OLD.target_notice_version_no,OLD.target_profile_version) THEN
            IF NOT fn_be3_is_table_owner(TG_RELID) OR job.job_status<>'QUEUED' OR
               OLD.item_status<>'QUEUED' OR NEW.item_status<>'QUEUED' OR NEW.request_sequence<=OLD.request_sequence OR
               (OLD.target_notice_version_no IS NOT NULL AND
                (NEW.target_notice_version_no IS NULL OR NEW.target_notice_version_no<OLD.target_notice_version_no)) OR
               (OLD.target_profile_version IS NOT NULL AND
                (NEW.target_profile_version IS NULL OR NEW.target_profile_version<OLD.target_profile_version)) OR
               EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".company_opportunity_analyses WHERE analysis_job_item_id=OLD.id) THEN
                RAISE EXCEPTION 'Only trusted acceptance may advance an unstarted queued snapshot and sequence' USING ERRCODE='23514';
            END IF;
        END IF;
        IF NEW.item_status IS DISTINCT FROM OLD.item_status AND NOT (
            (OLD.item_status='QUEUED' AND NEW.item_status='PROCESSING') OR
            (OLD.item_status='QUEUED' AND NEW.item_status='CANCELLED' AND NEW.error_code='COMPANY_ABANDONED'
                AND NEW.data_basis='COMPANY_SHARED' AND "${flyway:defaultSchema}".fn_be3_is_table_owner(TG_RELID)) OR
            (OLD.item_status='PROCESSING' AND NEW.item_status IN ('SUCCEEDED','FAILED','CANCELLED'))) THEN
            RAISE EXCEPTION 'Invalid item status transition' USING ERRCODE='23514';
        END IF;
        IF NEW.item_status IS DISTINCT FROM OLD.item_status AND job.job_status<>'PROCESSING' THEN
            RAISE EXCEPTION 'Process parent job before its items' USING ERRCODE='23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION sp_invalidate_analyses(
    p_invalidation_id uuid,p_reason text,p_target_type text,p_target_id text,
    p_company_id uuid,p_producer text,p_occurred_at timestamptz,p_data_basis text DEFAULT NULL)
RETURNS integer LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE previous "${flyway:defaultSchema}".analysis_invalidations%ROWTYPE; revs uuid[]; before_ids uuid[]; after_ids uuid[];
        target record; affected integer; profile_cutoff bigint;
BEGIN
    IF p_target_type='COMPANY' AND (p_reason IS DISTINCT FROM 'COMPANY_ABANDONED'
        OR p_company_id IS NULL OR p_target_id IS DISTINCT FROM p_company_id::text
        OR p_data_basis IS DISTINCT FROM 'COMPANY_SHARED' OR p_producer IS DISTINCT FROM 'BE1') THEN
        RAISE EXCEPTION 'Invalid company abandonment scope' USING ERRCODE='23514';
    END IF;
    PERFORM "${flyway:defaultSchema}".fn_be3_lock_invalidation_id(p_invalidation_id);
    SELECT * INTO previous FROM "${flyway:defaultSchema}".analysis_invalidations WHERE id=p_invalidation_id;
    IF FOUND THEN
        IF (previous.reason,previous.target_type,previous.target_id,previous.company_id,
            previous.requested_by_module,previous.occurred_at,previous.data_basis) IS DISTINCT FROM
           (p_reason,p_target_type,p_target_id,p_company_id,p_producer,p_occurred_at,p_data_basis) THEN
            RAISE EXCEPTION 'Invalidation ID reused with a different request' USING ERRCODE='23514';
        END IF;
        RETURN previous.invalidated_analysis_count;
    END IF;
    SELECT array_agg(analysis_id ORDER BY analysis_id),array_agg(DISTINCT opportunity_revision_id)
    INTO before_ids,revs FROM "${flyway:defaultSchema}".fn_be3_invalidation_lock_targets(p_target_type,p_target_id,p_company_id);
    IF p_target_type='NOTICE' THEN
        -- Include versions with no pointer yet: block a concurrent first publication too.
        SELECT array_agg(id) INTO revs FROM "${flyway:defaultSchema}".opportunity_revision WHERE opportunity_id=p_target_id::uuid;
    END IF;
    PERFORM "${flyway:defaultSchema}".fn_be3_lock_revision_chain(revs,p_target_type='NOTICE');
    SELECT array_agg(analysis_id ORDER BY analysis_id) INTO after_ids
    FROM "${flyway:defaultSchema}".fn_be3_invalidation_lock_targets(p_target_type,p_target_id,p_company_id);
    IF NOT (COALESCE(after_ids,ARRAY[]::uuid[]) <@ COALESCE(before_ids,ARRAY[]::uuid[])) THEN
        RAISE EXCEPTION 'Invalidation targets changed before lower locks; retry' USING ERRCODE='40001';
    END IF;
    PERFORM c.id FROM "${flyway:defaultSchema}".companies c WHERE c.id=p_company_id OR c.id IN (
        SELECT company_id FROM "${flyway:defaultSchema}".fn_be3_invalidation_lock_targets(p_target_type,p_target_id,p_company_id))
        ORDER BY c.id FOR UPDATE;
    FOR target IN SELECT DISTINCT company_id,opportunity_id,data_basis
        FROM "${flyway:defaultSchema}".fn_be3_invalidation_lock_targets(p_target_type,p_target_id,p_company_id)
        ORDER BY company_id,opportunity_id,data_basis LOOP
        PERFORM "${flyway:defaultSchema}".fn_lock_company_opportunity_basis(target.company_id,target.opportunity_id,target.data_basis);
    END LOOP;
    PERFORM cr.id FROM "${flyway:defaultSchema}".current_recommendations cr WHERE cr.analysis_id=ANY(before_ids)
        ORDER BY cr.company_id,cr.opportunity_id,cr.data_basis FOR UPDATE;
    PERFORM a.id FROM "${flyway:defaultSchema}".company_opportunity_analyses a WHERE a.id=ANY(before_ids) ORDER BY a.id FOR UPDATE;
    SELECT array_agg(analysis_id ORDER BY analysis_id) INTO after_ids
    FROM "${flyway:defaultSchema}".fn_be3_invalidation_lock_targets(p_target_type,p_target_id,p_company_id);
    IF NOT (COALESCE(after_ids,ARRAY[]::uuid[]) <@ COALESCE(before_ids,ARRAY[]::uuid[])) THEN
        RAISE EXCEPTION 'Invalidation target set grew during locking; retry entire transaction' USING ERRCODE='40001';
    END IF;
    SELECT array_agg(analysis_id ORDER BY analysis_id) INTO after_ids
    FROM "${flyway:defaultSchema}".fn_be3_invalidation_targets(p_target_type,p_target_id,p_company_id);
    affected:=COALESCE(cardinality(after_ids),0);
    IF p_target_type='COMPANY' THEN
        SELECT COALESCE(max(revision_no),0) INTO profile_cutoff FROM "${flyway:defaultSchema}".company_profile_revisions
            WHERE company_id=p_company_id AND data_basis='COMPANY_SHARED';
    END IF;
    INSERT INTO "${flyway:defaultSchema}".analysis_invalidations
        (id,reason,target_type,target_id,company_id,data_basis,requested_by_module,
         invalidated_analysis_count,occurred_at,processed_at,abandoned_profile_revision_no)
    VALUES(p_invalidation_id,p_reason,p_target_type,p_target_id,p_company_id,p_data_basis,p_producer,
           affected,p_occurred_at,statement_timestamp(),profile_cutoff);
    UPDATE "${flyway:defaultSchema}".company_opportunity_analyses SET current_validity='INVALIDATED',invalidation_id=p_invalidation_id,
        invalidation_reason=p_reason,invalidated_at=statement_timestamp() WHERE id=ANY(after_ids);
    UPDATE "${flyway:defaultSchema}".current_recommendations SET publication_status='BLOCKED',blocked_at=statement_timestamp(),block_reason=p_reason
    WHERE analysis_id=ANY(after_ids);
    IF to_regprocedure('"${flyway:defaultSchema}".sp_be3_llm_purge(uuid,text,uuid,text,text,timestamp with time zone)') IS NOT NULL THEN
        PERFORM "${flyway:defaultSchema}".sp_be3_llm_purge(p_invalidation_id,p_reason,p_company_id,p_target_type,p_target_id,p_occurred_at);
    END IF;
    IF p_target_type='COMPANY' THEN
        -- Claim and cancellation both lock the parent job before touching its items.
        FOR target IN SELECT j.id FROM "${flyway:defaultSchema}".analysis_jobs j WHERE EXISTS (
            SELECT 1 FROM "${flyway:defaultSchema}".analysis_job_items i WHERE i.analysis_job_id=j.id
                AND i.company_id=p_company_id AND i.data_basis='COMPANY_SHARED' AND i.item_status IN ('QUEUED','PROCESSING'))
            ORDER BY j.id FOR UPDATE LOOP
            UPDATE "${flyway:defaultSchema}".analysis_jobs SET job_status='PROCESSING',
                started_at=COALESCE(started_at,statement_timestamp())
                WHERE id=target.id AND job_status='QUEUED';
            UPDATE "${flyway:defaultSchema}".analysis_job_items SET item_status='CANCELLED',error_code='COMPANY_ABANDONED',
                completed_at=GREATEST(clock_timestamp(),started_at),next_retry_at=NULL,updated_at=clock_timestamp()
                WHERE analysis_job_id=target.id AND company_id=p_company_id AND data_basis='COMPANY_SHARED'
                    AND item_status IN ('QUEUED','PROCESSING');
            -- Refresh counts even before the phase-2 job-count trigger is installed.
            UPDATE "${flyway:defaultSchema}".analysis_jobs j SET completed_notice_count=counts.ended,
                job_status=CASE WHEN counts.ended=counts.total THEN
                    CASE WHEN counts.failed>0 THEN 'FAILED' WHEN counts.total=counts.cancelled THEN 'CANCELLED' ELSE 'SUCCEEDED' END
                    ELSE j.job_status::text END,
                completed_at=CASE WHEN counts.ended=counts.total THEN clock_timestamp() ELSE j.completed_at END,
                error_code=CASE WHEN counts.ended=counts.total AND counts.failed>0 THEN 'ANALYSIS_ITEM_FAILED' ELSE j.error_code END
            FROM (SELECT count(*) AS total,count(*) FILTER (WHERE item_status IN ('SUCCEEDED','FAILED','CANCELLED')) AS ended,
                count(*) FILTER (WHERE item_status='CANCELLED') AS cancelled,count(*) FILTER (WHERE item_status='FAILED') AS failed
                FROM "${flyway:defaultSchema}".analysis_job_items WHERE analysis_job_id=target.id) counts
            WHERE j.id=target.id AND j.job_status='PROCESSING';
        END LOOP;
    END IF;
    RETURN affected;
END;
$$;

CREATE OR REPLACE FUNCTION fn_be3_llm_sources_usable(analysis uuid,refs jsonb) RETURNS boolean
LANGUAGE plpgsql STABLE SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE a record; entry jsonb; evidence uuid; available boolean;
BEGIN
    IF NOT "${flyway:defaultSchema}".fn_be3_llm_keys(refs,ARRAY['schema_version','companyProfile','evidence','resources'])
       OR refs->'schema_version' IS DISTINCT FROM '1'::jsonb
       OR "${flyway:defaultSchema}".fn_be3_llm_keys(refs->'companyProfile',ARRAY['revisionId','revisionEvidenceIds'],ARRAY['performanceRecordIds','usedValues']) IS DISTINCT FROM true
       OR jsonb_typeof(refs->'evidence') IS DISTINCT FROM 'array' OR jsonb_typeof(refs->'resources') IS DISTINCT FROM 'array'
       OR jsonb_typeof(refs#>'{companyProfile,revisionEvidenceIds}') IS DISTINCT FROM 'array' THEN RETURN false; END IF;
    SELECT x.*,p.company_id,p.profile_status,p.data_basis profile_basis,p.revision_no AS profile_revision_no INTO STRICT a
      FROM "${flyway:defaultSchema}".company_opportunity_analyses x JOIN "${flyway:defaultSchema}".company_profile_revisions p ON p.id=x.company_profile_revision_id
      WHERE x.id=analysis;
    IF refs#>>'{companyProfile,revisionId}' IS DISTINCT FROM a.company_profile_revision_id::text
       OR a.profile_status<>'FINALIZED' OR a.profile_basis<>a.data_basis THEN RETURN false; END IF;
    IF a.data_basis='COMPANY_SHARED' AND EXISTS (
        SELECT 1 FROM "${flyway:defaultSchema}".analysis_invalidations x WHERE x.company_id=a.company_id
            AND x.reason='COMPANY_ABANDONED' AND x.abandoned_profile_revision_no>=a.profile_revision_no
    ) THEN RETURN false; END IF;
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

-- A worker holding an old snapshot cannot make it publishable after membership cleanup.
CREATE FUNCTION fn_be3_guard_abandoned_profile() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
BEGIN
    IF NEW.data_basis='COMPANY_SHARED' AND NEW.publication_outcome='PUBLISHED' AND NEW.current_validity<>'INVALIDATED'
        AND (EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".company_profile_revisions p
            JOIN "${flyway:defaultSchema}".analysis_invalidations i ON i.company_id=p.company_id
                AND i.reason='COMPANY_ABANDONED' AND i.abandoned_profile_revision_no>=p.revision_no
            WHERE p.id=NEW.company_profile_revision_id)
            OR EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".analysis_job_items item
                WHERE item.id=NEW.analysis_job_item_id AND item.item_status='CANCELLED'
                    AND item.error_code='COMPANY_ABANDONED')) THEN
        RAISE EXCEPTION 'Company cleanup superseded the shared profile' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
REVOKE ALL ON FUNCTION fn_be3_guard_abandoned_profile() FROM PUBLIC;
DO $$
BEGIN
    IF EXISTS (SELECT FROM pg_roles WHERE rolname='sai42_app') THEN
        REVOKE ALL ON FUNCTION fn_be3_guard_abandoned_profile() FROM sai42_app;
        IF has_function_privilege('sai42_app','"${flyway:defaultSchema}".fn_be3_guard_abandoned_profile()','EXECUTE') THEN
            RAISE EXCEPTION 'Inactive company cleanup guard is executable through inheritance' USING ERRCODE='42501';
        END IF;
    END IF;
END $$;
CREATE TRIGGER tg_be3_guard_abandoned_profile BEFORE INSERT OR UPDATE ON company_opportunity_analyses
    FOR EACH ROW EXECUTE FUNCTION fn_be3_guard_abandoned_profile();

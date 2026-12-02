-- BE3 phase 1 / C02, PostgreSQL 16. Definitions only; application writes and workflows remain disabled.
-- Phase-2 FKs, integrity triggers, publication/block workflows and activation grants are deliberately absent.

CREATE TYPE be3_accept_target AS (
    item_id uuid,
    company_id uuid,
    opportunity_id uuid,
    target_notice_version_no bigint,
    target_profile_version bigint
);





CREATE FUNCTION sp_accept_reanalysis_request(
    p_dispatch_request_id uuid, p_producer text, p_company_id uuid, p_data_basis text,
    p_trigger_type text, p_change_type text,
    p_changed_resource_type text, p_changed_resource_id uuid, p_changed_resource_version bigint,
    p_source_profile_version bigint, p_source_notice_version_no bigint,
    p_application_context_json jsonb, p_rules_version text,
    p_requested_at timestamptz, p_request_payload_json jsonb,
    p_job_id uuid, p_targets jsonb)
RETURNS TABLE(accepted_job_id uuid, accepted_job_status text, accepted_disposition text)
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE
    p_application_context_hash text;
    active_job record;
    existing "${flyway:defaultSchema}".analysis_job_dispatches%ROWTYPE;
    queued "${flyway:defaultSchema}".analysis_jobs%ROWTYPE;
    queued_item "${flyway:defaultSchema}".analysis_job_items%ROWTYPE;
    target "${flyway:defaultSchema}".be3_accept_target;
    targets "${flyway:defaultSchema}".be3_accept_target[];
    kept "${flyway:defaultSchema}".be3_accept_target[] := '{}';
    latest record;
    internal_trigger boolean := p_trigger_type IN ('ON_DEMAND_REQUESTED','SCHEDULED_DAILY_REFRESH');
    revs uuid[]; analysis_ids uuid[];
    stale_job uuid; stale_seq bigint; stale_count integer := 0; next_seq bigint;
    result_disposition text; result_job uuid;
BEGIN
    -- ERD 5장: normalize/reconstruct in the DB, then hash the normalized jsonb text (fn_be3_application_context_hash).
    p_application_context_json:="${flyway:defaultSchema}".fn_be3_normalize_application_context(p_application_context_json);
    p_application_context_hash:="${flyway:defaultSchema}".fn_be3_application_context_hash(p_application_context_json);
    -- 0. Argument contract.
    IF p_data_basis IS NULL OR p_data_basis NOT IN ('PUBLIC_ONLY','COMPANY_SHARED') THEN
        RAISE EXCEPTION 'Invalid dataBasis' USING ERRCODE='22023';
    END IF;
    IF p_trigger_type IS NULL OR p_requested_at IS NULL OR
       jsonb_typeof(p_application_context_json) IS DISTINCT FROM 'object' OR
       "${flyway:defaultSchema}".fn_check_application_context_json(p_application_context_json) IS DISTINCT FROM true OR
       p_application_context_hash IS NULL OR p_application_context_hash !~ '^[0-9a-f]{64}$' OR
       p_rules_version IS NULL OR btrim(p_rules_version)='' OR
       p_source_profile_version<=0 OR p_source_notice_version_no<=0 THEN
        RAISE EXCEPTION 'Valid trigger, timestamp, context, context hash, rules and positive source versions required' USING ERRCODE='22023';
    END IF;
    IF p_trigger_type='ON_DEMAND_REQUESTED' AND (p_data_basis<>'COMPANY_SHARED' OR p_company_id IS NULL) THEN
        RAISE EXCEPTION 'On-demand analysis requires COMPANY_SHARED and a company' USING ERRCODE='23514';
    END IF;
    IF (p_dispatch_request_id IS NULL) <> internal_trigger OR (p_dispatch_request_id IS NULL) <> (p_producer IS NULL) THEN
        RAISE EXCEPTION 'Outbox triggers carry dispatchRequestId and producer; BE3-internal triggers carry neither' USING ERRCODE='22023';
    END IF;
    IF p_dispatch_request_id IS NOT NULL AND jsonb_typeof(p_request_payload_json) IS DISTINCT FROM 'object' THEN
        RAISE EXCEPTION 'Dispatch acceptance stores the original 10.1 request body' USING ERRCODE='22023';
    END IF;
    IF jsonb_typeof(p_targets) IS DISTINCT FROM 'array' THEN
        RAISE EXCEPTION 'targets must be a JSON array of {itemId, companyId, opportunityId, targetNoticeVersionNo, targetProfileVersion}' USING ERRCODE='22023';
    END IF;

    -- 1. Dispatch idempotency: same dispatchRequestId -> DUPLICATE with the stored mapping, no new row (ERD 136).
    IF p_dispatch_request_id IS NOT NULL THEN
        PERFORM "${flyway:defaultSchema}".fn_be3_lock_dispatch_id(p_dispatch_request_id);
        SELECT * INTO existing FROM "${flyway:defaultSchema}".analysis_job_dispatches d WHERE d.dispatch_request_id=p_dispatch_request_id;
        IF FOUND THEN
            IF (existing.producer,existing.company_id,existing.data_basis,existing.trigger_type,existing.change_type,
                existing.source_profile_version,existing.source_notice_version_no) IS DISTINCT FROM
               (p_producer,p_company_id,p_data_basis,p_trigger_type,p_change_type,
                p_source_profile_version,p_source_notice_version_no) OR
               existing.request_payload_json IS DISTINCT FROM p_request_payload_json THEN
                RAISE EXCEPTION 'dispatchRequestId reused with a different request' USING ERRCODE='23514';
            END IF;
            RETURN QUERY SELECT j.id,j.job_status::text,'DUPLICATE'::text FROM "${flyway:defaultSchema}".analysis_jobs j WHERE j.id=existing.analysis_job_id;
            RETURN;
        END IF;
    END IF;

    -- 2. Parse and validate the expanded targets (ERD 135: snapshot of 003/053 revision_no at acceptance).
    SELECT COALESCE(array_agg(ROW(t."itemId",t."companyId",t."opportunityId",t."targetNoticeVersionNo",t."targetProfileVersion")::"${flyway:defaultSchema}".be3_accept_target
                              ORDER BY t."companyId",t."opportunityId"),'{}')
    INTO targets
    FROM jsonb_to_recordset(p_targets) AS t("itemId" uuid,"companyId" uuid,"opportunityId" uuid,
                                           "targetNoticeVersionNo" bigint,"targetProfileVersion" bigint);
    IF EXISTS (SELECT 1 FROM unnest(targets) t WHERE t.item_id IS NULL OR t.company_id IS NULL OR t.opportunity_id IS NULL
               OR COALESCE(t.target_notice_version_no,1)<=0 OR COALESCE(t.target_profile_version,1)<=0) THEN
        RAISE EXCEPTION 'Each target requires itemId, companyId, opportunityId and positive snapshot versions' USING ERRCODE='22023';
    END IF;
    IF (SELECT count(*)<>count(DISTINCT (t.company_id,t.opportunity_id)) FROM unnest(targets) t) THEN
        RAISE EXCEPTION 'Duplicate company/notice target in one request' USING ERRCODE='22023';
    END IF;
    IF p_company_id IS NOT NULL AND EXISTS (SELECT 1 FROM unnest(targets) t WHERE t.company_id<>p_company_id) THEN
        RAISE EXCEPTION 'Targets must belong to the requesting company' USING ERRCODE='23514';
    END IF;
    -- ERD 111/135 (2026-10-28): the target version is a FINALIZED 003 revision_no; a DRAFT is never a snapshot.
    IF EXISTS (SELECT 1 FROM unnest(targets) t WHERE t.target_notice_version_no IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM "${flyway:defaultSchema}".opportunity_revision r WHERE r.opportunity_id=t.opportunity_id
              AND r.revision_no=t.target_notice_version_no AND r.revision_status='FINALIZED')) THEN
        RAISE EXCEPTION 'Unknown or unfinalized notice version snapshot' USING ERRCODE='23503';
    END IF;
    IF EXISTS (SELECT 1 FROM unnest(targets) t WHERE t.target_profile_version IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM "${flyway:defaultSchema}".company_profile_revisions p WHERE p.company_id=t.company_id AND p.revision_no=t.target_profile_version
              AND p.data_basis=p_data_basis)) THEN
        RAISE EXCEPTION 'Unknown profile version snapshot for this dataBasis' USING ERRCODE='23503';
    END IF;

    -- 3. ERD 5.3 lock order: notice chain (only when validity changes) -> companies -> sorted company/notice/basis locks.
    IF cardinality(targets)>0 THEN
        -- Cancellation must serialize even when change_type is NULL/ADDED.
        SELECT array_agg(r.id) INTO revs FROM "${flyway:defaultSchema}".opportunity_revision r
        WHERE r.opportunity_id IN (SELECT t.opportunity_id FROM unnest(targets) t);
        PERFORM "${flyway:defaultSchema}".fn_be3_lock_revision_chain(COALESCE(revs,'{}'),false);
        IF EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".opportunity o JOIN unnest(targets) t ON t.opportunity_id=o.id
                   WHERE o.record_status='CANCELLED') THEN
            RAISE EXCEPTION 'Cancelled notice cannot accept analysis' USING ERRCODE='23514';
        END IF;
        PERFORM c.id FROM "${flyway:defaultSchema}".companies c WHERE c.id IN (SELECT t.company_id FROM unnest(targets) t) ORDER BY c.id FOR UPDATE;
        FOR target IN SELECT * FROM unnest(targets) t ORDER BY t.company_id,t.opportunity_id LOOP
            PERFORM "${flyway:defaultSchema}".fn_lock_company_opportunity_basis(target.company_id,target.opportunity_id,p_data_basis);
        END LOOP;
    END IF;

    -- 4. B-1: PUBLIC_ONLY expands only to companies that still have an active admin candidate (checked under lock).
    IF p_data_basis='PUBLIC_ONLY' THEN
        SELECT COALESCE(array_agg(t ORDER BY t.company_id,t.opportunity_id),'{}') INTO targets
        FROM unnest(targets) t WHERE "${flyway:defaultSchema}".fn_be3_has_active_admin_candidate(t.company_id);
    END IF;
    IF EXISTS (SELECT 1 FROM unnest(targets) t WHERE
         (p_source_profile_version IS NOT NULL AND
          (t.target_profile_version IS NULL OR t.target_profile_version<p_source_profile_version)) OR
         (p_source_notice_version_no IS NOT NULL AND
          (t.target_notice_version_no IS NULL OR t.target_notice_version_no<p_source_notice_version_no))) THEN
        RAISE EXCEPTION 'Expanded target snapshot is older than the triggering source version' USING ERRCODE='23514';
    END IF;

    -- Same company/notice/basis lock also covers PROCESSING reuse, not only queued-job merging.
    IF p_trigger_type='ON_DEMAND_REQUESTED' AND cardinality(targets)=1 THEN
        target:=targets[1];
        SELECT j.id,j.job_status INTO active_job
        FROM "${flyway:defaultSchema}".analysis_job_items i JOIN "${flyway:defaultSchema}".analysis_jobs j ON j.id=i.analysis_job_id
        WHERE i.company_id=target.company_id AND i.opportunity_id=target.opportunity_id AND i.data_basis=p_data_basis
          AND i.target_notice_version_no IS NOT DISTINCT FROM target.target_notice_version_no
          AND i.target_profile_version IS NOT DISTINCT FROM target.target_profile_version
          AND i.item_status IN ('QUEUED','PROCESSING') AND j.job_status IN ('QUEUED','PROCESSING')
          AND j.application_context_hash=p_application_context_hash AND j.rules_version=p_rules_version
          AND j.application_context_json=p_application_context_json
        ORDER BY i.request_sequence DESC LIMIT 1;
        IF FOUND THEN
            RETURN QUERY SELECT active_job.id,active_job.job_status::text,'DUPLICATE'::text;
            RETURN;
        END IF;
    END IF;

    -- 5. Stale ordering (API 10.1, ERD 111): compare sourceVersions with the latest accepted item of the same
    --    comparison key (company, basis, notice) inside the same context hash + rules_version.
    FOR target IN SELECT * FROM unnest(targets) t ORDER BY t.company_id,t.opportunity_id LOOP
        SELECT i.analysis_job_id,i.request_sequence,i.target_notice_version_no,i.target_profile_version,
               j.application_context_json AS context_json INTO latest
        FROM "${flyway:defaultSchema}".analysis_job_items i JOIN "${flyway:defaultSchema}".analysis_jobs j ON j.id=i.analysis_job_id
        WHERE i.company_id=target.company_id AND i.opportunity_id=target.opportunity_id AND i.data_basis=p_data_basis
          AND j.application_context_hash=p_application_context_hash AND j.rules_version=p_rules_version
        ORDER BY i.request_sequence DESC LIMIT 1;
        IF FOUND AND latest.context_json<>p_application_context_json THEN
            RAISE EXCEPTION 'Context hash collision: same hash with a different normalized context is not compared or merged' USING ERRCODE='23514';
        END IF;
        IF FOUND AND (p_source_profile_version IS NOT NULL OR p_source_notice_version_no IS NOT NULL)
           AND (p_source_profile_version IS NULL OR
                (latest.target_profile_version IS NOT NULL AND p_source_profile_version<=latest.target_profile_version))
           AND (p_source_notice_version_no IS NULL OR
                (latest.target_notice_version_no IS NOT NULL AND p_source_notice_version_no<=latest.target_notice_version_no)) THEN
            stale_count:=stale_count+1;
            IF stale_job IS NULL OR latest.request_sequence>stale_seq THEN
                stale_job:=latest.analysis_job_id; stale_seq:=latest.request_sequence;
            END IF;
        ELSE
            kept:=kept||target;
        END IF;
    END LOOP;
    targets:=kept;

    -- 6. Disposition.
    IF cardinality(targets)=0 AND stale_count>0 THEN
        result_disposition:='STALE_IGNORED'; result_job:=stale_job;   -- latest job already covering this scope
    ELSE
        result_disposition:='CREATED';
        IF p_company_id IS NOT NULL THEN
            -- Serialize job creation per queue key so uqx_analysis_jobs_queued never races between two acceptances.
            PERFORM "${flyway:defaultSchema}".fn_be3_lock_job_queue_key(p_company_id,p_data_basis,p_application_context_hash,p_rules_version);
            SELECT * INTO queued FROM "${flyway:defaultSchema}".analysis_jobs j
            WHERE j.company_id=p_company_id AND j.data_basis=p_data_basis AND j.application_context_hash=p_application_context_hash
              AND j.rules_version=p_rules_version AND j.job_status='QUEUED' FOR UPDATE;
            IF FOUND THEN
                IF queued.application_context_json<>p_application_context_json THEN
                    RAISE EXCEPTION 'Context hash collision: same hash with a different normalized context is not merged' USING ERRCODE='23514';
                END IF;
                result_disposition:='MERGED'; result_job:=queued.id;
            END IF;
        END IF;
        IF result_disposition='CREATED' THEN
            IF p_job_id IS NULL THEN RAISE EXCEPTION 'jobId is required to create a job' USING ERRCODE='22023'; END IF;
            INSERT INTO "${flyway:defaultSchema}".analysis_jobs
                (id,company_id,data_basis,trigger_type,change_type,changed_resource_type,changed_resource_id,changed_resource_version,
                 source_profile_version,source_notice_version_no,application_context_json,rules_version,requested_at,application_context_hash)
            VALUES (p_job_id,p_company_id,p_data_basis,p_trigger_type,p_change_type,p_changed_resource_type,p_changed_resource_id,
                    p_changed_resource_version,p_source_profile_version,p_source_notice_version_no,p_application_context_json,
                    p_rules_version,p_requested_at,p_application_context_hash);
            result_job:=p_job_id;
        END IF;
        FOR target IN SELECT * FROM unnest(targets) t ORDER BY t.company_id,t.opportunity_id LOOP
            -- An identical queued target is idempotent. A newer input must not be silently lost.
            IF result_disposition='MERGED' THEN
                SELECT * INTO queued_item FROM "${flyway:defaultSchema}".analysis_job_items i
                WHERE i.analysis_job_id=result_job AND i.company_id=target.company_id AND i.opportunity_id=target.opportunity_id
                FOR UPDATE;
                IF FOUND THEN
                    IF (GREATEST(queued_item.target_notice_version_no,target.target_notice_version_no),
                        GREATEST(queued_item.target_profile_version,target.target_profile_version)) IS DISTINCT FROM
                       (queued_item.target_notice_version_no,queued_item.target_profile_version) THEN
                        SELECT COALESCE(max(i.request_sequence),0)+1 INTO next_seq FROM "${flyway:defaultSchema}".analysis_job_items i
                        WHERE i.company_id=target.company_id AND i.opportunity_id=target.opportunity_id AND i.data_basis=p_data_basis;
                        UPDATE "${flyway:defaultSchema}".analysis_job_items SET
                            target_notice_version_no=GREATEST(queued_item.target_notice_version_no,target.target_notice_version_no),
                            target_profile_version=GREATEST(queued_item.target_profile_version,target.target_profile_version),
                            request_sequence=next_seq WHERE id=queued_item.id;
                    END IF;
                    CONTINUE;
                END IF;
            END IF;
            SELECT COALESCE(max(i.request_sequence),0)+1 INTO next_seq FROM "${flyway:defaultSchema}".analysis_job_items i
            WHERE i.company_id=target.company_id AND i.opportunity_id=target.opportunity_id AND i.data_basis=p_data_basis;
            INSERT INTO "${flyway:defaultSchema}".analysis_job_items
                (id,analysis_job_id,company_id,opportunity_id,data_basis,target_notice_version_no,target_profile_version,request_sequence)
            VALUES (target.item_id,result_job,target.company_id,target.opportunity_id,p_data_basis,
                    target.target_notice_version_no,target.target_profile_version,next_seq);
        END LOOP;
        -- API 4.7 / tg_current_validity_transition: a MODIFIED source turns the current published result into REVIEW_REQUIRED
        -- at acceptance. ADDED keeps validity; REMOVED was already invalidated synchronously (API 10.2).
        IF p_change_type='MODIFIED' AND cardinality(targets)>0 THEN
            PERFORM cr.id FROM "${flyway:defaultSchema}".current_recommendations cr
            JOIN unnest(targets) t ON t.company_id=cr.company_id AND t.opportunity_id=cr.opportunity_id
            WHERE cr.data_basis=p_data_basis ORDER BY cr.company_id,cr.opportunity_id,cr.data_basis FOR UPDATE OF cr;
            SELECT array_agg(a.id ORDER BY a.id) INTO analysis_ids FROM "${flyway:defaultSchema}".current_recommendations cr
            JOIN unnest(targets) t ON t.company_id=cr.company_id AND t.opportunity_id=cr.opportunity_id
            JOIN "${flyway:defaultSchema}".company_opportunity_analyses a ON a.id=cr.analysis_id
            WHERE cr.data_basis=p_data_basis AND a.publication_outcome='PUBLISHED' AND a.current_validity='CURRENT';
            PERFORM a.id FROM "${flyway:defaultSchema}".company_opportunity_analyses a WHERE a.id=ANY(COALESCE(analysis_ids,'{}')) ORDER BY a.id FOR UPDATE;
            UPDATE "${flyway:defaultSchema}".company_opportunity_analyses a SET current_validity='REVIEW_REQUIRED'
            WHERE a.id=ANY(COALESCE(analysis_ids,'{}')) AND a.publication_outcome='PUBLISHED' AND a.current_validity='CURRENT';
        END IF;
        -- API 4.9 / ERD 111: no expanded target (e.g. PUBLIC_ONLY without candidates) succeeds with no results.
        IF result_disposition='CREATED' AND cardinality(targets)=0 AND p_data_basis='PUBLIC_ONLY' THEN
            UPDATE "${flyway:defaultSchema}".analysis_jobs SET job_status='PROCESSING',started_at=statement_timestamp() WHERE id=result_job;
            UPDATE "${flyway:defaultSchema}".analysis_jobs SET job_status='SUCCEEDED',completed_at=GREATEST(statement_timestamp(),p_requested_at) WHERE id=result_job;
        END IF;
    END IF;

    -- 7. Dispatch ledger (append-only; BE3-internal triggers have no outbox dispatch).
    IF p_dispatch_request_id IS NOT NULL THEN
        INSERT INTO "${flyway:defaultSchema}".analysis_job_dispatches
            (dispatch_request_id,analysis_job_id,producer,disposition,company_id,data_basis,trigger_type,change_type,
             source_profile_version,source_notice_version_no,request_payload_json,received_at)
        VALUES (p_dispatch_request_id,result_job,p_producer,result_disposition,p_company_id,p_data_basis,p_trigger_type,p_change_type,
                p_source_profile_version,p_source_notice_version_no,p_request_payload_json,statement_timestamp());
    END IF;
    RETURN QUERY SELECT j.id,j.job_status::text,result_disposition FROM "${flyway:defaultSchema}".analysis_jobs j WHERE j.id=result_job;
END;
$$;
REVOKE ALL ON FUNCTION sp_accept_reanalysis_request(uuid,text,uuid,text,text,text,text,uuid,bigint,bigint,bigint,jsonb,text,timestamptz,jsonb,uuid,jsonb) FROM PUBLIC;

-- No application execution until phase-2 integrity installation and explicit activation.
DO $phase1_function_acl$
DECLARE f record;
BEGIN
    FOR f IN SELECT p.oid,p.oid::regprocedure AS signature FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
        WHERE n.nspname='${flyway:defaultSchema}' AND p.proname=ANY(ARRAY['sp_accept_reanalysis_request']) LOOP
        EXECUTE format('REVOKE ALL ON FUNCTION %s FROM PUBLIC',f.signature);
        IF EXISTS(SELECT FROM pg_roles WHERE rolname='sai42_app') THEN
            EXECUTE format('REVOKE ALL ON FUNCTION %s FROM sai42_app',f.signature);
            IF has_function_privilege('sai42_app',f.oid,'EXECUTE') THEN
                RAISE EXCEPTION 'Inactive BE3 function executable through role inheritance: %',f.signature USING ERRCODE='42501';
            END IF;
        END IF;
    END LOOP;
END;
$phase1_function_acl$;

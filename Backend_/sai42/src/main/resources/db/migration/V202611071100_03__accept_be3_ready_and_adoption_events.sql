-- Accept READY and adoption changes after BE2 installs the READY/adoption trigger domain and 139 metadata.
-- Replace the two anonymous phase-1 checks while preserving existing rows and the function ACL.
DO $$
DECLARE constraint_name text;
BEGIN
    FOR constraint_name IN
        SELECT conname FROM pg_constraint
        WHERE conrelid='"${flyway:defaultSchema}".analysis_jobs'::regclass AND contype='c'
          AND pg_get_constraintdef(oid) LIKE '%NOTICE_VERSION_CREATED%'
          AND pg_get_constraintdef(oid) LIKE '%NOTICE_CORRECTED%'
    LOOP
        EXECUTE format('ALTER TABLE %I.analysis_jobs DROP CONSTRAINT %I','${flyway:defaultSchema}',constraint_name);
    END LOOP;
END $$;

ALTER TABLE "${flyway:defaultSchema}".analysis_jobs
    ADD CONSTRAINT ck_be3_job_company_scope CHECK (company_id IS NOT NULL OR trigger_type IN (
        'NOTICE_VERSION_CREATED','NOTICE_CORRECTED','NOTICE_VERSION_READY','NOTICE_ANALYSIS_INPUT_CHANGED','SCHEDULED_DAILY_REFRESH')),
    ADD CONSTRAINT ck_be3_job_notice_version CHECK (trigger_type NOT IN (
        'NOTICE_VERSION_CREATED','NOTICE_CORRECTED','NOTICE_VERSION_READY','NOTICE_ANALYSIS_INPUT_CHANGED')
        OR source_notice_version_no IS NOT NULL);

CREATE OR REPLACE FUNCTION sp_accept_reanalysis_request(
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
    adoption_event boolean := p_trigger_type IN ('NOTICE_VERSION_READY','NOTICE_ANALYSIS_INPUT_CHANGED');
    event_unit uuid; event_parent uuid; event_transition uuid; event_seq bigint; event_bundle uuid; event_pointer bigint;
    current_quality record; adoption_state text;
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

    IF adoption_event THEN
        SELECT e.opportunity_id,r.parent_opportunity_revision_id,
               COALESCE(e.source_pointer_seq,(e.payload_json#>>'{ready,bundle,pointerSeq}')::bigint),
               COALESCE(h.adoption_bundle_id,(e.payload_json#>>'{ready,bundle,bundleId}')::uuid)
          INTO event_unit,event_parent,event_pointer,event_bundle
        FROM "${flyway:defaultSchema}".notice_outbox_events e
        JOIN "${flyway:defaultSchema}".opportunity_revision r ON r.id=e.aggregate_id AND r.opportunity_id=e.opportunity_id
        LEFT JOIN "${flyway:defaultSchema}".notice_adoption_pointer_history h
          ON h.opportunity_revision_id=r.parent_opportunity_revision_id AND h.pointer_seq=e.source_pointer_seq
        WHERE e.id=p_dispatch_request_id AND e.producer='BE2' AND p_producer='BE2' AND p_company_id IS NULL
          AND e.trigger_type=p_trigger_type AND e.data_basis=p_data_basis AND e.payload_json=p_request_payload_json
          AND r.id=p_changed_resource_id AND r.revision_no=p_source_notice_version_no
          AND r.revision_status='FINALIZED';
        IF NOT FOUND OR event_parent IS NULL OR event_pointer IS NULL OR event_bundle IS NULL OR EXISTS (
            SELECT 1 FROM unnest(targets) t WHERE t.opportunity_id<>event_unit
                OR t.target_notice_version_no IS DISTINCT FROM p_source_notice_version_no) THEN
            RAISE EXCEPTION 'Invalid READY or adoption event origin/targets' USING ERRCODE='23514';
        END IF;
        SELECT array_agg(r.id) INTO revs FROM "${flyway:defaultSchema}".opportunity_revision r WHERE r.opportunity_id=event_unit;
        PERFORM "${flyway:defaultSchema}".fn_be3_lock_revision_chain(COALESCE(revs,'{}'),false);
        SELECT p.overall_status,p.current_transition_seq,t.id AS transition_id,
               (o.record_status='CANCELLED' OR po.record_status='CANCELLED') AS cancelled
          INTO STRICT current_quality
        FROM "${flyway:defaultSchema}".opportunity_revision p
        JOIN "${flyway:defaultSchema}".opportunity po ON po.id=p.opportunity_id
        JOIN "${flyway:defaultSchema}".opportunity o ON o.id=event_unit
        JOIN "${flyway:defaultSchema}".processing_run t ON t.opportunity_revision_id=p.id
            AND t.event_type='QUALITY_TRANSITION' AND t.transition_seq=p.current_transition_seq
        WHERE p.id=event_parent;
        IF p_trigger_type='NOTICE_VERSION_READY' THEN
            event_transition:=(p_request_payload_json#>>'{ready,transition,transitionId}')::uuid;
            event_seq:=(p_request_payload_json#>>'{ready,transition,seq}')::bigint;
            IF event_parent IS DISTINCT FROM (p_request_payload_json#>>'{ready,transition,parentNoticeVersionId}')::uuid
               OR event_transition IS NULL OR event_transition IS DISTINCT FROM (p_request_payload_json#>>'{ready,eventId}')::uuid
               OR event_seq IS NULL OR event_seq>current_quality.current_transition_seq
               OR (event_seq=current_quality.current_transition_seq AND event_transition<>current_quality.transition_id) THEN
                RAISE EXCEPTION 'READY transition identity mismatch' USING ERRCODE='23514';
            END IF;
        END IF;
        IF current_quality.cancelled OR EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".opportunity_revision r
            WHERE r.opportunity_id=event_unit AND r.revision_status='FINALIZED' AND r.revision_no>p_source_notice_version_no)
            OR event_seq<current_quality.current_transition_seq THEN
            RETURN QUERY SELECT NULL::uuid,NULL::text,'STALE_IGNORED'::text;
            RETURN;
        END IF;
        PERFORM 1 FROM "${flyway:defaultSchema}".notice_adoption_pointer WHERE opportunity_revision_id=event_parent FOR SHARE;
        SELECT "${flyway:defaultSchema}".fn_be2_check_current_adoption(event_parent,event_pointer,event_bundle,
            (SELECT b.content_hash FROM "${flyway:defaultSchema}".notice_adoption_bundle b
                WHERE b.id=event_bundle AND b.opportunity_revision_id=event_parent)) INTO adoption_state;
        IF adoption_state='POINTER_ADVANCED' OR (adoption_state='MATCHES' AND current_quality.overall_status<>'READY') THEN
            RETURN QUERY SELECT NULL::uuid,NULL::text,'STALE_IGNORED'::text;
            RETURN;
        END IF;
        IF adoption_state IS DISTINCT FROM 'MATCHES' THEN
            RAISE EXCEPTION 'Current adoption does not match the event' USING ERRCODE='23514';
        END IF;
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
        IF FOUND AND NOT adoption_event AND (p_source_profile_version IS NOT NULL OR p_source_notice_version_no IS NOT NULL)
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

-- BE3 phase 1 / C02, PostgreSQL 16. Definitions only; application writes and workflows remain disabled.
-- Phase-2 FKs, integrity triggers, publication/block workflows and activation grants are deliberately absent.

CREATE FUNCTION fn_be3_is_table_owner(target regclass) RETURNS boolean
LANGUAGE sql STABLE STRICT SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
    SELECT pg_get_userbyid(relowner) = current_user FROM pg_class WHERE oid = target
$$;



CREATE FUNCTION fn_be3_has_active_admin_candidate(company uuid) RETURNS boolean
LANGUAGE sql STABLE STRICT SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
    SELECT EXISTS (
        SELECT 1 FROM "${flyway:defaultSchema}".company_members m JOIN "${flyway:defaultSchema}".users u ON u.id = m.user_id
        WHERE m.company_id = company AND m.company_role = 'ADMIN_CANDIDATE' AND m.ended_at IS NULL
          AND u.account_status = 'ACTIVE')
$$;

CREATE FUNCTION fn_be3_append_only() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is append-only', TG_TABLE_NAME USING ERRCODE='23514';
END;
$$;

CREATE FUNCTION fn_be3_touch_updated_at() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.updated_at := statement_timestamp();
    RETURN NEW;
END;
$$;

CREATE FUNCTION fn_be3_check_json_api_refs(doc jsonb) RETURNS boolean
LANGUAGE plpgsql STABLE STRICT SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE entry record; child jsonb; ref uuid;
BEGIN
    IF jsonb_typeof(doc)='object' THEN
        FOR entry IN SELECT * FROM jsonb_each(doc) LOOP
            IF entry.key='api_call_id' AND entry.value <> 'null'::jsonb THEN
                IF jsonb_typeof(entry.value)<>'string' THEN RETURN false; END IF;
                BEGIN ref := (entry.value #>> '{}')::uuid;
                EXCEPTION WHEN invalid_text_representation THEN RETURN false; END;
                IF NOT EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".api_call WHERE id=ref) THEN RETURN false; END IF;
            END IF;
            IF NOT fn_be3_check_json_api_refs(entry.value) THEN RETURN false; END IF;
        END LOOP;
    ELSIF jsonb_typeof(doc)='array' THEN
        FOR child IN SELECT * FROM jsonb_array_elements(doc) LOOP
            IF NOT fn_be3_check_json_api_refs(child) THEN RETURN false; END IF;
        END LOOP;
    END IF;
    RETURN true;
END;
$$;

CREATE FUNCTION fn_be3_json_refs_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE column_name text;
BEGIN
    FOREACH column_name IN ARRAY TG_ARGV LOOP
        IF NOT COALESCE(fn_be3_check_json_api_refs(to_jsonb(NEW)->column_name),true) THEN
            RAISE EXCEPTION 'Unknown api_call reference in %.%',TG_TABLE_NAME,column_name USING ERRCODE='23503';
        END IF;
    END LOOP;
    RETURN NEW;
END;
$$;

CREATE FUNCTION fn_be3_profile_evidence_usable(evidence_id uuid, company uuid, profile uuid, basis text)
RETURNS boolean LANGUAGE sql STABLE STRICT SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
    SELECT EXISTS (
        SELECT 1 FROM "${flyway:defaultSchema}".company_profile_revision_evidence pe
        JOIN "${flyway:defaultSchema}".company_evidence e ON e.id=pe.company_evidence_id
        LEFT JOIN "${flyway:defaultSchema}".user_supplements s ON s.id=e.user_supplement_id
        LEFT JOIN "${flyway:defaultSchema}".company_document_value_reviews vr ON vr.id=s.company_document_value_review_id
        LEFT JOIN "${flyway:defaultSchema}".company_document_extracted_values ev ON ev.id=vr.company_document_extracted_value_id
        LEFT JOIN "${flyway:defaultSchema}".company_document_extraction_runs er ON er.id=ev.company_document_extraction_run_id
        LEFT JOIN "${flyway:defaultSchema}".company_documents d ON d.id=er.company_document_id
        WHERE pe.id=evidence_id AND pe.company_profile_revision_id=profile AND e.company_id=company
          AND e.availability_status='AVAILABLE' AND basis IN ('PUBLIC_ONLY','COMPANY_SHARED')
          AND (e.user_supplement_id IS NULL OR (basis='COMPANY_SHARED' AND s.id IS NOT NULL
               AND s.company_id=company AND s.item_status='ACTIVE'
               AND (s.company_document_value_review_id IS NULL OR
                    (d.id IS NOT NULL AND d.company_id=company AND d.document_status<>'DELETED'))))
    )
$$;
REVOKE ALL ON FUNCTION fn_be3_profile_evidence_usable(uuid,uuid,uuid,text) FROM PUBLIC;

CREATE FUNCTION fn_be3_analysis_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE pr "${flyway:defaultSchema}".company_profile_revisions%ROWTYPE; rev "${flyway:defaultSchema}".opportunity_revision%ROWTYPE;
        job "${flyway:defaultSchema}".analysis_jobs%ROWTYPE; item "${flyway:defaultSchema}".analysis_job_items%ROWTYPE; transition record;
BEGIN
    IF TG_OP='DELETE' THEN
        IF OLD.analysis_status='SUCCEEDED' THEN
            RAISE EXCEPTION 'Successful analysis is immutable' USING ERRCODE='23514';
        END IF;
        RETURN OLD;
    END IF;
    IF TG_OP='UPDATE' THEN
        IF (NEW.id,NEW.opportunity_revision_id,NEW.company_profile_revision_id,NEW.analysis_job_id,
            NEW.analysis_job_item_id,NEW.data_basis,NEW.request_sequence,NEW.policy_version,NEW.model_version,
            NEW.prompt_version,NEW.input_hash,NEW.fixed_input_json,NEW.target_item_ids_json,NEW.application_context_json)
           IS DISTINCT FROM
           (OLD.id,OLD.opportunity_revision_id,OLD.company_profile_revision_id,OLD.analysis_job_id,
            OLD.analysis_job_item_id,OLD.data_basis,OLD.request_sequence,OLD.policy_version,OLD.model_version,
            OLD.prompt_version,OLD.input_hash,OLD.fixed_input_json,OLD.target_item_ids_json,OLD.application_context_json) THEN
            RAISE EXCEPTION 'Analysis identity and fixed inputs are immutable' USING ERRCODE='23514';
        END IF;
        IF OLD.analysis_status='SUCCEEDED' AND
           (to_jsonb(NEW)-ARRAY['publication_outcome','current_validity','invalidation_id','invalidation_reason','invalidated_at'])
           IS DISTINCT FROM
           (to_jsonb(OLD)-ARRAY['publication_outcome','current_validity','invalidation_id','invalidation_reason','invalidated_at']) THEN
            RAISE EXCEPTION 'Successful analysis input/results are immutable' USING ERRCODE='23514';
        END IF;
        IF NEW.publication_outcome IS DISTINCT FROM OLD.publication_outcome AND NOT (
            (OLD.publication_outcome='PENDING' AND NEW.publication_outcome IN ('PUBLISHED','SUPERSEDED','QUALITY_NOT_ALLOWED')) OR
            (OLD.publication_outcome='PUBLISHED' AND NEW.publication_outcome='SUPERSEDED')) THEN
            RAISE EXCEPTION 'Invalid publication transition' USING ERRCODE='23514';
        END IF;
        IF NEW.current_validity IS DISTINCT FROM OLD.current_validity AND NOT (
            (OLD.current_validity='NO_RESULT' AND NEW.current_validity='CURRENT') OR
            (OLD.current_validity='CURRENT' AND NEW.current_validity='REVIEW_REQUIRED') OR
            (OLD.current_validity IN ('CURRENT','REVIEW_REQUIRED') AND NEW.current_validity='INVALIDATED')) THEN
            RAISE EXCEPTION 'Invalid current-validity transition' USING ERRCODE='23514';
        END IF;
        IF (NEW.analysis_status='SUCCEEDED' OR NEW.current_validity IS DISTINCT FROM OLD.current_validity OR
            NEW.publication_outcome IS DISTINCT FROM OLD.publication_outcome) AND
           NOT fn_be3_is_table_owner(TG_RELID) THEN
            RAISE EXCEPTION 'Protected analysis writes require owner workflow' USING ERRCODE='42501';
        END IF;
    ELSIF NEW.analysis_status='SUCCEEDED' OR NEW.current_validity<>'NO_RESULT' OR NEW.publication_outcome<>'PENDING' THEN
        RAISE EXCEPTION 'Insert a draft analysis, then finalize it' USING ERRCODE='23514';
    END IF;
    SELECT * INTO STRICT pr FROM "${flyway:defaultSchema}".company_profile_revisions WHERE id=NEW.company_profile_revision_id;
    SELECT * INTO STRICT rev FROM "${flyway:defaultSchema}".opportunity_revision WHERE id=NEW.opportunity_revision_id;
    IF pr.data_basis IS DISTINCT FROM NEW.data_basis OR
       NOT EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".opportunity WHERE id=rev.opportunity_id AND unit_type='APPLICATION_UNIT') THEN
        RAISE EXCEPTION 'Analysis profile basis/application unit mismatch' USING ERRCODE='23514';
    END IF;
    IF (NEW.analysis_job_id IS NULL) <> (NEW.analysis_job_item_id IS NULL) THEN
        RAISE EXCEPTION 'Analysis job and item must both be present or absent' USING ERRCODE='23514';
    END IF;
    IF NEW.analysis_job_id IS NOT NULL THEN
        SELECT * INTO STRICT job FROM "${flyway:defaultSchema}".analysis_jobs WHERE id=NEW.analysis_job_id;
        SELECT * INTO STRICT item FROM "${flyway:defaultSchema}".analysis_job_items WHERE id=NEW.analysis_job_item_id;
        IF TG_OP='INSERT' AND (job.job_status<>'PROCESSING' OR item.item_status<>'PROCESSING') THEN
            RAISE EXCEPTION 'Claim the job and item before creating analysis input' USING ERRCODE='23514';
        END IF;
        IF job.data_basis IS DISTINCT FROM NEW.data_basis OR item.data_basis IS DISTINCT FROM NEW.data_basis OR
           item.analysis_job_id<>job.id OR item.company_id<>pr.company_id OR item.opportunity_id<>rev.opportunity_id OR
           (job.company_id IS NOT NULL AND job.company_id<>pr.company_id) OR
           job.application_context_json IS DISTINCT FROM NEW.application_context_json OR
           item.request_sequence<>NEW.request_sequence OR
           (item.target_profile_version IS NOT NULL AND item.target_profile_version<>pr.revision_no) OR
           (item.target_notice_version_no IS NOT NULL AND item.target_notice_version_no<>rev.revision_no) THEN
            RAISE EXCEPTION 'Analysis job/company/notice/context mismatch' USING ERRCODE='23514';
        END IF;
    END IF;
    FOR transition IN
        SELECT p.id,p.opportunity_revision_id,p.event_type,p.transition_seq
        FROM "${flyway:defaultSchema}".processing_run p WHERE p.id IN (NEW.start_quality_transition_id,NEW.final_quality_transition_id)
    LOOP
        IF transition.opportunity_revision_id<>rev.id OR transition.event_type<>'QUALITY_TRANSITION' THEN
            RAISE EXCEPTION 'Analysis quality transition belongs to another revision' USING ERRCODE='23514';
        END IF;
        -- Current quality must match when FIRST finalizing, not when editing the explicitly mutable
        -- publication/validity metadata of an already successful historical result. Otherwise a quality
        -- transition would prevent invalidation and SUPERSEDED replacement of the older publication.
        IF NEW.analysis_status='SUCCEEDED' AND transition.id=NEW.final_quality_transition_id THEN
            IF TG_OP='INSERT' OR OLD.analysis_status IS DISTINCT FROM 'SUCCEEDED' THEN
                IF transition.transition_seq IS DISTINCT FROM rev.current_transition_seq THEN
                    RAISE EXCEPTION 'Final quality transition is stale' USING ERRCODE='23514';
                END IF;
            END IF;
        END IF;
    END LOOP;
    RETURN NEW;
END;
$$;

CREATE FUNCTION fn_be3_analysis_version_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
BEGIN
    IF TG_OP='INSERT' THEN
        IF NEW.analysis_version IS NOT NULL THEN
            RAISE EXCEPTION 'Publication number cannot be set on insert' USING ERRCODE='23514';
        END IF;
    ELSIF NEW.analysis_version IS DISTINCT FROM OLD.analysis_version AND NOT (
        OLD.analysis_version IS NULL AND OLD.analysis_status='RUNNING' AND NEW.analysis_status='SUCCEEDED'
        AND NEW.publication_outcome='PUBLISHED' AND fn_be3_is_table_owner(TG_RELID)) THEN
        RAISE EXCEPTION 'Publication number is assigned only by successful publication' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION fn_be3_combine_judgments(statuses text[], operator text) RETURNS text
LANGUAGE sql IMMUTABLE AS $$
    SELECT CASE
        WHEN statuses IS NULL OR cardinality(statuses)=0 THEN NULL
        WHEN operator='AND' THEN (SELECT s FROM unnest(statuses) s ORDER BY array_position(
            ARRAY['PARTICIPATION_RESTRICTED','SOURCE_REVIEW_REQUIRED','COMPANY_INFO_REQUIRED','ACTION_REQUIRED','SATISFIED'],s) LIMIT 1)
        WHEN operator='OR' THEN (SELECT s FROM unnest(statuses) s ORDER BY array_position(
            ARRAY['SATISFIED','ACTION_REQUIRED','SOURCE_REVIEW_REQUIRED','COMPANY_INFO_REQUIRED','PARTICIPATION_RESTRICTED'],s) LIMIT 1)
        ELSE 'SOURCE_REVIEW_REQUIRED' END
$$;

CREATE FUNCTION fn_be3_rule_judgment(analysis uuid, rule uuid) RETURNS text
LANGUAGE plpgsql STABLE SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE node record; stored record; children text[]; composed text;
BEGIN
    SELECT r.rule_kind,r.logical_operator INTO STRICT node FROM "${flyway:defaultSchema}".eligibility_rule r WHERE r.id=rule;
    SELECT e.judgment_status,e.is_not_applicable INTO stored FROM "${flyway:defaultSchema}".eligibility_results e
    WHERE e.analysis_id=analysis AND e.eligibility_rule_id=rule;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Eligibility result missing for rule %',rule USING ERRCODE='23514';
    END IF;
    IF stored.is_not_applicable THEN RETURN NULL; END IF;
    IF node.rule_kind<>'LOGICAL' THEN RETURN stored.judgment_status; END IF;
    SELECT array_agg(j ORDER BY c.rule_order,c.id) INTO children
    FROM (SELECT id,rule_order FROM "${flyway:defaultSchema}".eligibility_rule WHERE parent_rule_id=rule) c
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

CREATE FUNCTION fn_be3_result_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE parent "${flyway:defaultSchema}".company_opportunity_analyses%ROWTYPE; old_status text; related_revision uuid;
        related_analysis uuid; related_profile uuid;
BEGIN
    -- Lock both parents in a stable order before a possible reparenting.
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
    IF parent.analysis_status='SUCCEEDED' THEN
        RAISE EXCEPTION 'Children of successful analysis are immutable' USING ERRCODE='23514';
    END IF;
    CASE TG_TABLE_NAME
      WHEN 'eligibility_results' THEN
        SELECT opportunity_revision_id INTO related_revision FROM "${flyway:defaultSchema}".eligibility_rule WHERE id=NEW.eligibility_rule_id;
      WHEN 'requirement_results' THEN
        SELECT opportunity_revision_id INTO related_revision FROM "${flyway:defaultSchema}".requirement WHERE id=NEW.requirement_id;
      WHEN 'evaluation_preparation_results' THEN
        SELECT opportunity_revision_id INTO related_revision FROM "${flyway:defaultSchema}".evaluation_criterion WHERE id=NEW.evaluation_criterion_id;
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
    IF TG_TABLE_NAME IN ('eligibility_results','requirement_results','evaluation_preparation_results') AND
       related_revision IS DISTINCT FROM parent.opportunity_revision_id THEN
        RAISE EXCEPTION 'Result item belongs to another notice revision' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION fn_be3_job_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE total integer; ended integer;
BEGIN
    IF NEW.application_context_hash IS DISTINCT FROM "${flyway:defaultSchema}".fn_be3_application_context_hash(NEW.application_context_json) THEN
        RAISE EXCEPTION 'Job context hash differs from normalized stored context' USING ERRCODE='23514';
    END IF;
    IF TG_OP='INSERT' THEN
        IF NEW.job_status<>'QUEUED' OR NEW.affected_notice_count<>0 OR NEW.completed_notice_count<>0 THEN
            RAISE EXCEPTION 'New job must start QUEUED with zero items' USING ERRCODE='23514';
        END IF;
    ELSE
        IF (NEW.id,NEW.created_at,NEW.company_id,NEW.data_basis,NEW.application_context_json,NEW.application_context_hash,NEW.rules_version,
            NEW.trigger_type,NEW.change_type,NEW.changed_resource_type,NEW.changed_resource_id,NEW.changed_resource_version,
            NEW.source_profile_version,NEW.source_notice_version_no,NEW.requested_at)
           IS DISTINCT FROM
           (OLD.id,OLD.created_at,OLD.company_id,OLD.data_basis,OLD.application_context_json,OLD.application_context_hash,OLD.rules_version,
            OLD.trigger_type,OLD.change_type,OLD.changed_resource_type,OLD.changed_resource_id,OLD.changed_resource_version,
            OLD.source_profile_version,OLD.source_notice_version_no,OLD.requested_at) THEN
            -- A merge adds/advances queued 135 items and appends a 136 dispatch; it never rewrites the
            -- original 111 request. Worker status/retry/count/error fields remain mutable as before.
            RAISE EXCEPTION 'Job identity, original request, context and rules are immutable' USING ERRCODE='23514';
        END IF;
        IF NEW.job_status IS DISTINCT FROM OLD.job_status AND NOT (
            (OLD.job_status='QUEUED' AND NEW.job_status='PROCESSING') OR
            (OLD.job_status='PROCESSING' AND NEW.job_status IN ('SUCCEEDED','FAILED','CANCELLED'))) THEN
            RAISE EXCEPTION 'Invalid job status transition' USING ERRCODE='23514';
        END IF;
        SELECT count(*),count(*) FILTER (WHERE item_status IN ('SUCCEEDED','FAILED','CANCELLED'))
        INTO total,ended FROM "${flyway:defaultSchema}".analysis_job_items WHERE analysis_job_id=NEW.id;
        IF NEW.affected_notice_count<>total OR NEW.completed_notice_count<>ended OR
           (NEW.job_status='SUCCEEDED' AND ended<>total) THEN
            RAISE EXCEPTION 'Job counts/terminal items mismatch' USING ERRCODE='23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION fn_be3_item_guard() RETURNS trigger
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

CREATE FUNCTION fn_be3_refresh_job_counts() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE total integer; ended integer; failures integer; cancelled integer;
BEGIN
    SELECT count(*),count(*) FILTER(WHERE item_status IN ('SUCCEEDED','FAILED','CANCELLED')),
        count(*) FILTER(WHERE item_status='FAILED'),count(*) FILTER(WHERE item_status='CANCELLED')
    INTO total,ended,failures,cancelled FROM "${flyway:defaultSchema}".analysis_job_items WHERE analysis_job_id=NEW.analysis_job_id;
    UPDATE "${flyway:defaultSchema}".analysis_jobs SET affected_notice_count=total,completed_notice_count=ended,
        job_status=CASE WHEN job_status='PROCESSING' AND total>0 AND ended=total THEN
            CASE WHEN failures>0 THEN 'FAILED' WHEN cancelled=total THEN 'CANCELLED' ELSE 'SUCCEEDED' END
            ELSE job_status::text END,
        completed_at=CASE WHEN job_status='PROCESSING' AND total>0 AND ended=total THEN statement_timestamp() ELSE completed_at END,
        error_code=CASE WHEN job_status='PROCESSING' AND total>0 AND ended=total AND failures>0 THEN 'ANALYSIS_ITEM_FAILED' ELSE error_code END
    WHERE id=NEW.analysis_job_id;
    RETURN NULL;
END;
$$;

CREATE FUNCTION fn_be3_dispatch_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE job "${flyway:defaultSchema}".analysis_jobs%ROWTYPE;
BEGIN
    IF NOT fn_be3_is_table_owner(TG_RELID) THEN
        RAISE EXCEPTION 'Dispatch writes require trusted acceptance workflow' USING ERRCODE='42501';
    END IF;
    SELECT * INTO STRICT job FROM "${flyway:defaultSchema}".analysis_jobs WHERE id=NEW.analysis_job_id;
    -- A company-scoped dispatch may map to a company-scoped job of the same company, or (STALE_IGNORED against a
    -- notice fan-out job, ERD 111/135) to a fan-out job that carries an item for that company.
    IF job.data_basis<>NEW.data_basis OR
       (NEW.company_id IS NOT NULL AND job.company_id IS NOT NULL AND NEW.company_id<>job.company_id) OR
       (NEW.company_id IS NOT NULL AND job.company_id IS NULL AND NOT EXISTS (
            SELECT 1 FROM "${flyway:defaultSchema}".analysis_job_items i WHERE i.analysis_job_id=job.id AND i.company_id=NEW.company_id)) THEN
        RAISE EXCEPTION 'Dispatch job scope mismatch' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION fn_be3_invalidation_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE target_company uuid;
BEGIN
    IF NOT fn_be3_is_table_owner(TG_RELID) THEN
        RAISE EXCEPTION 'Invalidations require trusted workflow' USING ERRCODE='42501';
    END IF;
    CASE NEW.target_type
      WHEN 'NOTICE' THEN
        IF NOT EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".opportunity WHERE id=NEW.target_id AND unit_type='APPLICATION_UNIT') THEN
            RAISE EXCEPTION 'Unknown application-unit notice' USING ERRCODE='23503';
        END IF;
      WHEN 'COMPANY_DOCUMENT' THEN
        SELECT company_id INTO target_company FROM "${flyway:defaultSchema}".company_documents WHERE id=NEW.target_id;
      WHEN 'COMPANY_PROFILE_ITEM' THEN
        SELECT company_id INTO target_company FROM "${flyway:defaultSchema}".user_supplements WHERE id=NEW.target_id;
      WHEN 'COMPANY_MEMBER' THEN
        SELECT company_id INTO target_company FROM "${flyway:defaultSchema}".company_members WHERE id=NEW.target_id;
      ELSE RAISE EXCEPTION 'Unknown invalidation target' USING ERRCODE='23514';
    END CASE;
    IF NEW.target_type<>'NOTICE' AND
       (target_company IS DISTINCT FROM NEW.company_id OR target_company IS NULL OR
        (NEW.data_basis IS NOT NULL AND NEW.data_basis<>'COMPANY_SHARED')) THEN
        RAISE EXCEPTION 'Invalidation target company/basis mismatch' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION fn_be3_pointer_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE identity record;
BEGIN
    IF TG_OP='DELETE' THEN RAISE EXCEPTION 'Block/replace pointers; do not delete them' USING ERRCODE='23514'; END IF;
    IF NOT fn_be3_is_table_owner(TG_RELID) THEN
        RAISE EXCEPTION 'Pointer writes require trusted publication workflow' USING ERRCODE='42501';
    END IF;
    SELECT * INTO identity FROM "${flyway:defaultSchema}".v_analysis_identity WHERE analysis_id=NEW.analysis_id;
    IF NOT FOUND OR identity.analysis_status<>'SUCCEEDED' OR identity.publication_outcome<>'PUBLISHED' OR
       identity.company_id IS DISTINCT FROM NEW.company_id OR identity.opportunity_id IS DISTINCT FROM NEW.opportunity_id OR
       identity.data_basis IS DISTINCT FROM NEW.data_basis OR identity.request_sequence<>NEW.published_request_sequence OR
       identity.final_quality_transition_seq IS DISTINCT FROM NEW.published_quality_transition_seq THEN
        RAISE EXCEPTION 'Pointer analysis/company/notice/basis/version mismatch' USING ERRCODE='23514';
    END IF;
    IF TG_OP='UPDATE' THEN
        IF (NEW.company_id,NEW.opportunity_id,NEW.data_basis) IS DISTINCT FROM (OLD.company_id,OLD.opportunity_id,OLD.data_basis) THEN
            RAISE EXCEPTION 'Pointer identity is immutable' USING ERRCODE='23514';
        END IF;
        IF OLD.publication_status IN ('BLOCKED','REVIEW_REQUIRED') AND NEW.publication_status='VISIBLE' AND NEW.analysis_id=OLD.analysis_id THEN
            RAISE EXCEPTION 'Do not re-expose an old analysis' USING ERRCODE='23514';
        END IF;
    END IF;
    IF NEW.data_basis='PUBLIC_ONLY' AND NEW.publication_status='VISIBLE' AND
       NOT fn_be3_has_active_admin_candidate(NEW.company_id) THEN
        RAISE EXCEPTION 'Public publication requires active admin candidate' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION fn_be3_change_scope_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE next_row record; prev_row record;
BEGIN
    IF NOT fn_be3_is_table_owner(TG_RELID) THEN
        RAISE EXCEPTION 'Publication history requires trusted workflow' USING ERRCODE='42501';
    END IF;
    SELECT * INTO next_row FROM "${flyway:defaultSchema}".v_analysis_identity WHERE analysis_id=NEW.new_analysis_id;
    IF NOT FOUND OR next_row.analysis_status<>'SUCCEEDED' OR
       (next_row.company_id,next_row.opportunity_id,next_row.data_basis) IS DISTINCT FROM
       (NEW.company_id,NEW.opportunity_id,NEW.data_basis) THEN
        RAISE EXCEPTION 'Change history new-analysis scope mismatch' USING ERRCODE='23514';
    END IF;
    IF NEW.previous_analysis_id IS NOT NULL THEN
        SELECT * INTO prev_row FROM "${flyway:defaultSchema}".v_analysis_identity WHERE analysis_id=NEW.previous_analysis_id;
        IF NOT FOUND OR prev_row.analysis_status<>'SUCCEEDED' OR
           (prev_row.company_id,prev_row.opportunity_id,prev_row.data_basis) IS DISTINCT FROM
           (NEW.company_id,NEW.opportunity_id,NEW.data_basis) THEN
            RAISE EXCEPTION 'Change history previous-analysis scope mismatch' USING ERRCODE='23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION fn_be3_pointer_change_logged() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE previous uuid;
BEGIN
    IF TG_OP='UPDATE' THEN
        IF NEW.analysis_id=OLD.analysis_id THEN RETURN NULL; END IF;
        previous:=OLD.analysis_id;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".recommendation_changes c
        WHERE c.new_analysis_id=NEW.analysis_id AND c.previous_analysis_id IS NOT DISTINCT FROM previous
          AND c.company_id=NEW.company_id AND c.opportunity_id=NEW.opportunity_id AND c.data_basis=NEW.data_basis) THEN
        RAISE EXCEPTION 'Pointer change requires matching publication history' USING ERRCODE='23514';
    END IF;
    RETURN NULL;
END;
$$;

-- No application execution until phase-2 integrity installation and explicit activation.
DO $phase1_function_acl$
DECLARE f record;
BEGIN
    FOR f IN SELECT p.oid,p.oid::regprocedure AS signature FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
        WHERE n.nspname='${flyway:defaultSchema}' AND p.proname=ANY(ARRAY['fn_be3_is_table_owner','fn_be3_has_active_admin_candidate','fn_be3_append_only','fn_be3_touch_updated_at','fn_be3_check_json_api_refs','fn_be3_json_refs_guard','fn_be3_profile_evidence_usable','fn_be3_analysis_guard','fn_be3_analysis_version_guard','fn_be3_combine_judgments','fn_be3_rule_judgment','fn_be3_result_guard','fn_be3_job_guard','fn_be3_item_guard','fn_be3_refresh_job_counts','fn_be3_dispatch_guard','fn_be3_invalidation_guard','fn_be3_pointer_guard','fn_be3_change_scope_guard','fn_be3_pointer_change_logged']) LOOP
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

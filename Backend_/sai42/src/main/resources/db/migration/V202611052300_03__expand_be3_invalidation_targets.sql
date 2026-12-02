-- Phase-2 extension of the phase-1 schema. Not an applied Flyway migration.
-- Install after the phase-1 definitions; 12 adds CALL targeting and atomic purge.
DO $$ DECLARE c record; BEGIN
  FOR c IN SELECT conname FROM pg_constraint WHERE contypid='d_invalidation_target_type'::regtype LOOP
    EXECUTE format('ALTER DOMAIN d_invalidation_target_type DROP CONSTRAINT %I',c.conname);
  END LOOP;
END $$;
ALTER DOMAIN d_invalidation_target_type ADD CONSTRAINT ck_invalidation_target_type
 CHECK(VALUE IN ('COMPANY_DOCUMENT','COMPANY_PROFILE_ITEM','COMPANY_COLLECTED_ITEM','COMPANY_MEMBER','NOTICE'));
ALTER TABLE analysis_invalidations ALTER COLUMN target_id TYPE text USING target_id::text;
DO $$ DECLARE c record; BEGIN
  FOR c IN SELECT conname FROM pg_constraint WHERE conrelid='analysis_invalidations'::regclass
      AND contype='c' AND pg_get_constraintdef(oid) LIKE '%COMPANY_PROFILE_ITEM_DELETED%'
  LOOP EXECUTE format('ALTER TABLE analysis_invalidations DROP CONSTRAINT %I',c.conname); END LOOP;
END $$;
ALTER TABLE analysis_invalidations ADD CONSTRAINT ck_invalidation_reason_target CHECK
 ((reason::text,target_type::text) IN (('COMPANY_EVIDENCE_DELETED','COMPANY_DOCUMENT'),
 ('COMPANY_PROFILE_ITEM_DELETED','COMPANY_PROFILE_ITEM'),('COMPANY_PROFILE_ITEM_DELETED','COMPANY_COLLECTED_ITEM'),
 ('ADMIN_AUTHORITY_REVOKED','COMPANY_MEMBER'),('NOTICE_CANCELLED','NOTICE')));

CREATE FUNCTION fn_be3_evidence_matches_invalidation(evidence uuid,company uuid,kind text,target text)
RETURNS boolean LANGUAGE sql STABLE SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
 SELECT EXISTS(SELECT FROM "${flyway:defaultSchema}".company_profile_revision_evidence pe
 JOIN "${flyway:defaultSchema}".company_evidence e ON e.id=pe.company_evidence_id
 LEFT JOIN "${flyway:defaultSchema}".user_supplements s ON s.id=e.user_supplement_id
 LEFT JOIN "${flyway:defaultSchema}".company_document_value_reviews vr ON vr.id=s.company_document_value_review_id
 LEFT JOIN "${flyway:defaultSchema}".company_document_extracted_values ev ON ev.id=vr.company_document_extracted_value_id
 LEFT JOIN "${flyway:defaultSchema}".company_document_extraction_runs er ON er.id=ev.company_document_extraction_run_id
 LEFT JOIN "${flyway:defaultSchema}".company_documents d ON d.id=er.company_document_id
 LEFT JOIN "${flyway:defaultSchema}".source_observations o ON o.id=e.source_observation_id
 WHERE pe.id=evidence AND e.company_id=company AND (
   (kind='COMPANY_PROFILE_ITEM' AND s.item_id::text=target) OR
   (kind='COMPANY_DOCUMENT' AND (d.id::text=target OR EXISTS(SELECT FROM "${flyway:defaultSchema}".company_document_evidence_links de
       WHERE de.company_evidence_id=e.id AND de.company_document_id::text=target))) OR
   (kind='COMPANY_MEMBER' AND EXISTS(SELECT FROM "${flyway:defaultSchema}".company_members m WHERE m.id::text=target
       AND m.company_id=company AND (s.author_user_id=m.user_id OR d.uploaded_by_user_id=m.user_id))) OR
   (kind='COMPANY_COLLECTED_ITEM' AND (
     (split_part(target,':',1)='PERFORMANCE_RECORD' AND (o.value_json->>'projectId'=substr(target,20)
       OR EXISTS(SELECT FROM "${flyway:defaultSchema}".company_project_evidence ce WHERE ce.company_evidence_id=e.id
          AND ce.company_project_id::text=substr(target,20)))) OR
     (split_part(target,':',1)='PATENT' AND o.field_code='patent' AND o.scope_json->>'applicationNo'=substr(target,8)) OR
     (split_part(target,':',1)='PROFILE_VALUE' AND o.field_code||'|'||o.scope_key=substr(target,15))
   ))))
$$;

CREATE FUNCTION fn_be3_llm_invalidation_targets(kind text,target text,company uuid)
RETURNS TABLE(analysis_id uuid,company_id uuid,opportunity_id uuid,data_basis text,opportunity_revision_id uuid)
LANGUAGE sql STABLE SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
 SELECT a.id,p.company_id,r.opportunity_id,a.data_basis::text,a.opportunity_revision_id
 FROM "${flyway:defaultSchema}".company_opportunity_analyses a JOIN "${flyway:defaultSchema}".company_profile_revisions p ON p.id=a.company_profile_revision_id
 JOIN "${flyway:defaultSchema}".opportunity_revision r ON r.id=a.opportunity_revision_id WHERE false
$$;

CREATE FUNCTION fn_be3_invalidation_targets(kind text,target text,company uuid)
RETURNS TABLE(analysis_id uuid,company_id uuid,opportunity_id uuid,data_basis text,opportunity_revision_id uuid)
LANGUAGE sql STABLE SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
 SELECT DISTINCT a.id,cr.company_id,cr.opportunity_id,cr.data_basis::text,a.opportunity_revision_id
 FROM "${flyway:defaultSchema}".current_recommendations cr JOIN "${flyway:defaultSchema}".company_opportunity_analyses a ON a.id=cr.analysis_id
 WHERE a.publication_outcome='PUBLISHED' AND a.current_validity IN ('CURRENT','REVIEW_REQUIRED') AND
 ((kind='NOTICE' AND cr.opportunity_id::text=target) OR (kind<>'NOTICE' AND cr.company_id=company
  AND (kind='COMPANY_COLLECTED_ITEM' OR cr.data_basis='COMPANY_SHARED') AND EXISTS(
   SELECT FROM "${flyway:defaultSchema}".analysis_evidence_links l WHERE l.analysis_id=a.id AND
    "${flyway:defaultSchema}".fn_be3_evidence_matches_invalidation(l.company_profile_revision_evidence_id,company,kind,target))))
$$;
CREATE OR REPLACE FUNCTION fn_be3_invalidation_targets(kind text,target uuid,company uuid)
RETURNS TABLE(analysis_id uuid,company_id uuid,opportunity_id uuid,data_basis text,opportunity_revision_id uuid)
LANGUAGE sql STABLE SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
 SELECT * FROM "${flyway:defaultSchema}".fn_be3_invalidation_targets(kind,target::text,company)
$$;
CREATE FUNCTION fn_be3_invalidation_lock_targets(kind text,target text,company uuid)
RETURNS TABLE(analysis_id uuid,company_id uuid,opportunity_id uuid,data_basis text,opportunity_revision_id uuid)
LANGUAGE sql STABLE SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
 SELECT * FROM "${flyway:defaultSchema}".fn_be3_invalidation_targets(kind,target,company)
 UNION SELECT * FROM "${flyway:defaultSchema}".fn_be3_llm_invalidation_targets(kind,target,company)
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

CREATE OR REPLACE FUNCTION sp_invalidate_analyses(
    p_invalidation_id uuid,p_reason text,p_target_type text,p_target_id text,
    p_company_id uuid,p_producer text,p_occurred_at timestamptz,p_data_basis text DEFAULT NULL)
RETURNS integer LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE previous "${flyway:defaultSchema}".analysis_invalidations%ROWTYPE; revs uuid[]; before_ids uuid[]; after_ids uuid[];
        target record; affected integer;
BEGIN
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
    INSERT INTO "${flyway:defaultSchema}".analysis_invalidations
        (id,reason,target_type,target_id,company_id,data_basis,requested_by_module,
         invalidated_analysis_count,occurred_at,processed_at)
    VALUES(p_invalidation_id,p_reason,p_target_type,p_target_id,p_company_id,p_data_basis,p_producer,
           affected,p_occurred_at,statement_timestamp());
    UPDATE "${flyway:defaultSchema}".company_opportunity_analyses SET current_validity='INVALIDATED',invalidation_id=p_invalidation_id,
        invalidation_reason=p_reason,invalidated_at=statement_timestamp() WHERE id=ANY(after_ids);
    UPDATE "${flyway:defaultSchema}".current_recommendations SET publication_status='BLOCKED',blocked_at=statement_timestamp(),block_reason=p_reason
    WHERE analysis_id=ANY(after_ids);
    IF to_regprocedure('"${flyway:defaultSchema}".sp_be3_llm_purge(uuid,text,uuid,text,text,timestamp with time zone)') IS NOT NULL THEN
        PERFORM "${flyway:defaultSchema}".sp_be3_llm_purge(p_invalidation_id,p_reason,p_company_id,p_target_type,p_target_id,p_occurred_at);
    END IF;
    RETURN affected;
END;
$$;
REVOKE ALL ON FUNCTION sp_invalidate_analyses(uuid,text,text,text,uuid,text,timestamptz,text) FROM PUBLIC;

CREATE OR REPLACE FUNCTION sp_invalidate_analyses(
 p_invalidation_id uuid,p_reason text,p_target_type text,p_target_id uuid,
 p_company_id uuid,p_producer text,p_occurred_at timestamptz,p_data_basis text DEFAULT NULL)
RETURNS integer LANGUAGE sql SECURITY DEFINER SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
 SELECT "${flyway:defaultSchema}".sp_invalidate_analyses(p_invalidation_id,p_reason,p_target_type,p_target_id::text,
   p_company_id,p_producer,p_occurred_at,p_data_basis)
$$;
REVOKE ALL ON FUNCTION sp_invalidate_analyses(uuid,text,text,uuid,uuid,text,timestamptz,text) FROM PUBLIC;
-- Phase-1 may have definitions only. Install the target guard here as part of this extension.
DROP TRIGGER IF EXISTS tg_be3_invalidation_guard ON analysis_invalidations;
CREATE TRIGGER tg_be3_invalidation_guard BEFORE INSERT ON analysis_invalidations
 FOR EACH ROW EXECUTE FUNCTION fn_be3_invalidation_guard();
DO $$ DECLARE f record; r record; BEGIN
 FOR f IN SELECT oid::regprocedure signature FROM pg_proc WHERE pronamespace='${flyway:defaultSchema}'::regnamespace
 AND proname IN ('fn_be3_evidence_matches_invalidation','fn_be3_invalidation_lock_targets',
 'fn_be3_invalidation_targets','fn_be3_llm_invalidation_targets','fn_be3_invalidation_guard','sp_invalidate_analyses') LOOP
   EXECUTE format('REVOKE ALL ON FUNCTION %s FROM PUBLIC',f.signature);
   FOR r IN SELECT DISTINCT pg_get_userbyid(x.grantee) role_name FROM pg_proc p
       CROSS JOIN LATERAL aclexplode(p.proacl) x WHERE p.oid=f.signature::oid AND x.grantee<>0 AND x.grantee<>p.proowner LOOP
      EXECUTE format('REVOKE ALL ON FUNCTION %s FROM %I',f.signature,r.role_name);
   END LOOP;
 END LOOP;
END $$;

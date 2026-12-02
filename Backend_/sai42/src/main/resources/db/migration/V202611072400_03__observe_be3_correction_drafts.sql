-- 정정 DRAFT 관측(체크리스트 §9, BE2 11-07 합의). BE2 139가 공개 공고에 정정 DRAFT가 생기거나 바뀔 때
-- NOTICE_CORRECTION_DRAFTED를 basis별로 보낸다. BE3는 작업을 만들지 않고 게시 추천마다 비교 판정을 남긴 뒤
-- OBSERVED(작업 ID 없음)로 응답한다. 게시는 철회하지 않는다(DRAFT 차이만으로는 철회 없음).
-- BE2 139 DELIVERED 제약·BE1 공용 OutboxDelivery 변경은 이 마이그레이션 뒤 각 담당이 반영한다.

-- 1. 공용 도메인 값(BE2 요청: BE3 마이그레이션에서 추가)
ALTER DOMAIN d_dispatch_disposition DROP CONSTRAINT d_dispatch_disposition_check;
ALTER DOMAIN d_dispatch_disposition ADD CONSTRAINT d_dispatch_disposition_check
    CHECK (VALUE IN ('CREATED', 'DUPLICATE', 'MERGED', 'STALE_IGNORED', 'OBSERVED'));

ALTER DOMAIN d_reanalysis_trigger DROP CONSTRAINT d_reanalysis_trigger_check;
ALTER DOMAIN d_reanalysis_trigger ADD CONSTRAINT d_reanalysis_trigger_check
    CHECK (VALUE IN ('COMPANY_PROFILE_CHANGED', 'COMPANY_EVIDENCE_CONFIRMED', 'COMPANY_EVIDENCE_DELETED',
                     'COMPANY_INFO_RESPONSE_RECORDED', 'ADMIN_AUTHORITY_REVOKED', 'INTEREST_INDUSTRIES_CHANGED',
                     'NOTICE_VERSION_CREATED', 'NOTICE_CORRECTED', 'ON_DEMAND_REQUESTED', 'SCHEDULED_DAILY_REFRESH',
                     'NOTICE_VERSION_READY', 'NOTICE_ANALYSIS_INPUT_CHANGED', 'NOTICE_CORRECTION_DRAFTED'));

-- 2. 관측 트리거는 분석 작업(111)을 만들지 않는다
ALTER TABLE analysis_jobs ADD CONSTRAINT ck_be3_job_not_correction_observation
    CHECK (trigger_type <> 'NOTICE_CORRECTION_DRAFTED');

-- 3. 136: 관측 응답만 작업 ID 없이 남는다. 관측 트리거와 OBSERVED는 서로를 요구한다
ALTER TABLE analysis_job_dispatches ALTER COLUMN analysis_job_id DROP NOT NULL;
ALTER TABLE analysis_job_dispatches ADD CONSTRAINT ck_be3_dispatch_correction_observation CHECK (
    (disposition = 'OBSERVED') = (analysis_job_id IS NULL)
    AND (disposition = 'OBSERVED') = (trigger_type = 'NOTICE_CORRECTION_DRAFTED')
    AND (disposition <> 'OBSERVED' OR company_id IS NULL));

CREATE OR REPLACE FUNCTION fn_be3_dispatch_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE job "${flyway:defaultSchema}".analysis_jobs%ROWTYPE;
BEGIN
    IF NOT fn_be3_is_table_owner(TG_RELID) THEN
        RAISE EXCEPTION 'Dispatch writes require trusted acceptance workflow' USING ERRCODE='42501';
    END IF;
    -- Correction-draft observations carry no job (ck_be3_dispatch_correction_observation enforces the shape).
    IF NEW.disposition='OBSERVED' THEN
        RETURN NEW;
    END IF;
    IF NEW.analysis_job_id IS NULL THEN
        RAISE EXCEPTION 'Only correction-draft observations are recorded without a job' USING ERRCODE='23514';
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

-- 4. 관측 결과(BE3 내부). 게시 분석마다 판정 하나. 공개 API·변경 이력(114)에는 노출하지 않는다
CREATE TABLE analysis_correction_observations (
    id uuid NOT NULL PRIMARY KEY,
    dispatch_request_id uuid NOT NULL REFERENCES analysis_job_dispatches (dispatch_request_id),
    analysis_id uuid NOT NULL REFERENCES company_opportunity_analyses (id),
    data_basis d_data_basis NOT NULL,
    published_version_id uuid NOT NULL,
    draft_version_id uuid,
    impact text NOT NULL CHECK (impact IN ('NO_DRAFT', 'DISPLAY_ONLY', 'ANALYSIS_INPUT_CHANGED', 'UNDETERMINED')),
    reason text NOT NULL CHECK (reason ~ '^[A-Z][A-Z0-9_]{0,63}$'),
    input_changes_json jsonb NOT NULL CHECK (jsonb_typeof(input_changes_json) = 'array'),
    observed_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (dispatch_request_id, analysis_id)
);
CREATE INDEX ix_be3_correction_observations_analysis ON analysis_correction_observations (analysis_id, observed_at DESC);

-- 5. 관측 기록 진입점(owner 실행). 같은 dispatchRequestId 재전달은 같은 요청이면 OBSERVED, 다르면 23514
CREATE FUNCTION sp_be3_observe_correction_draft(
    p_dispatch_request_id uuid, p_producer text, p_data_basis text, p_notice_id uuid, p_change_type text,
    p_source_notice_version_no bigint, p_request_payload_json jsonb, p_observations jsonb)
RETURNS text LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE existing "${flyway:defaultSchema}".analysis_job_dispatches%ROWTYPE; entry jsonb; target record;
BEGIN
    IF p_dispatch_request_id IS NULL OR p_producer IS DISTINCT FROM 'BE2' OR p_notice_id IS NULL
       OR p_change_type IS DISTINCT FROM 'MODIFIED' OR jsonb_typeof(p_request_payload_json) IS DISTINCT FROM 'object'
       OR jsonb_typeof(p_observations) IS DISTINCT FROM 'array' THEN
        RAISE EXCEPTION 'Invalid correction-draft observation request' USING ERRCODE='22023';
    END IF;
    PERFORM "${flyway:defaultSchema}".fn_be3_lock_dispatch_id(p_dispatch_request_id);
    SELECT * INTO existing FROM "${flyway:defaultSchema}".analysis_job_dispatches WHERE dispatch_request_id=p_dispatch_request_id;
    IF FOUND THEN
        IF existing.disposition<>'OBSERVED' OR existing.producer::text<>p_producer OR existing.data_basis::text<>p_data_basis
           OR existing.change_type::text IS DISTINCT FROM p_change_type
           OR existing.source_notice_version_no IS DISTINCT FROM p_source_notice_version_no
           OR existing.request_payload_json IS DISTINCT FROM p_request_payload_json THEN
            RAISE EXCEPTION 'Dispatch ID reused with a different request' USING ERRCODE='23514';
        END IF;
        RETURN 'OBSERVED';
    END IF;
    INSERT INTO "${flyway:defaultSchema}".analysis_job_dispatches
        (dispatch_request_id,analysis_job_id,producer,disposition,company_id,data_basis,trigger_type,change_type,
         source_profile_version,source_notice_version_no,request_payload_json,received_at)
    VALUES (p_dispatch_request_id,NULL,p_producer,'OBSERVED',NULL,p_data_basis,'NOTICE_CORRECTION_DRAFTED',p_change_type,
            NULL,p_source_notice_version_no,p_request_payload_json,statement_timestamp());
    FOR entry IN SELECT value FROM jsonb_array_elements(p_observations) LOOP
        -- 관측 대상은 이 basis의 게시 분석이고, 요청한 공고 또는 그 직속 신청 단위의 버전이어야 한다
        SELECT a.id INTO target FROM "${flyway:defaultSchema}".company_opportunity_analyses a
          JOIN "${flyway:defaultSchema}".opportunity_revision r ON r.id=a.opportunity_revision_id
          LEFT JOIN "${flyway:defaultSchema}".opportunity_revision parent ON parent.id=r.parent_opportunity_revision_id
         WHERE a.id=(entry->>'analysisId')::uuid AND a.data_basis::text=p_data_basis AND a.publication_outcome='PUBLISHED'
           AND (r.opportunity_id=p_notice_id OR parent.opportunity_id=p_notice_id);
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Observation target is not a published analysis of this notice and basis' USING ERRCODE='23514';
        END IF;
        INSERT INTO "${flyway:defaultSchema}".analysis_correction_observations
            (id,dispatch_request_id,analysis_id,data_basis,published_version_id,draft_version_id,impact,reason,input_changes_json)
        VALUES ((entry->>'id')::uuid,p_dispatch_request_id,target.id,p_data_basis,(entry->>'publishedVersionId')::uuid,
                (entry->>'draftVersionId')::uuid,entry->>'impact',entry->>'reason',coalesce(entry->'inputChanges','[]'::jsonb));
    END LOOP;
    RETURN 'OBSERVED';
END;
$$;
REVOKE ALL ON FUNCTION sp_be3_observe_correction_draft(uuid,text,text,uuid,text,bigint,jsonb,jsonb) FROM PUBLIC;

-- 6. 런타임 역할 설정기에 관측 진입점과 관측 표 읽기를 더한다(나머지 경계는 그대로)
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
        'analysis_correction_observations'] LOOP
        EXECUTE format('REVOKE ALL ON TABLE %I.%I FROM %I','${flyway:defaultSchema}',table_name,runtime_role);
        EXECUTE format('GRANT SELECT ON TABLE %I.%I TO %I','${flyway:defaultSchema}',table_name,runtime_role);
    END LOOP;
    FOREACH table_name IN ARRAY ARRAY['company_opportunity_analyses','eligibility_results','requirement_results',
        'evaluation_preparation_results','analysis_evidence_links','analysis_filter_results'] LOOP
        EXECUTE format('GRANT INSERT,UPDATE ON TABLE %I.%I TO %I','${flyway:defaultSchema}',table_name,runtime_role);
    END LOOP;
    FOREACH table_name IN ARRAY ARRAY['analysis_jobs','analysis_job_items'] LOOP
        EXECUTE format('GRANT UPDATE ON TABLE %I.%I TO %I','${flyway:defaultSchema}',table_name,runtime_role);
    END LOOP;
    EXECUTE format('GRANT SELECT ON %I.v_operational_readiness TO %I','${flyway:defaultSchema}',runtime_role);
    FOR f IN SELECT p.oid::regprocedure AS signature FROM pg_proc p
        WHERE p.pronamespace='${flyway:defaultSchema}'::regnamespace AND p.proname IN
            ('sp_accept_reanalysis_request','sp_invalidate_analyses','sp_block_recommendations','sp_be3_observe_correction_draft',
             'fn_be3_lock_revision_chain','fn_lock_company_opportunity_basis','fn_quality_policy') LOOP
        EXECUTE format('GRANT EXECUTE ON FUNCTION %s TO %I',f.signature,runtime_role);
    END LOOP;
    IF has_table_privilege(runtime_role,'"${flyway:defaultSchema}".current_recommendations','INSERT,UPDATE,DELETE,TRUNCATE')
       OR has_table_privilege(runtime_role,'"${flyway:defaultSchema}".analysis_job_dispatches','INSERT')
       OR has_table_privilege(runtime_role,'"${flyway:defaultSchema}".analysis_correction_observations','INSERT,UPDATE,DELETE,TRUNCATE')
       OR has_function_privilege(runtime_role,'"${flyway:defaultSchema}".sp_configure_be3_runtime_role(name)','EXECUTE') THEN
        RAISE EXCEPTION 'Inherited/default ACL defeats the BE3 privilege boundary' USING ERRCODE='42501';
    END IF;
END;
$$;
REVOKE ALL ON FUNCTION sp_configure_be3_runtime_role(name) FROM PUBLIC;

-- 7. 운영 활성화 전까지 앱 역할에 닫는다(기본 ACL이 연 권한 포함)
DO $$
DECLARE f record;
BEGIN
    IF EXISTS (SELECT FROM pg_roles WHERE rolname='sai42_app') THEN
        REVOKE ALL ON TABLE analysis_correction_observations FROM sai42_app;
        IF has_table_privilege('sai42_app','"${flyway:defaultSchema}".analysis_correction_observations','SELECT,INSERT,UPDATE,DELETE') THEN
            RAISE EXCEPTION 'Inactive BE3 table reachable through role inheritance' USING ERRCODE='42501';
        END IF;
    END IF;
    FOR f IN SELECT p.oid,p.oid::regprocedure AS signature FROM pg_proc p
        WHERE p.pronamespace='${flyway:defaultSchema}'::regnamespace
          AND p.proname IN ('sp_be3_observe_correction_draft','sp_configure_be3_runtime_role','fn_be3_dispatch_guard') LOOP
        EXECUTE format('REVOKE ALL ON FUNCTION %s FROM PUBLIC',f.signature);
        IF EXISTS (SELECT FROM pg_roles WHERE rolname='sai42_app') THEN
            EXECUTE format('REVOKE ALL ON FUNCTION %s FROM sai42_app',f.signature);
            IF has_function_privilege('sai42_app',f.oid,'EXECUTE') THEN
                RAISE EXCEPTION 'Inactive BE3 function executable through role inheritance: %',f.signature USING ERRCODE='42501';
            END IF;
        END IF;
    END LOOP;
END $$;

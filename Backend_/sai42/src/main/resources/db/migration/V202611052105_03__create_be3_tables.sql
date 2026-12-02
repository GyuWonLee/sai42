-- BE3 phase 1 / C02, PostgreSQL 16. Definitions only; application writes and workflows remain disabled.
-- Phase-2 FKs, integrity triggers, publication/block workflows and activation grants are deliberately absent.
DO $be3_prerequisites$
DECLARE
    missing text;
BEGIN
    SELECT string_agg(required_name, ' , ' ORDER BY required_name) INTO missing
    FROM unnest(ARRAY[
        'd_application_scope',
        'd_data_basis',
        'd_dispatch_disposition',
        'd_job_status',
        'd_outbox_producer',
        'd_reanalysis_change_type',
        'd_reanalysis_trigger'
]::text[]) AS required(required_name)
    WHERE NOT EXISTS (SELECT 1 FROM pg_type WHERE oid = to_regtype(required_name) AND typtype = 'd');
    IF missing IS NOT NULL THEN
        RAISE EXCEPTION 'BE3 prerequisites missing domains: %', missing USING ERRCODE = '42704';
    END IF;
    IF to_regprocedure('fn_check_application_context_json(jsonb)') IS NULL
       OR to_regprocedure('fn_check_quality_decision_json(jsonb,boolean)') IS NULL
       OR to_regprocedure('fn_check_result_summary_json(jsonb)') IS NULL THEN
        RAISE EXCEPTION 'BE3 requires application-context, quality-decision (boolean DEFAULT false), result-summary JSON validators' USING ERRCODE = '42883';
    END IF;
END;
$be3_prerequisites$;

CREATE DOMAIN d_analysis_evidence_links_evidence_role AS text
    CHECK (VALUE IN ('SUPPORTING','CONTRADICTING','REFERENCE'));
CREATE DOMAIN d_analysis_filter_results_application_status AS text
    CHECK (VALUE IN ('PASSED','EXCLUDED','NOT_APPLICABLE','UNDETERMINED'));
CREATE DOMAIN d_evaluation_preparation_results_preparation_status AS text
    CHECK (VALUE IN ('READY','PREPARATION_REQUIRED','COMPANY_INFO_REQUIRED','SOURCE_REVIEW_REQUIRED','NOT_APPLICABLE','NOT_EVALUATED'));
CREATE DOMAIN d_analysis_status AS text CHECK (VALUE IN ('PENDING', 'RUNNING', 'SUCCEEDED', 'FAILED'));
CREATE DOMAIN d_fit_summary AS text CHECK (VALUE IN ('HIGH', 'MEDIUM', 'LOW', 'UNDETERMINED'));
CREATE DOMAIN d_relevance_status AS text CHECK (VALUE IN ('DIRECT', 'PARTIAL', 'INDIRECT', 'NO_EVIDENCE'));
CREATE DOMAIN d_publication_outcome AS text CHECK (VALUE IN ('PENDING', 'PUBLISHED', 'SUPERSEDED', 'QUALITY_NOT_ALLOWED'));
CREATE DOMAIN d_publication_status AS text CHECK (VALUE IN ('VISIBLE', 'BLOCKED', 'REVIEW_REQUIRED'));
CREATE DOMAIN d_change_type AS text CHECK (VALUE IN ('INITIAL', 'REPLACE'));
CREATE DOMAIN d_judgment_status AS text
    CHECK (VALUE IN ('SATISFIED', 'ACTION_REQUIRED', 'PARTICIPATION_RESTRICTED', 'COMPANY_INFO_REQUIRED', 'SOURCE_REVIEW_REQUIRED'));
CREATE DOMAIN d_recommendation_group AS text
    CHECK (VALUE IN ('PRIORITY_REVIEW', 'FIT_REVIEW', 'CHECK_BEFORE_REVIEW', 'ENRICHMENT_REQUIRED', 'EXCLUDED_ELIGIBILITY', 'EXCLUDED_TASK_FIT'));
CREATE DOMAIN d_current_validity AS text CHECK (VALUE IN ('NO_RESULT', 'CURRENT', 'REVIEW_REQUIRED', 'INVALIDATED'));
CREATE DOMAIN d_invalidation_reason AS text
    CHECK (VALUE IN ('COMPANY_EVIDENCE_DELETED', 'COMPANY_PROFILE_ITEM_DELETED', 'ADMIN_AUTHORITY_REVOKED', 'NOTICE_CANCELLED'));
CREATE DOMAIN d_invalidation_target_type AS text CHECK (VALUE IN ('COMPANY_DOCUMENT', 'COMPANY_PROFILE_ITEM', 'COMPANY_MEMBER', 'NOTICE'));

CREATE TABLE company_opportunity_analyses (
    id uuid NOT NULL PRIMARY KEY,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    opportunity_revision_id uuid NOT NULL,
    start_quality_transition_id uuid,
    final_quality_transition_id uuid,
    company_profile_revision_id uuid NOT NULL,
    analysis_job_id uuid,
    analysis_job_item_id uuid,
    data_basis d_data_basis NOT NULL,
    analysis_status d_analysis_status NOT NULL,
    request_sequence bigint NOT NULL CHECK (request_sequence > 0),
    publication_outcome d_publication_outcome NOT NULL,
    policy_version text NOT NULL CHECK (btrim(policy_version) <> ''),
    model_version text NOT NULL CHECK (btrim(model_version) <> ''),
    prompt_version text NOT NULL CHECK (btrim(prompt_version) <> ''),
    input_hash text NOT NULL CHECK (btrim(input_hash) <> ''),
    fixed_input_json jsonb NOT NULL CHECK (jsonb_typeof(fixed_input_json) = 'object'),
    target_item_ids_json jsonb NOT NULL CHECK (jsonb_typeof(target_item_ids_json) = 'array'),
    model_output_json jsonb CHECK (jsonb_typeof(model_output_json) = 'object'),
    quality_decision_json jsonb CHECK (jsonb_typeof(quality_decision_json) = 'object') CHECK (quality_decision_json IS NULL OR fn_check_quality_decision_json(quality_decision_json) IS TRUE),
    analysis_version bigint CHECK (analysis_version IS NULL OR analysis_version > 0),
    eligibility_summary d_judgment_status,
    task_fit_summary d_fit_summary,
    recommendation_group d_recommendation_group,
    primary_reason text,
    result_summary_json jsonb CHECK (jsonb_typeof(result_summary_json) = 'object') CHECK ((result_summary_json IS NULL OR fn_check_result_summary_json(result_summary_json)) IS TRUE),
    decision_basis_at timestamptz,
    valid_until timestamptz,
    current_validity d_current_validity NOT NULL DEFAULT 'NO_RESULT',
    invalidation_id uuid,
    invalidation_reason d_invalidation_reason,
    invalidated_at timestamptz,
    task_fit_comparable_count integer CHECK (task_fit_comparable_count >= 0),
    task_fit_total_count integer CHECK (task_fit_total_count >= 0),
    started_at timestamptz,
    completed_at timestamptz,
    finalized_at timestamptz,
    error_code text,
    error_message text,
    application_context_json jsonb NOT NULL CHECK (jsonb_typeof(application_context_json) = 'object') CHECK ((fn_check_application_context_json(application_context_json)) IS TRUE),
    CHECK (current_validity <> 'INVALIDATED' OR (invalidation_id IS NOT NULL AND invalidation_reason IS NOT NULL AND invalidated_at IS NOT NULL)),
    CHECK (current_validity = 'INVALIDATED' OR (invalidation_id IS NULL AND invalidation_reason IS NULL AND invalidated_at IS NULL)),
    CHECK (analysis_status = 'SUCCEEDED' OR current_validity = 'NO_RESULT'),
    CHECK (task_fit_comparable_count IS NULL OR task_fit_total_count IS NULL OR task_fit_comparable_count <= task_fit_total_count),
    CHECK (analysis_status <> 'SUCCEEDED' OR (start_quality_transition_id IS NOT NULL AND final_quality_transition_id IS NOT NULL AND quality_decision_json IS NOT NULL AND model_output_json IS NOT NULL AND eligibility_summary IS NOT NULL AND task_fit_summary IS NOT NULL AND recommendation_group IS NOT NULL AND primary_reason IS NOT NULL AND result_summary_json IS NOT NULL AND decision_basis_at IS NOT NULL AND completed_at IS NOT NULL AND finalized_at IS NOT NULL)),
    CHECK (analysis_status = 'SUCCEEDED' OR publication_outcome = 'PENDING'),
    CHECK (publication_outcome <> 'PUBLISHED' OR analysis_version IS NOT NULL),
    CHECK (analysis_version IS NULL OR (analysis_status='SUCCEEDED' AND publication_outcome IN ('PUBLISHED','SUPERSEDED'))),
    -- ERD 2026-10-28: draft NULLs are allowed; every successful combination is closed.
    CONSTRAINT ck_be3_101_success_combination CHECK ((analysis_status <> 'SUCCEEDED' OR (
        (eligibility_summary='PARTICIPATION_RESTRICTED' AND recommendation_group='EXCLUDED_ELIGIBILITY'
         AND task_fit_summary IN ('HIGH','MEDIUM','LOW','UNDETERMINED'))
        OR (eligibility_summary IN ('SATISFIED','ACTION_REQUIRED','COMPANY_INFO_REQUIRED','SOURCE_REVIEW_REQUIRED') AND (
            (task_fit_summary='LOW' AND recommendation_group='EXCLUDED_TASK_FIT')
            OR (task_fit_summary='UNDETERMINED' AND recommendation_group='ENRICHMENT_REQUIRED')
            OR (eligibility_summary='SATISFIED' AND task_fit_summary='HIGH' AND recommendation_group='PRIORITY_REVIEW')
            OR (eligibility_summary='SATISFIED' AND task_fit_summary='MEDIUM' AND recommendation_group='FIT_REVIEW')
            OR (eligibility_summary IN ('ACTION_REQUIRED','COMPANY_INFO_REQUIRED','SOURCE_REVIEW_REQUIRED') AND (
                (task_fit_summary='HIGH' AND recommendation_group='CHECK_BEFORE_REVIEW')
                OR (task_fit_summary='MEDIUM' AND recommendation_group='ENRICHMENT_REQUIRED')))
        ))
    )) IS TRUE),
    CHECK (analysis_status <> 'FAILED' OR error_code IS NOT NULL),
    CHECK (started_at IS NULL OR completed_at IS NULL OR started_at <= completed_at),
    UNIQUE (id, opportunity_revision_id, company_profile_revision_id),
    CHECK (analysis_status <> 'SUCCEEDED' OR fn_check_quality_decision_json(quality_decision_json, require_final => true) IS TRUE)
);

CREATE INDEX ix_coa_profile_rev ON company_opportunity_analyses (company_profile_revision_id, created_at DESC);
CREATE INDEX ix_coa_opp_rev_status ON company_opportunity_analyses (opportunity_revision_id, analysis_status);
CREATE INDEX ix_coa_job ON company_opportunity_analyses (analysis_job_id, request_sequence DESC) WHERE analysis_job_id IS NOT NULL;
CREATE INDEX ix_coa_published_group ON company_opportunity_analyses (recommendation_group, decision_basis_at DESC) WHERE publication_outcome = 'PUBLISHED';
CREATE INDEX ix_company_opportunity_analyses_start_quality_transition ON company_opportunity_analyses (start_quality_transition_id) WHERE start_quality_transition_id IS NOT NULL;
CREATE INDEX ix_company_opportunity_analyses_final_quality_transition ON company_opportunity_analyses (final_quality_transition_id) WHERE final_quality_transition_id IS NOT NULL;
CREATE INDEX ix_coa_scope_current ON company_opportunity_analyses (company_profile_revision_id, opportunity_revision_id, data_basis) WHERE current_validity IN ('CURRENT','REVIEW_REQUIRED');
CREATE INDEX ix_coa_invalidation ON company_opportunity_analyses (invalidation_id) WHERE invalidation_id IS NOT NULL;

CREATE TABLE eligibility_results (
    id uuid NOT NULL PRIMARY KEY,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    analysis_id uuid NOT NULL,
    eligibility_rule_id uuid NOT NULL,
    judgment_status d_judgment_status,
    is_not_applicable boolean NOT NULL,
    reason_text text NOT NULL CHECK (btrim(reason_text) <> ''),
    required_value_json jsonb CHECK (jsonb_typeof(required_value_json) <> 'null'),
    company_value_json jsonb CHECK (jsonb_typeof(company_value_json) <> 'null'),
    basis_date date,
    application_scope d_application_scope NOT NULL,
    policy_version text NOT NULL CHECK (btrim(policy_version) <> ''),
    UNIQUE (analysis_id, eligibility_rule_id),
    CHECK ((is_not_applicable AND judgment_status IS NULL) OR (NOT is_not_applicable AND judgment_status IS NOT NULL))
);

CREATE INDEX ix_eligibility_results_eligibility_rule ON eligibility_results (eligibility_rule_id);

CREATE TABLE requirement_results (
    id uuid NOT NULL PRIMARY KEY,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    analysis_id uuid NOT NULL,
    requirement_id uuid NOT NULL,
    relevance_status d_relevance_status NOT NULL,
    reason_text text NOT NULL CHECK (btrim(reason_text) <> ''),
    missing_information_json jsonb NOT NULL CHECK (jsonb_typeof(missing_information_json) = 'array'),
    input_refs_json jsonb NOT NULL CHECK (jsonb_typeof(input_refs_json) = 'array'),
    policy_version text NOT NULL CHECK (btrim(policy_version) <> ''),
    UNIQUE (analysis_id, requirement_id)
);

CREATE INDEX ix_requirement_results_requirement ON requirement_results (requirement_id);

CREATE TABLE evaluation_preparation_results (
    id uuid NOT NULL PRIMARY KEY,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    analysis_id uuid NOT NULL,
    evaluation_criterion_id uuid NOT NULL,
    preparation_status d_evaluation_preparation_results_preparation_status NOT NULL,
    reason_text text NOT NULL CHECK (btrim(reason_text) <> ''),
    missing_information_json jsonb NOT NULL CHECK (jsonb_typeof(missing_information_json) = 'array'),
    not_evaluated_reason text,
    policy_version text NOT NULL CHECK (btrim(policy_version) <> ''),
    UNIQUE (analysis_id, evaluation_criterion_id),
    CHECK ((preparation_status='NOT_EVALUATED') = (not_evaluated_reason IS NOT NULL)),
    CHECK (not_evaluated_reason IS NULL OR btrim(not_evaluated_reason)<>'')
);

CREATE INDEX ix_evaluation_preparation_results_evaluation_criterion ON evaluation_preparation_results (evaluation_criterion_id);

CREATE TABLE analysis_evidence_links (
    id uuid NOT NULL PRIMARY KEY,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    analysis_id uuid NOT NULL,
    company_profile_revision_evidence_id uuid NOT NULL,
    eligibility_result_id uuid,
    requirement_result_id uuid,
    evaluation_preparation_result_id uuid,
    evidence_role d_analysis_evidence_links_evidence_role NOT NULL,
    reason_text text NOT NULL CHECK (btrim(reason_text) <> ''),
    citation_json jsonb CHECK (jsonb_typeof(citation_json) = 'object'),
    CHECK (num_nonnulls(eligibility_result_id, requirement_result_id, evaluation_preparation_result_id) = 1)
);

CREATE INDEX ix_analysis_evidence_links_analysis ON analysis_evidence_links (analysis_id);
CREATE INDEX ix_analysis_evidence_links_company_profile_revision_evidence ON analysis_evidence_links (company_profile_revision_evidence_id);
CREATE INDEX ix_analysis_evidence_links_eligibility_result ON analysis_evidence_links (eligibility_result_id) WHERE eligibility_result_id IS NOT NULL;
CREATE INDEX ix_analysis_evidence_links_requirement_result ON analysis_evidence_links (requirement_result_id) WHERE requirement_result_id IS NOT NULL;
CREATE INDEX ix_analysis_evidence_links_evaluation_preparation_result ON analysis_evidence_links (evaluation_preparation_result_id) WHERE evaluation_preparation_result_id IS NOT NULL;

CREATE TABLE analysis_jobs (
    id uuid NOT NULL PRIMARY KEY,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id uuid,
    data_basis d_data_basis NOT NULL,
    trigger_type d_reanalysis_trigger NOT NULL,
    change_type d_reanalysis_change_type,
    changed_resource_type text CHECK (changed_resource_type IS NULL OR btrim(changed_resource_type) <> ''),
    changed_resource_id uuid,
    changed_resource_version bigint CHECK (changed_resource_version IS NULL OR changed_resource_version > 0),
    source_profile_version bigint CHECK (source_profile_version IS NULL OR source_profile_version > 0),
    source_notice_version_no bigint CHECK (source_notice_version_no IS NULL OR source_notice_version_no > 0),
    application_context_json jsonb NOT NULL CHECK (jsonb_typeof(application_context_json) = 'object') CHECK ((fn_check_application_context_json(application_context_json)) IS TRUE),
    rules_version text NOT NULL CHECK (btrim(rules_version) <> ''),
    job_status d_job_status NOT NULL DEFAULT 'QUEUED',
    requested_at timestamptz NOT NULL,
    started_at timestamptz,
    completed_at timestamptz,
    attempt_count integer NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    next_retry_at timestamptz,
    affected_notice_count integer NOT NULL DEFAULT 0 CHECK (affected_notice_count >= 0),
    completed_notice_count integer NOT NULL DEFAULT 0 CHECK (completed_notice_count >= 0),
    error_code text,
    error_message text,
    updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    application_context_hash text NOT NULL CHECK (application_context_hash ~ '^[0-9a-f]{64}$'),
    CHECK (trigger_type IN ('ON_DEMAND_REQUESTED','SCHEDULED_DAILY_REFRESH') OR change_type IS NOT NULL),
    CHECK (company_id IS NOT NULL OR trigger_type IN ('NOTICE_VERSION_CREATED','NOTICE_CORRECTED','SCHEDULED_DAILY_REFRESH')),
    CHECK (trigger_type NOT IN ('NOTICE_VERSION_CREATED','NOTICE_CORRECTED') OR source_notice_version_no IS NOT NULL),
    CHECK (completed_notice_count <= affected_notice_count),
    CHECK (job_status NOT IN ('SUCCEEDED','FAILED','CANCELLED') OR completed_at IS NOT NULL),
    CHECK (job_status <> 'FAILED' OR error_code IS NOT NULL),
    CHECK (started_at IS NULL OR completed_at IS NULL OR started_at <= completed_at),
    CHECK (completed_at IS NULL OR requested_at <= completed_at)
);

CREATE UNIQUE INDEX uqx_analysis_jobs_queued ON analysis_jobs (company_id, data_basis, application_context_hash, rules_version) WHERE job_status = 'QUEUED' AND company_id IS NOT NULL;
CREATE INDEX ix_analysis_jobs_queue ON analysis_jobs (job_status, next_retry_at) WHERE job_status IN ('QUEUED','PROCESSING');
CREATE INDEX ix_analysis_jobs_company_scope ON analysis_jobs (company_id, data_basis, requested_at DESC);

CREATE TABLE analysis_filter_results (
    id uuid NOT NULL PRIMARY KEY,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    analysis_id uuid NOT NULL,
    rule_code text NOT NULL CHECK (btrim(rule_code) <> ''),
    application_status d_analysis_filter_results_application_status NOT NULL,
    reason_text text NOT NULL CHECK (btrim(reason_text) <> ''),
    input_refs_json jsonb NOT NULL CHECK (jsonb_typeof(input_refs_json) = 'array'),
    basis_refs_json jsonb NOT NULL CHECK (jsonb_typeof(basis_refs_json) = 'array'),
    policy_version text NOT NULL CHECK (btrim(policy_version) <> ''),
    UNIQUE (analysis_id, rule_code)
);



CREATE TABLE current_recommendations (
    id uuid NOT NULL PRIMARY KEY,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id uuid NOT NULL,
    opportunity_id uuid NOT NULL,
    data_basis d_data_basis NOT NULL,
    analysis_id uuid NOT NULL,
    publication_status d_publication_status NOT NULL,
    published_at timestamptz NOT NULL,
    published_request_sequence bigint NOT NULL CHECK (published_request_sequence > 0),
    published_quality_transition_seq bigint NOT NULL CHECK (published_quality_transition_seq > 0),
    valid_until timestamptz,
    blocked_at timestamptz,
    block_reason text,
    updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (analysis_id),
    CHECK (publication_status = 'VISIBLE' OR (blocked_at IS NOT NULL AND block_reason IS NOT NULL)),
    CHECK (publication_status <> 'VISIBLE' OR blocked_at IS NULL),
    UNIQUE (company_id, opportunity_id, data_basis)
);

CREATE UNIQUE INDEX uqx_cur_rec_shared ON current_recommendations (company_id, opportunity_id) WHERE data_basis = 'COMPANY_SHARED';
CREATE INDEX ix_cur_rec_company_visible ON current_recommendations (company_id, data_basis, valid_until) WHERE publication_status = 'VISIBLE';
CREATE INDEX ix_cur_rec_opportunity ON current_recommendations (opportunity_id, publication_status);

CREATE TABLE recommendation_changes (
    id uuid NOT NULL PRIMARY KEY,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    new_analysis_id uuid NOT NULL,
    previous_analysis_id uuid,
    change_type d_change_type NOT NULL,
    diff_json jsonb CHECK (jsonb_typeof(diff_json) = 'object'),
    change_reason text NOT NULL CHECK (btrim(change_reason) <> ''),
    changed_at timestamptz NOT NULL,
    publication_event_key text NOT NULL CHECK (btrim(publication_event_key) <> ''),
    company_id uuid NOT NULL,
    opportunity_id uuid NOT NULL,
    data_basis d_data_basis NOT NULL,
    UNIQUE (new_analysis_id),
    UNIQUE (publication_event_key),
    CHECK (previous_analysis_id IS NULL OR previous_analysis_id <> new_analysis_id),
    CHECK ((change_type = 'INITIAL') = (previous_analysis_id IS NULL))
);

CREATE UNIQUE INDEX uqx_recommendation_changes_initial ON recommendation_changes (company_id, opportunity_id, data_basis) WHERE previous_analysis_id IS NULL;
CREATE INDEX ix_rec_changes_scope_time ON recommendation_changes (company_id, opportunity_id, changed_at DESC);
CREATE INDEX ix_rec_changes_previous ON recommendation_changes (previous_analysis_id) WHERE previous_analysis_id IS NOT NULL;
CREATE INDEX ix_recommendation_changes_opportunity ON recommendation_changes (opportunity_id);

CREATE TABLE analysis_job_items (
    id uuid NOT NULL PRIMARY KEY,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    analysis_job_id uuid NOT NULL,
    company_id uuid NOT NULL,
    opportunity_id uuid NOT NULL,
    data_basis d_data_basis NOT NULL,
    target_notice_version_no bigint CHECK (target_notice_version_no IS NULL OR target_notice_version_no > 0),
    target_profile_version bigint CHECK (target_profile_version IS NULL OR target_profile_version > 0),
    request_sequence bigint NOT NULL CHECK (request_sequence > 0),
    item_status d_job_status NOT NULL DEFAULT 'QUEUED',
    started_at timestamptz,
    completed_at timestamptz,
    attempt_count integer NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    next_retry_at timestamptz,
    error_code text,
    error_message text,
    updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (analysis_job_id, company_id, opportunity_id),
    UNIQUE (id, analysis_job_id),
    CHECK (item_status NOT IN ('SUCCEEDED','FAILED','CANCELLED') OR completed_at IS NOT NULL),
    CHECK (item_status <> 'FAILED' OR error_code IS NOT NULL),
    CHECK (started_at IS NULL OR completed_at IS NULL OR started_at <= completed_at),
    UNIQUE (company_id, opportunity_id, data_basis, request_sequence)
);

CREATE INDEX ix_aji_queue ON analysis_job_items (item_status, next_retry_at) WHERE item_status IN ('QUEUED','PROCESSING');
CREATE INDEX ix_aji_latest ON analysis_job_items (company_id, opportunity_id, data_basis, request_sequence DESC);
CREATE INDEX ix_aji_opportunity ON analysis_job_items (opportunity_id, created_at DESC);

CREATE TABLE analysis_job_dispatches (
    dispatch_request_id uuid NOT NULL PRIMARY KEY,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    analysis_job_id uuid NOT NULL,
    producer d_outbox_producer NOT NULL,
    disposition d_dispatch_disposition NOT NULL,
    company_id uuid,
    data_basis d_data_basis NOT NULL,
    trigger_type d_reanalysis_trigger NOT NULL,
    change_type d_reanalysis_change_type,
    source_profile_version bigint CHECK (source_profile_version IS NULL OR source_profile_version > 0),
    source_notice_version_no bigint CHECK (source_notice_version_no IS NULL OR source_notice_version_no > 0),
    request_payload_json jsonb NOT NULL CHECK (jsonb_typeof(request_payload_json) = 'object'),
    received_at timestamptz NOT NULL,
    CHECK (disposition <> 'DUPLICATE')
);

CREATE INDEX ix_ajd_job ON analysis_job_dispatches (analysis_job_id, received_at);
CREATE INDEX ix_ajd_company_received ON analysis_job_dispatches (company_id, received_at DESC);

CREATE TABLE analysis_invalidations (
    id uuid NOT NULL PRIMARY KEY,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    reason d_invalidation_reason NOT NULL,
    target_type d_invalidation_target_type NOT NULL,
    target_id uuid NOT NULL,
    company_id uuid,
    data_basis d_data_basis,
    requested_by_module d_outbox_producer NOT NULL,
    invalidated_analysis_count integer NOT NULL DEFAULT 0 CHECK (invalidated_analysis_count >= 0),
    occurred_at timestamptz NOT NULL,
    processed_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK ((reason, target_type) IN (('COMPANY_EVIDENCE_DELETED','COMPANY_DOCUMENT'), ('COMPANY_PROFILE_ITEM_DELETED','COMPANY_PROFILE_ITEM'), ('ADMIN_AUTHORITY_REVOKED','COMPANY_MEMBER'), ('NOTICE_CANCELLED','NOTICE'))),
    CHECK (reason <> 'NOTICE_CANCELLED' OR (company_id IS NULL AND data_basis IS NULL AND target_type = 'NOTICE')),
    CHECK (reason = 'NOTICE_CANCELLED' OR company_id IS NOT NULL)
);

CREATE INDEX ix_ai_target ON analysis_invalidations (target_type, target_id, occurred_at DESC);
CREATE INDEX ix_ai_company ON analysis_invalidations (company_id, occurred_at DESC) WHERE company_id IS NOT NULL;


-- Phase 1 is inactive: remove even ALTER DEFAULT PRIVILEGES grants in the creation transaction.
DO $phase1_acl$
DECLARE object_name text; seq record;
BEGIN
    FOREACH object_name IN ARRAY ARRAY['company_opportunity_analyses','eligibility_results','requirement_results','evaluation_preparation_results','analysis_evidence_links','analysis_filter_results','analysis_jobs','analysis_job_items','analysis_job_dispatches','analysis_invalidations','current_recommendations','recommendation_changes'] LOOP
        EXECUTE format('REVOKE ALL ON TABLE %I.%I FROM PUBLIC', '${flyway:defaultSchema}', object_name);
        IF EXISTS (SELECT FROM pg_roles WHERE rolname='sai42_app') THEN
            EXECUTE format('REVOKE ALL ON TABLE %I.%I FROM sai42_app', '${flyway:defaultSchema}', object_name);
            IF has_table_privilege('sai42_app', format('%I.%I','${flyway:defaultSchema}',object_name), 'SELECT')
               OR has_table_privilege('sai42_app', format('%I.%I','${flyway:defaultSchema}',object_name), 'INSERT')
               OR has_table_privilege('sai42_app', format('%I.%I','${flyway:defaultSchema}',object_name), 'UPDATE')
               OR has_table_privilege('sai42_app', format('%I.%I','${flyway:defaultSchema}',object_name), 'DELETE')
               OR has_table_privilege('sai42_app', format('%I.%I','${flyway:defaultSchema}',object_name), 'TRUNCATE') THEN
                RAISE EXCEPTION 'Inactive BE3 object still accessible through role inheritance: %',object_name USING ERRCODE='42501';
            END IF;
        END IF;
    END LOOP;
    FOR seq IN SELECT DISTINCT n.nspname,c.relname,c.oid FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
        JOIN pg_depend d ON d.objid=c.oid AND d.classid='pg_class'::regclass AND d.refclassid='pg_class'::regclass
        JOIN pg_class t ON t.oid=d.refobjid JOIN pg_namespace tn ON tn.oid=t.relnamespace
        WHERE c.relkind='S' AND d.deptype IN ('a','i') AND tn.nspname='${flyway:defaultSchema}'
          AND t.relname=ANY(ARRAY['company_opportunity_analyses','eligibility_results','requirement_results','evaluation_preparation_results','analysis_evidence_links','analysis_filter_results','analysis_jobs','analysis_job_items','analysis_job_dispatches','analysis_invalidations','current_recommendations','recommendation_changes']) LOOP
        EXECUTE format('REVOKE ALL ON SEQUENCE %I.%I FROM PUBLIC',seq.nspname,seq.relname);
        IF EXISTS (SELECT FROM pg_roles WHERE rolname='sai42_app') THEN
            EXECUTE format('REVOKE ALL ON SEQUENCE %I.%I FROM sai42_app',seq.nspname,seq.relname);
            IF has_sequence_privilege('sai42_app',seq.oid,'SELECT') OR has_sequence_privilege('sai42_app',seq.oid,'USAGE') OR has_sequence_privilege('sai42_app',seq.oid,'UPDATE') THEN
                RAISE EXCEPTION 'Inactive BE3 sequence still writable' USING ERRCODE='42501';
            END IF;
        END IF;
    END LOOP;
END;
$phase1_acl$;

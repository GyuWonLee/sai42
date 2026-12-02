-- Test-only snapshot; not an operational Flyway migration.
-- Minimal PG16 workflow fixture. Does not certify owner migrations, triggers, or runtime grants.
CREATE TABLE companies(id uuid PRIMARY KEY);
CREATE TABLE opportunity(id uuid PRIMARY KEY,record_status text NOT NULL);
CREATE TABLE opportunity_revision(id uuid PRIMARY KEY,opportunity_id uuid,revision_no bigint,parent_opportunity_revision_id uuid,
 revision_status text NOT NULL DEFAULT 'FINALIZED');
CREATE TABLE company_profile_revisions(id uuid PRIMARY KEY,company_id uuid,revision_no bigint,data_basis text);
CREATE TABLE users(id uuid PRIMARY KEY,account_status text);
CREATE TABLE company_members(company_id uuid,user_id uuid,company_role text,ended_at timestamptz);
CREATE TABLE analysis_jobs(id uuid PRIMARY KEY,company_id uuid,data_basis text,trigger_type text,change_type text,
 changed_resource_type text,changed_resource_id uuid,changed_resource_version bigint,source_profile_version bigint,
 source_notice_version_no bigint,application_context_json jsonb,rules_version text,requested_at timestamptz,
 application_context_hash text,job_status text DEFAULT 'QUEUED',started_at timestamptz,completed_at timestamptz);
CREATE UNIQUE INDEX uq_jobs_queue ON analysis_jobs(company_id,data_basis,application_context_hash,rules_version) WHERE job_status='QUEUED';
CREATE TABLE analysis_job_items(id uuid PRIMARY KEY,analysis_job_id uuid,company_id uuid,opportunity_id uuid,
 data_basis text,target_notice_version_no bigint,target_profile_version bigint,request_sequence bigint,
 item_status text DEFAULT 'QUEUED',UNIQUE(analysis_job_id,company_id,opportunity_id),
 UNIQUE(company_id,opportunity_id,data_basis,request_sequence));
CREATE TABLE analysis_job_dispatches(dispatch_request_id uuid PRIMARY KEY,analysis_job_id uuid,producer text,disposition text,
 company_id uuid,data_basis text,trigger_type text,change_type text,source_profile_version bigint,source_notice_version_no bigint,
 request_payload_json jsonb,received_at timestamptz);
CREATE TABLE company_opportunity_analyses(id uuid PRIMARY KEY,publication_outcome text,current_validity text);
CREATE TABLE current_recommendations(id uuid PRIMARY KEY,company_id uuid,opportunity_id uuid,data_basis text,analysis_id uuid);

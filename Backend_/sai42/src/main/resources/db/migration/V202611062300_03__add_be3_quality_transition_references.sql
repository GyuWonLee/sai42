-- 101 quality transitions refer to installed 015. This migration has no dependency on 011.
ALTER TABLE "${flyway:defaultSchema}".company_opportunity_analyses
    ADD CONSTRAINT fk_be3_101_start_quality_transition
        FOREIGN KEY (start_quality_transition_id) REFERENCES "${flyway:defaultSchema}".processing_run(id) ON DELETE RESTRICT,
    ADD CONSTRAINT fk_be3_101_final_quality_transition
        FOREIGN KEY (final_quality_transition_id) REFERENCES "${flyway:defaultSchema}".processing_run(id) ON DELETE RESTRICT;

CREATE VIEW "${flyway:defaultSchema}".v_analysis_identity WITH (security_invoker = true) AS
SELECT a.data_basis, a.id AS analysis_id, a.analysis_status, a.publication_outcome,
       pr.company_id, r.opportunity_id, a.opportunity_revision_id, a.company_profile_revision_id,
       a.request_sequence, fq.transition_seq AS final_quality_transition_seq
FROM "${flyway:defaultSchema}".company_opportunity_analyses a
JOIN "${flyway:defaultSchema}".company_profile_revisions pr ON pr.id = a.company_profile_revision_id
JOIN "${flyway:defaultSchema}".opportunity_revision r ON r.id = a.opportunity_revision_id
LEFT JOIN "${flyway:defaultSchema}".processing_run fq ON fq.id = a.final_quality_transition_id;

REVOKE ALL ON "${flyway:defaultSchema}".v_analysis_identity FROM PUBLIC;
DO $$
BEGIN
    IF EXISTS (SELECT FROM pg_roles WHERE rolname = 'sai42_app') THEN
        REVOKE ALL ON "${flyway:defaultSchema}".v_analysis_identity FROM sai42_app;
        IF has_table_privilege('sai42_app', '"${flyway:defaultSchema}".v_analysis_identity', 'SELECT') THEN
            RAISE EXCEPTION 'BE3 inactive analysis identity view is readable through inherited grants';
        END IF;
    END IF;
END $$;

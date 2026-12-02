-- BE3 phase 1 / C02, PostgreSQL 16. Definitions only; application writes and workflows remain disabled.
-- Phase-2 FKs, integrity triggers, publication/block workflows and activation grants are deliberately absent.


ALTER TABLE company_opportunity_analyses
    ADD CONSTRAINT fk_be3_101_opportunity_revision
    FOREIGN KEY (opportunity_revision_id) REFERENCES opportunity_revision (id)
    ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_opportunity_analyses
    ADD CONSTRAINT fk_be3_101_company_profile_revision
    FOREIGN KEY (company_profile_revision_id) REFERENCES company_profile_revisions (id)
    ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE eligibility_results
    ADD CONSTRAINT fk_be3_102_eligibility_rule
    FOREIGN KEY (eligibility_rule_id) REFERENCES eligibility_rule (id)
    ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE evaluation_preparation_results
    ADD CONSTRAINT fk_be3_104_evaluation_criterion
    FOREIGN KEY (evaluation_criterion_id) REFERENCES evaluation_criterion (id)
    ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE analysis_evidence_links
    ADD CONSTRAINT fk_be3_105_company_profile_revision_evidence
    FOREIGN KEY (company_profile_revision_evidence_id) REFERENCES company_profile_revision_evidence (id)
    ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE analysis_jobs
    ADD CONSTRAINT fk_be3_111_company
    FOREIGN KEY (company_id) REFERENCES companies (id)
    ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE current_recommendations
    ADD CONSTRAINT fk_be3_113_company
    FOREIGN KEY (company_id) REFERENCES companies (id)
    ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE current_recommendations
    ADD CONSTRAINT fk_be3_113_opportunity
    FOREIGN KEY (opportunity_id) REFERENCES opportunity (id)
    ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE recommendation_changes
    ADD CONSTRAINT fk_be3_114_company
    FOREIGN KEY (company_id) REFERENCES companies (id)
    ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE recommendation_changes
    ADD CONSTRAINT fk_be3_114_opportunity
    FOREIGN KEY (opportunity_id) REFERENCES opportunity (id)
    ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE analysis_job_items
    ADD CONSTRAINT fk_be3_135_company
    FOREIGN KEY (company_id) REFERENCES companies (id)
    ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE analysis_job_items
    ADD CONSTRAINT fk_be3_135_opportunity
    FOREIGN KEY (opportunity_id) REFERENCES opportunity (id)
    ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE analysis_job_dispatches
    ADD CONSTRAINT fk_be3_136_company
    FOREIGN KEY (company_id) REFERENCES companies (id)
    ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE analysis_invalidations
    ADD CONSTRAINT fk_be3_137_company
    FOREIGN KEY (company_id) REFERENCES companies (id)
    ON DELETE RESTRICT ON UPDATE RESTRICT;

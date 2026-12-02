-- BE3 phase 1 / C02, PostgreSQL 16. Definitions only; application writes and workflows remain disabled.
-- Phase-2 FKs, integrity triggers, publication/block workflows and activation grants are deliberately absent.


ALTER TABLE company_opportunity_analyses
    ADD CONSTRAINT fk_be3_101_analysis_job
    FOREIGN KEY (analysis_job_id) REFERENCES analysis_jobs (id)
    ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_opportunity_analyses
    ADD CONSTRAINT fk_be3_101_analysis_job_item
    FOREIGN KEY (analysis_job_item_id) REFERENCES analysis_job_items (id)
    ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_opportunity_analyses
    ADD CONSTRAINT fk_be3_101_invalidation
    FOREIGN KEY (invalidation_id) REFERENCES analysis_invalidations (id)
    ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE eligibility_results
    ADD CONSTRAINT fk_be3_102_analysis
    FOREIGN KEY (analysis_id) REFERENCES company_opportunity_analyses (id)
    ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE requirement_results
    ADD CONSTRAINT fk_be3_103_analysis
    FOREIGN KEY (analysis_id) REFERENCES company_opportunity_analyses (id)
    ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE evaluation_preparation_results
    ADD CONSTRAINT fk_be3_104_analysis
    FOREIGN KEY (analysis_id) REFERENCES company_opportunity_analyses (id)
    ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE analysis_evidence_links
    ADD CONSTRAINT fk_be3_105_analysis
    FOREIGN KEY (analysis_id) REFERENCES company_opportunity_analyses (id)
    ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE analysis_evidence_links
    ADD CONSTRAINT fk_be3_105_eligibility_result
    FOREIGN KEY (eligibility_result_id) REFERENCES eligibility_results (id)
    ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE analysis_evidence_links
    ADD CONSTRAINT fk_be3_105_requirement_result
    FOREIGN KEY (requirement_result_id) REFERENCES requirement_results (id)
    ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE analysis_evidence_links
    ADD CONSTRAINT fk_be3_105_evaluation_preparation_result
    FOREIGN KEY (evaluation_preparation_result_id) REFERENCES evaluation_preparation_results (id)
    ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE analysis_filter_results
    ADD CONSTRAINT fk_be3_112_analysis
    FOREIGN KEY (analysis_id) REFERENCES company_opportunity_analyses (id)
    ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE current_recommendations
    ADD CONSTRAINT fk_be3_113_analysis
    FOREIGN KEY (analysis_id) REFERENCES company_opportunity_analyses (id)
    ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE recommendation_changes
    ADD CONSTRAINT fk_be3_114_new_analysis
    FOREIGN KEY (new_analysis_id) REFERENCES company_opportunity_analyses (id)
    ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE recommendation_changes
    ADD CONSTRAINT fk_be3_114_previous_analysis
    FOREIGN KEY (previous_analysis_id) REFERENCES company_opportunity_analyses (id)
    ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE analysis_job_items
    ADD CONSTRAINT fk_be3_135_analysis_job
    FOREIGN KEY (analysis_job_id) REFERENCES analysis_jobs (id)
    ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE analysis_job_dispatches
    ADD CONSTRAINT fk_be3_136_analysis_job
    FOREIGN KEY (analysis_job_id) REFERENCES analysis_jobs (id)
    ON DELETE RESTRICT ON UPDATE RESTRICT;

ALTER TABLE company_opportunity_analyses
    ADD CONSTRAINT fk_be3_101_item_job
    FOREIGN KEY (analysis_job_item_id, analysis_job_id)
    REFERENCES analysis_job_items (id, analysis_job_id)
    ON DELETE RESTRICT ON UPDATE RESTRICT;

-- BE3 phase 2-1 / DB-07 (2026-11-07): install the integrity triggers defined in phase 1 (V202611052108_03).
-- Depends on 010 eligibility_rule, 011 requirement (BE2 M1, V202611070100_02), 012 evaluation_criterion, 015 processing_run
-- and v_analysis_identity (V202611062300_03). No application grants here; activation stays with sp_configure_be3_runtime_role.
-- Already installed elsewhere and therefore not repeated: tg_policy_immutable (133), tg_be3_invalidation_guard (137),
-- tg_be3_guard_abandoned_profile (101).

-- B7 (DB-03 2부 2판, BE2 !199 review): R·S0 and their 010/011/012 rows live on the parent ANNOUNCEMENT 003, while an
-- application-unit analysis is fixed to the child 003. A result item is accepted when it belongs to the analysis
-- revision itself or to that revision's direct parent; any other revision is still rejected.
CREATE OR REPLACE FUNCTION "${flyway:defaultSchema}".fn_be3_result_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE parent "${flyway:defaultSchema}".company_opportunity_analyses%ROWTYPE; old_status text; related_revision uuid;
        related_analysis uuid; related_profile uuid; parent_revision uuid;
BEGIN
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
    IF TG_TABLE_NAME IN ('eligibility_results','requirement_results','evaluation_preparation_results') THEN
        SELECT parent_opportunity_revision_id INTO parent_revision FROM "${flyway:defaultSchema}".opportunity_revision
        WHERE id=parent.opportunity_revision_id;
        IF related_revision IS NULL OR (related_revision<>parent.opportunity_revision_id
            AND related_revision IS DISTINCT FROM parent_revision) THEN
            RAISE EXCEPTION 'Result item belongs to another notice revision' USING ERRCODE='23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;
REVOKE ALL ON FUNCTION "${flyway:defaultSchema}".fn_be3_result_guard() FROM PUBLIC;
DO $$
BEGIN
    IF EXISTS (SELECT FROM pg_roles WHERE rolname='sai42_app') THEN
        REVOKE ALL ON FUNCTION "${flyway:defaultSchema}".fn_be3_result_guard() FROM sai42_app;
    END IF;
END $$;

CREATE TRIGGER tg_analysis_version_guard BEFORE INSERT OR UPDATE
ON "${flyway:defaultSchema}".company_opportunity_analyses FOR EACH ROW EXECUTE FUNCTION "${flyway:defaultSchema}".fn_be3_analysis_version_guard();
CREATE TRIGGER tg_be3_analysis_guard BEFORE INSERT OR UPDATE OR DELETE
ON "${flyway:defaultSchema}".company_opportunity_analyses FOR EACH ROW EXECUTE FUNCTION "${flyway:defaultSchema}".fn_be3_analysis_guard();

DO $$
DECLARE name text;
BEGIN
    FOREACH name IN ARRAY ARRAY['eligibility_results','requirement_results','evaluation_preparation_results',
                                'analysis_evidence_links','analysis_filter_results'] LOOP
        EXECUTE format('CREATE TRIGGER tg_be3_result_guard BEFORE INSERT OR UPDATE OR DELETE ON %I.%I FOR EACH ROW EXECUTE FUNCTION %I.fn_be3_result_guard()',
            '${flyway:defaultSchema}',name,'${flyway:defaultSchema}');
    END LOOP;
    FOREACH name IN ARRAY ARRAY['analysis_job_dispatches','analysis_invalidations','recommendation_changes'] LOOP
        EXECUTE format('CREATE TRIGGER tg_be3_append_only BEFORE UPDATE OR DELETE ON %I.%I FOR EACH ROW EXECUTE FUNCTION %I.fn_be3_append_only()',
            '${flyway:defaultSchema}',name,'${flyway:defaultSchema}');
    END LOOP;
    FOREACH name IN ARRAY ARRAY['analysis_jobs','analysis_job_items','current_recommendations'] LOOP
        EXECUTE format('CREATE TRIGGER zz_be3_touch BEFORE UPDATE ON %I.%I FOR EACH ROW EXECUTE FUNCTION %I.fn_be3_touch_updated_at()',
            '${flyway:defaultSchema}',name,'${flyway:defaultSchema}');
    END LOOP;
END;
$$;

CREATE TRIGGER tg_be3_job_guard BEFORE INSERT OR UPDATE ON "${flyway:defaultSchema}".analysis_jobs
FOR EACH ROW EXECUTE FUNCTION "${flyway:defaultSchema}".fn_be3_job_guard();
CREATE TRIGGER tg_be3_item_guard BEFORE INSERT OR UPDATE OR DELETE ON "${flyway:defaultSchema}".analysis_job_items
FOR EACH ROW EXECUTE FUNCTION "${flyway:defaultSchema}".fn_be3_item_guard();
CREATE TRIGGER tg_be3_job_counts AFTER INSERT OR UPDATE OF item_status ON "${flyway:defaultSchema}".analysis_job_items
FOR EACH ROW EXECUTE FUNCTION "${flyway:defaultSchema}".fn_be3_refresh_job_counts();
CREATE TRIGGER tg_be3_dispatch_scope BEFORE INSERT ON "${flyway:defaultSchema}".analysis_job_dispatches
FOR EACH ROW EXECUTE FUNCTION "${flyway:defaultSchema}".fn_be3_dispatch_guard();
CREATE TRIGGER tg_be3_pointer_guard BEFORE INSERT OR UPDATE OR DELETE ON "${flyway:defaultSchema}".current_recommendations
FOR EACH ROW EXECUTE FUNCTION "${flyway:defaultSchema}".fn_be3_pointer_guard();
CREATE TRIGGER tg_be3_change_scope BEFORE INSERT ON "${flyway:defaultSchema}".recommendation_changes
FOR EACH ROW EXECUTE FUNCTION "${flyway:defaultSchema}".fn_be3_change_scope_guard();
CREATE CONSTRAINT TRIGGER tg_be3_pointer_change_logged AFTER INSERT OR UPDATE ON "${flyway:defaultSchema}".current_recommendations
DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION "${flyway:defaultSchema}".fn_be3_pointer_change_logged();

CREATE TRIGGER tg_be3_analysis_json_refs BEFORE INSERT OR UPDATE ON "${flyway:defaultSchema}".company_opportunity_analyses
FOR EACH ROW EXECUTE FUNCTION "${flyway:defaultSchema}".fn_be3_json_refs_guard('fixed_input_json','model_output_json','result_summary_json','application_context_json');
CREATE TRIGGER tg_be3_evidence_json_refs BEFORE INSERT OR UPDATE ON "${flyway:defaultSchema}".analysis_evidence_links
FOR EACH ROW EXECUTE FUNCTION "${flyway:defaultSchema}".fn_be3_json_refs_guard('citation_json');
CREATE TRIGGER tg_be3_requirement_json_refs BEFORE INSERT OR UPDATE ON "${flyway:defaultSchema}".requirement_results
FOR EACH ROW EXECUTE FUNCTION "${flyway:defaultSchema}".fn_be3_json_refs_guard('input_refs_json');
CREATE TRIGGER tg_be3_filter_json_refs BEFORE INSERT OR UPDATE ON "${flyway:defaultSchema}".analysis_filter_results
FOR EACH ROW EXECUTE FUNCTION "${flyway:defaultSchema}".fn_be3_json_refs_guard('input_refs_json','basis_refs_json');

-- Installation proof: every phase-1 guard function is now attached to at least one trigger.
DO $$
DECLARE missing text[];
BEGIN
    SELECT array_agg(f) INTO missing FROM unnest(ARRAY['fn_be3_analysis_version_guard','fn_be3_analysis_guard','fn_be3_result_guard',
        'fn_be3_append_only','fn_be3_touch_updated_at','fn_be3_job_guard','fn_be3_item_guard','fn_be3_refresh_job_counts',
        'fn_be3_dispatch_guard','fn_be3_invalidation_guard','fn_be3_pointer_guard','fn_be3_change_scope_guard',
        'fn_be3_pointer_change_logged','fn_be3_json_refs_guard']) f
    WHERE NOT EXISTS (SELECT 1 FROM pg_trigger t JOIN pg_proc p ON p.oid=t.tgfoid
                      WHERE NOT t.tgisinternal AND p.pronamespace='${flyway:defaultSchema}'::regnamespace AND p.proname=f);
    IF missing IS NOT NULL THEN
        RAISE EXCEPTION 'BE3 guard functions without triggers: %',missing;
    END IF;
END $$;

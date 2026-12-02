-- Test-only draft. The persistent schema, locks, grants and workflow entry points are unchanged.
CREATE FUNCTION pg_temp.require_manifest_binding(
    binding_mode text, analysis_root text, linked_root text, root_text text, row_stage text,
    row_checksum text, row_text text, row_manifest jsonb
) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF row_checksum IS NULL OR row_text IS NULL OR jsonb_typeof(row_manifest) IS DISTINCT FROM 'object'
        OR row_text::jsonb IS DISTINCT FROM row_manifest
        OR fn_be3_llm_sha(convert_to(row_text, 'UTF8')) IS DISTINCT FROM row_checksum THEN
        RAISE EXCEPTION 'ROW_MANIFEST_MISMATCH' USING ERRCODE = '23514';
    END IF;
    -- Legacy rows have no explicit root link. Their existing digest must still match 101.
    IF binding_mode = 'LEGACY' THEN
        IF linked_root IS NOT NULL OR row_checksum IS DISTINCT FROM analysis_root THEN
            RAISE EXCEPTION 'LEGACY_MANIFEST_MISMATCH' USING ERRCODE = '23514';
        END IF;
        RETURN;
    END IF;
    IF binding_mode IS DISTINCT FROM 'SPLIT' OR linked_root IS NULL
        OR linked_root IS DISTINCT FROM analysis_root OR root_text IS NULL
        OR fn_be3_llm_sha(convert_to(root_text, 'UTF8')) IS DISTINCT FROM linked_root THEN
        RAISE EXCEPTION 'EXECUTION_MANIFEST_MISMATCH' USING ERRCODE = '23514';
    END IF;
    IF row_stage = 'EXTRACTION' THEN
        IF row_checksum IS DISTINCT FROM linked_root THEN
            RAISE EXCEPTION 'EXTRACTION_MANIFEST_MISMATCH' USING ERRCODE = '23514';
        END IF;
    ELSIF row_stage IN ('CLASSIFICATION', 'PLAN', 'SCORING') THEN
        IF jsonb_typeof(root_text::jsonb->'assessment') IS DISTINCT FROM 'object'
            OR (row_manifest - 'upstreamChecksum') IS DISTINCT FROM ((root_text::jsonb->'assessment') - 'upstreamChecksum')
            OR COALESCE(row_manifest->>'upstreamChecksum', '') !~ '^[0-9a-f]{64}$' THEN
            RAISE EXCEPTION 'DOWNSTREAM_MANIFEST_MISMATCH' USING ERRCODE = '23514';
        END IF;
    ELSE
        RAISE EXCEPTION 'UNSUPPORTED_MANIFEST_STAGE' USING ERRCODE = '23514';
    END IF;
END $$;

CREATE FUNCTION pg_temp.require_downstream_link(
    plan_root text, plan_checksum text, call_root text, call_checksum text, result_checksum text
) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF plan_root IS NULL OR plan_checksum IS NULL OR plan_root IS DISTINCT FROM call_root
        OR plan_checksum IS DISTINCT FROM call_checksum OR plan_checksum IS DISTINCT FROM result_checksum THEN
        RAISE EXCEPTION 'DOWNSTREAM_LINK_MISMATCH' USING ERRCODE = '23514';
    END IF;
END $$;

-- Prototype the plan-register/read link under the existing owner entry point's locks.
CREATE FUNCTION pg_temp.require_plan_reuse(
    analysis_id uuid, input_hash text, analysis_root text, plan_root text, classification_root text,
    plan_row analysis_llm_ledger, classification_row analysis_llm_ledger
) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF plan_row.kind IS DISTINCT FROM 'PLAN'
        OR classification_row.kind IS DISTINCT FROM 'CALL'
        OR classification_row.stage IS DISTINCT FROM 'CLASSIFICATION'
        OR plan_row.analysis_id IS DISTINCT FROM analysis_id OR classification_row.analysis_id IS DISTINCT FROM analysis_id
        OR plan_row.input_hash IS DISTINCT FROM input_hash OR classification_row.input_hash IS DISTINCT FROM input_hash
        OR classification_row.request_id::text IS DISTINCT FROM plan_row.plan_json->>'classificationRequestId'
        OR classification_row.validation_status IS DISTINCT FROM 'VALIDATED'
        OR classification_row.access_blocked_at IS NOT NULL OR classification_row.purged_at IS NOT NULL
        OR fn_be3_llm_sources_usable(analysis_id, classification_row.source_refs_json) IS DISTINCT FROM true THEN
        RAISE EXCEPTION 'CLASSIFICATION_PLAN_LINK_MISMATCH' USING ERRCODE = '23514';
    END IF;
    PERFORM pg_temp.require_downstream_link(analysis_root, plan_row.manifest_checksum,
        plan_root, classification_row.manifest_checksum, plan_row.plan_json->>'manifestChecksum');
    PERFORM pg_temp.require_downstream_link(analysis_root, plan_row.manifest_checksum,
        classification_root, classification_row.manifest_checksum, plan_row.plan_json->>'manifestChecksum');
END $$;

-- Prototype the scoring-register/finalize link. Root links come from persisted, already validated rows.
CREATE FUNCTION pg_temp.require_adopted_scoring(
    analysis_id uuid, input_hash text, analysis_root text, plan_root text, scoring_root text,
    plan_row analysis_llm_ledger, scoring_row analysis_llm_ledger, output jsonb
) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF plan_row.kind IS DISTINCT FROM 'PLAN' OR scoring_row.kind IS DISTINCT FROM 'CALL'
        OR scoring_row.stage IS DISTINCT FROM 'SCORING'
        OR plan_row.analysis_id IS DISTINCT FROM analysis_id OR scoring_row.analysis_id IS DISTINCT FROM analysis_id
        OR plan_row.input_hash IS DISTINCT FROM input_hash OR scoring_row.input_hash IS DISTINCT FROM input_hash
        OR scoring_row.plan_row_id IS DISTINCT FROM plan_row.id
        OR scoring_row.validation_status IS DISTINCT FROM 'VALIDATED'
        OR scoring_row.access_blocked_at IS NOT NULL OR scoring_row.purged_at IS NOT NULL
        OR fn_be3_llm_sources_usable(analysis_id, scoring_row.source_refs_json) IS DISTINCT FROM true
        OR fn_check_model_output_json(output) IS DISTINCT FROM true
        OR output->>'planRowId' IS DISTINCT FROM plan_row.id::text
        OR output->>'planId' IS DISTINCT FROM plan_row.plan_id::text
        OR output->>'planHash' IS DISTINCT FROM plan_row.plan_hash
        OR output->>'scoringCallId' IS DISTINCT FROM scoring_row.id::text
        OR (scoring_row.validated_result_json - ARRAY['scoringRequestId','planHash']) IS DISTINCT FROM
           (output - ARRAY['schema_version','result_kind','planRowId','planId','planHash','manifestChecksum','scoringCallId']) THEN
        RAISE EXCEPTION 'ADOPTED_SCORING_LINK_MISMATCH' USING ERRCODE = '23514';
    END IF;
    PERFORM pg_temp.require_downstream_link(analysis_root, plan_row.manifest_checksum,
        plan_root, scoring_row.manifest_checksum, output->>'manifestChecksum');
    PERFORM pg_temp.require_downstream_link(analysis_root, plan_row.manifest_checksum,
        scoring_root, scoring_row.manifest_checksum, output->>'manifestChecksum');
END $$;

DO $split$
DECLARE
    root_text text := '{"assessment":{"model":"fixture","upstreamChecksum":null},"extraction":{"model":"fixture"}}';
    root_checksum text := fn_be3_llm_sha(convert_to(root_text, 'UTF8'));
    downstream_text text := '{"model":"fixture","upstreamChecksum":"' || repeat('a',64) || '"}';
    downstream_checksum text := fn_be3_llm_sha(convert_to(downstream_text, 'UTF8'));
    changed_text text := replace(downstream_text, '"fixture"', '"changed"');
    changed_checksum text := fn_be3_llm_sha(convert_to(changed_text, 'UTF8'));
BEGIN
    PERFORM pg_temp.require_manifest_binding('SPLIT', root_checksum, root_checksum, root_text, 'EXTRACTION', root_checksum, root_text, root_text::jsonb);
    PERFORM pg_temp.require_manifest_binding('SPLIT', root_checksum, root_checksum, root_text, 'CLASSIFICATION',
        downstream_checksum, downstream_text, downstream_text::jsonb);
    PERFORM pg_temp.require_manifest_binding('SPLIT', root_checksum, root_checksum, root_text, 'PLAN',
        downstream_checksum, downstream_text, downstream_text::jsonb);
    PERFORM pg_temp.require_manifest_binding('SPLIT', root_checksum, root_checksum, root_text, 'SCORING',
        downstream_checksum, downstream_text, downstream_text::jsonb);
    PERFORM pg_temp.require_downstream_link(root_checksum, downstream_checksum, root_checksum, downstream_checksum, downstream_checksum);
    BEGIN
        PERFORM pg_temp.require_manifest_binding('SPLIT', root_checksum, repeat('b',64), root_text, 'SCORING',
            downstream_checksum, downstream_text, downstream_text::jsonb);
        RAISE EXCEPTION 'Expected another root to be rejected';
    EXCEPTION WHEN check_violation THEN
        IF SQLERRM <> 'EXECUTION_MANIFEST_MISMATCH' THEN RAISE; END IF;
    END;
    BEGIN
        PERFORM pg_temp.require_manifest_binding('SPLIT', root_checksum, root_checksum, root_text, 'PLAN',
            changed_checksum, changed_text, changed_text::jsonb);
        RAISE EXCEPTION 'Expected a changed provider configuration to be rejected';
    EXCEPTION WHEN check_violation THEN
        IF SQLERRM <> 'DOWNSTREAM_MANIFEST_MISMATCH' THEN RAISE; END IF;
    END;
    BEGIN
        PERFORM pg_temp.require_manifest_binding('SPLIT', root_checksum, root_checksum, root_text, 'PLAN',
            downstream_checksum, downstream_text || ' ', downstream_text::jsonb);
        RAISE EXCEPTION 'Expected changed canonical bytes to be rejected';
    EXCEPTION WHEN check_violation THEN
        IF SQLERRM <> 'ROW_MANIFEST_MISMATCH' THEN RAISE; END IF;
    END;
    BEGIN
        PERFORM pg_temp.require_manifest_binding('SPLIT', root_checksum, NULL, root_text, 'EXTRACTION',
            root_checksum, root_text, root_text::jsonb);
        RAISE EXCEPTION 'Expected a missing root link to be rejected for a split row';
    EXCEPTION WHEN check_violation THEN
        IF SQLERRM <> 'EXECUTION_MANIFEST_MISMATCH' THEN RAISE; END IF;
    END;
    BEGIN
        PERFORM pg_temp.require_downstream_link(root_checksum, downstream_checksum, root_checksum, downstream_checksum, root_checksum);
        RAISE EXCEPTION 'Expected a result with the root instead of plan checksum to be rejected';
    EXCEPTION WHEN check_violation THEN
        IF SQLERRM <> 'DOWNSTREAM_LINK_MISMATCH' THEN RAISE; END IF;
    END;
END $split$;

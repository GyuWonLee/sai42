-- BE3 2.8 / C02 (BE2 11-07 합의): 113 block_reason에는 코드만 남긴다. 운영자 메모는 BE2가 015 reason_text에 보존한다.
-- 허용 코드: NOTICE_REVIEW_REJECTED, NOTICE_REVIEW_REVOKED, QUALITY_DOWNGRADE. 그 밖의 형식이 맞는 코드는 QUALITY_DOWNGRADE로 남긴다.
-- 전환 기간 호환: BE2가 코드만 보내도록 바꾸기 전의 "코드: 메모" 형식은 앞의 코드만 쓴다(메모는 113에 저장하지 않는다).
-- 형식이 맞지 않는 사유(빈 값, 소문자·공백·한글 등)는 22023으로 거절한다. 시그니처·소유·권한은 그대로이며 함수 본문만 바꾼다.

CREATE FUNCTION fn_be3_block_reason_code(p_reason text) RETURNS text
LANGUAGE plpgsql IMMUTABLE SET search_path=pg_catalog,pg_temp AS $$
DECLARE code text;
BEGIN
    code := btrim(split_part(coalesce(p_reason, ''), ':', 1));
    IF code !~ '^[A-Z][A-Z0-9_]{0,63}$' THEN
        RAISE EXCEPTION 'Block reason must be an upper-case code' USING ERRCODE='22023';
    END IF;
    RETURN CASE WHEN code IN ('NOTICE_REVIEW_REJECTED','NOTICE_REVIEW_REVOKED','QUALITY_DOWNGRADE') THEN code
                ELSE 'QUALITY_DOWNGRADE' END;
END;
$$;
REVOKE ALL ON FUNCTION fn_be3_block_reason_code(text) FROM PUBLIC;
DO $$
BEGIN
    IF EXISTS (SELECT FROM pg_roles WHERE rolname='sai42_app') THEN
        REVOKE ALL ON FUNCTION fn_be3_block_reason_code(text) FROM sai42_app;
    END IF;
END $$;

CREATE OR REPLACE FUNCTION sp_block_recommendations(p_opportunity_revision_id uuid, p_quality_transition_seq bigint, p_reason text)
RETURNS integer LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE rev "${flyway:defaultSchema}".opportunity_revision%ROWTYPE; policy record; target record;
        revisions uuid[]; affected integer; reason_code text;
BEGIN
    reason_code := "${flyway:defaultSchema}".fn_be3_block_reason_code(p_reason);
    IF p_opportunity_revision_id IS NULL OR p_quality_transition_seq IS NULL OR p_quality_transition_seq<=0 THEN
        RAISE EXCEPTION 'Revision id and positive transition seq required' USING ERRCODE='22023';
    END IF;
    SELECT * INTO rev FROM "${flyway:defaultSchema}".opportunity_revision WHERE id=p_opportunity_revision_id;
    IF NOT FOUND THEN RAISE EXCEPTION 'Unknown notice revision' USING ERRCODE='23514'; END IF;
    revisions:=ARRAY[p_opportunity_revision_id]||COALESCE((SELECT array_agg(c.id ORDER BY c.id)
        FROM "${flyway:defaultSchema}".opportunity_revision c WHERE c.parent_opportunity_revision_id=p_opportunity_revision_id),'{}'::uuid[]);
    PERFORM "${flyway:defaultSchema}".fn_be3_lock_revision_chain(revisions,true);
    -- Re-read under the lock: the caller recorded the transition in this transaction, so it must be the current one.
    SELECT * INTO rev FROM "${flyway:defaultSchema}".opportunity_revision WHERE id=p_opportunity_revision_id;
    IF rev.current_transition_seq<>p_quality_transition_seq THEN
        RAISE EXCEPTION 'Stale block request: current transition seq is %, got %',rev.current_transition_seq,p_quality_transition_seq
            USING ERRCODE='55000';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".processing_run t
                   WHERE t.opportunity_revision_id=p_opportunity_revision_id AND t.event_type='QUALITY_TRANSITION'
                     AND t.transition_seq=p_quality_transition_seq) THEN
        RAISE EXCEPTION 'No quality transition recorded for seq %',p_quality_transition_seq USING ERRCODE='23514';
    END IF;
    SELECT * INTO policy FROM "${flyway:defaultSchema}".fn_quality_policy(rev.overall_status::text,rev.quality_state_json);
    IF policy.allowed_for_publication THEN
        RAISE EXCEPTION 'Current quality still allows publication; not a downgrade' USING ERRCODE='23514';
    END IF;
    PERFORM c.id FROM "${flyway:defaultSchema}".companies c WHERE c.id IN (
        SELECT cr.company_id FROM "${flyway:defaultSchema}".current_recommendations cr
        JOIN "${flyway:defaultSchema}".company_opportunity_analyses a ON a.id=cr.analysis_id
        WHERE a.opportunity_revision_id=ANY(revisions)) ORDER BY c.id FOR UPDATE;
    FOR target IN SELECT cr.company_id,cr.opportunity_id,cr.data_basis FROM "${flyway:defaultSchema}".current_recommendations cr
        JOIN "${flyway:defaultSchema}".company_opportunity_analyses a ON a.id=cr.analysis_id WHERE a.opportunity_revision_id=ANY(revisions)
        ORDER BY cr.company_id,cr.opportunity_id,cr.data_basis LOOP
        PERFORM "${flyway:defaultSchema}".fn_lock_company_opportunity_basis(target.company_id,target.opportunity_id,target.data_basis::text);
    END LOOP;
    UPDATE "${flyway:defaultSchema}".current_recommendations cr
       SET publication_status='BLOCKED',blocked_at=statement_timestamp(),block_reason=reason_code
      FROM "${flyway:defaultSchema}".company_opportunity_analyses a
     WHERE a.id=cr.analysis_id AND a.opportunity_revision_id=ANY(revisions) AND cr.publication_status<>'BLOCKED';
    GET DIAGNOSTICS affected=ROW_COUNT;
    RETURN affected;
END;
$$;
REVOKE ALL ON FUNCTION sp_block_recommendations(uuid,bigint,text) FROM PUBLIC;

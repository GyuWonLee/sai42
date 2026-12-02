-- Test-only dependency snapshot.
CREATE FUNCTION fn_be3_lock_revision_chain(revisions uuid[], exclusive_lock boolean DEFAULT false)
RETURNS void LANGUAGE plpgsql VOLATILE
SET search_path=pg_catalog,public,pg_temp AS $$
DECLARE ids uuid[];
BEGIN
    WITH RECURSIVE chain AS (
        SELECT id,parent_opportunity_revision_id FROM public.opportunity_revision WHERE id=ANY(revisions)
        UNION
        SELECT p.id,p.parent_opportunity_revision_id FROM public.opportunity_revision p
        JOIN chain c ON c.parent_opportunity_revision_id=p.id
    ) SELECT array_agg(id) INTO ids FROM chain;
    IF exclusive_lock THEN
        PERFORM o.id FROM public.opportunity o WHERE o.id IN (
            SELECT opportunity_id FROM public.opportunity_revision WHERE id=ANY(ids)) ORDER BY o.id FOR UPDATE;
        PERFORM r.id FROM public.opportunity_revision r WHERE r.id=ANY(ids)
            ORDER BY r.opportunity_id,r.revision_no FOR UPDATE;
    ELSE
        PERFORM o.id FROM public.opportunity o WHERE o.id IN (
            SELECT opportunity_id FROM public.opportunity_revision WHERE id=ANY(ids)) ORDER BY o.id FOR SHARE;
        PERFORM r.id FROM public.opportunity_revision r WHERE r.id=ANY(ids)
            ORDER BY r.opportunity_id,r.revision_no FOR SHARE;
    END IF;
END;
$$;

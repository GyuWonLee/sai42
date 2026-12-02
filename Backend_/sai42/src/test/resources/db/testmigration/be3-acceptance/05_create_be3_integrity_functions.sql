-- Test-only dependency snapshot.
CREATE FUNCTION fn_lock_company_opportunity_basis(company uuid, opportunity uuid, basis text)
RETURNS void LANGUAGE plpgsql VOLATILE STRICT SET search_path = pg_catalog, public, pg_temp AS $$
BEGIN
    IF basis NOT IN ('PUBLIC_ONLY','COMPANY_SHARED') THEN
        RAISE EXCEPTION 'Invalid dataBasis' USING ERRCODE='22023';
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended(
        'sai42/be3/company-opportunity-basis/' || company::text || '/' || opportunity::text || '/' || basis, 0));
END;
$$;
CREATE FUNCTION fn_be3_has_active_admin_candidate(company uuid) RETURNS boolean
LANGUAGE sql STABLE STRICT SET search_path = pg_catalog, public, pg_temp AS $$
    SELECT EXISTS (
        SELECT 1 FROM public.company_members m JOIN public.users u ON u.id = m.user_id
        WHERE m.company_id = company AND m.company_role = 'ADMIN_CANDIDATE' AND m.ended_at IS NULL
          AND u.account_status = 'ACTIVE')
$$;

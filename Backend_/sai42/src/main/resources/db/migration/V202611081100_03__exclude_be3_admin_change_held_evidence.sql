-- BE3 근거 가용성에서 BE1 관리자 변경 재확인 보류(158 company_admin_change_reviews PENDING)를 뺀다.
--
-- 선행: BE1 V202611080900_01·V202611081000_01(관리자 이의제기 인정 시 옛 관리자 자료를 보류로 만들고, 유지·삭제·고침으로 닫는다).
-- BE1 근거 조회(DbCompanyProfileQueryService)는 보류 항목을 BLOCKED로 돌려준다. BE3 SQL 판정도 같아야 최종화(sp_finalize_analysis)와
-- LLM 근거 재확인(fn_be3_llm_sources_usable·무효화 경로)이 보류 근거로 게시하지 않는다.
--   PROFILE_ITEM 보류: 근거의 보완 항목(050 item_id)이 보류 중이면 사용 불가
--   DOCUMENT 보류:     근거가 확인된 문서(075 id)가 보류 중이면 사용 불가
-- BE1 인정 TX는 BE3 무효화 → 기업 행 잠금 → 보류 생성 순서라 같은 기업 행을 잠그는 최종화와 직렬화된다.
-- 보류가 유지(KEPT)로 닫히면 다시 사용 가능하고, 삭제(DELETED)면 보완 항목·문서 상태로 이미 사용 불가다.
-- 시그니처·소유자·권한(앱 역할 비공개)은 그대로 둔다.

CREATE OR REPLACE FUNCTION fn_be3_profile_evidence_usable(evidence_id uuid, company uuid, profile uuid, basis text)
RETURNS boolean LANGUAGE sql STABLE STRICT SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
    SELECT EXISTS (
        SELECT 1 FROM "${flyway:defaultSchema}".company_profile_revision_evidence pe
        JOIN "${flyway:defaultSchema}".company_evidence e ON e.id=pe.company_evidence_id
        LEFT JOIN "${flyway:defaultSchema}".user_supplements s ON s.id=e.user_supplement_id
        LEFT JOIN "${flyway:defaultSchema}".company_document_value_reviews vr ON vr.id=s.company_document_value_review_id
        LEFT JOIN "${flyway:defaultSchema}".company_document_extracted_values ev ON ev.id=vr.company_document_extracted_value_id
        LEFT JOIN "${flyway:defaultSchema}".company_document_extraction_runs er ON er.id=ev.company_document_extraction_run_id
        LEFT JOIN "${flyway:defaultSchema}".company_documents d ON d.id=er.company_document_id
        WHERE pe.id=evidence_id AND pe.company_profile_revision_id=profile AND e.company_id=company
          AND e.availability_status='AVAILABLE' AND basis IN ('PUBLIC_ONLY','COMPANY_SHARED')
          AND (e.user_supplement_id IS NULL OR (basis='COMPANY_SHARED' AND s.id IS NOT NULL
               AND s.company_id=company AND s.item_status='ACTIVE'
               AND (s.company_document_value_review_id IS NULL OR
                    (d.id IS NOT NULL AND d.company_id=company AND d.document_status<>'DELETED'))))
          AND NOT EXISTS (
              SELECT 1 FROM "${flyway:defaultSchema}".company_admin_change_reviews held
              WHERE held.company_id=company AND held.status='PENDING'
                AND ((held.target_type='PROFILE_ITEM' AND held.target_id=s.item_id)
                  OR (held.target_type='DOCUMENT' AND held.target_id=d.id)))
    )
$$;
REVOKE ALL ON FUNCTION fn_be3_profile_evidence_usable(uuid,uuid,uuid,text) FROM PUBLIC;

DO $$
BEGIN
    IF EXISTS (SELECT FROM pg_roles WHERE rolname='sai42_app') THEN
        REVOKE ALL ON FUNCTION fn_be3_profile_evidence_usable(uuid,uuid,uuid,text) FROM sai42_app;
        IF has_function_privilege('sai42_app','"${flyway:defaultSchema}".fn_be3_profile_evidence_usable(uuid,uuid,uuid,text)','EXECUTE') THEN
            RAISE EXCEPTION 'Inactive BE3 function executable through role inheritance' USING ERRCODE='42501';
        END IF;
    END IF;
END $$;

-- BE3 근거 판정이 문서 근거 연결(BE1 company_document_evidence_links)도 같은 문서 경로로 보게 맞춘다.
--
-- 문서 무효화(COMPANY_DOCUMENT)는 이미 "보완 항목 → 값 확인 → 추출 → 문서" 경로와 문서 근거 연결을 모두 보지만,
--   - 회원 무효화(COMPANY_MEMBER, 관리자 권한 회수)는 보완 항목 경로의 문서 업로더만 보고
--   - 근거 가용성(V202611081100_03)의 문서 재확인 보류(158 DOCUMENT PENDING)도 보완 항목 경로의 문서만 봤다.
-- 문서 근거 연결로만 이어진 근거가 생기면 옛 관리자가 올린 문서 근거가 무효화·보류에서 빠질 수 있으므로 두 함수에 같은 경로를 더한다.
-- 11-08 기준 BE1 코드는 이 연결 행을 만들지 않아 현재 데이터 영향은 없다(예방 정합). 시그니처·소유자·권한은 그대로 둔다.

CREATE OR REPLACE FUNCTION fn_be3_evidence_matches_invalidation(evidence uuid,company uuid,kind text,target text)
RETURNS boolean LANGUAGE sql STABLE SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
 SELECT EXISTS(SELECT FROM "${flyway:defaultSchema}".company_profile_revision_evidence pe
 JOIN "${flyway:defaultSchema}".company_evidence e ON e.id=pe.company_evidence_id
 LEFT JOIN "${flyway:defaultSchema}".user_supplements s ON s.id=e.user_supplement_id
 LEFT JOIN "${flyway:defaultSchema}".company_document_value_reviews vr ON vr.id=s.company_document_value_review_id
 LEFT JOIN "${flyway:defaultSchema}".company_document_extracted_values ev ON ev.id=vr.company_document_extracted_value_id
 LEFT JOIN "${flyway:defaultSchema}".company_document_extraction_runs er ON er.id=ev.company_document_extraction_run_id
 LEFT JOIN "${flyway:defaultSchema}".company_documents d ON d.id=er.company_document_id
 LEFT JOIN "${flyway:defaultSchema}".source_observations o ON o.id=e.source_observation_id
 WHERE pe.id=evidence AND e.company_id=company AND (
   (kind='COMPANY_PROFILE_ITEM' AND s.item_id::text=target) OR
   (kind='COMPANY_DOCUMENT' AND (d.id::text=target OR EXISTS(SELECT FROM "${flyway:defaultSchema}".company_document_evidence_links de
       WHERE de.company_evidence_id=e.id AND de.company_document_id::text=target))) OR
   (kind='COMPANY_MEMBER' AND EXISTS(SELECT FROM "${flyway:defaultSchema}".company_members m WHERE m.id::text=target
       AND m.company_id=company AND (s.author_user_id=m.user_id OR d.uploaded_by_user_id=m.user_id
         OR EXISTS(SELECT FROM "${flyway:defaultSchema}".company_document_evidence_links de
             JOIN "${flyway:defaultSchema}".company_documents ld ON ld.id=de.company_document_id
             WHERE de.company_evidence_id=e.id AND ld.company_id=company AND ld.uploaded_by_user_id=m.user_id)))) OR
   (kind='COMPANY_COLLECTED_ITEM' AND (
     (split_part(target,':',1)='PERFORMANCE_RECORD' AND (o.value_json->>'projectId'=substr(target,20)
       OR EXISTS(SELECT FROM "${flyway:defaultSchema}".company_project_evidence ce WHERE ce.company_evidence_id=e.id
          AND ce.company_project_id::text=substr(target,20)))) OR
     (split_part(target,':',1)='PATENT' AND o.field_code='patent' AND o.scope_json->>'applicationNo'=substr(target,8)) OR
     (split_part(target,':',1)='PROFILE_VALUE' AND o.field_code||'|'||o.scope_key=substr(target,15))
   ))))
$$;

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
                  OR (held.target_type='DOCUMENT' AND held.target_id=d.id)
                  OR (held.target_type='DOCUMENT' AND held.target_id IN (
                      SELECT de.company_document_id FROM "${flyway:defaultSchema}".company_document_evidence_links de
                      WHERE de.company_evidence_id=e.id))))
    )
$$;

DO $$
DECLARE f record;
BEGIN
    FOR f IN SELECT p.oid,p.oid::regprocedure AS signature FROM pg_proc p
        WHERE p.pronamespace='${flyway:defaultSchema}'::regnamespace
          AND p.proname IN ('fn_be3_evidence_matches_invalidation','fn_be3_profile_evidence_usable') LOOP
        EXECUTE format('REVOKE ALL ON FUNCTION %s FROM PUBLIC',f.signature);
        IF EXISTS (SELECT FROM pg_roles WHERE rolname='sai42_app') THEN
            EXECUTE format('REVOKE ALL ON FUNCTION %s FROM sai42_app',f.signature);
            IF has_function_privilege('sai42_app',f.oid,'EXECUTE') THEN
                RAISE EXCEPTION 'Inactive BE3 function executable through role inheritance: %',f.signature USING ERRCODE='42501';
            END IF;
        END IF;
    END LOOP;
END $$;

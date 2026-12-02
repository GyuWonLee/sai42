-- BE3 원장: 출처 검사가 회원 실적(6.11 수행 이력)의 실적 ID를 받는다(11-11, BE1 회신·체크리스트 §2 ⑤).
-- 9.6 실적 ID(performanceRecordIds)는 나라장터·NTIS는 company_projects.id, 회원 입력·문서 확인 실적(USER_SUPPLEMENT)은
-- user_supplements.item_id다(BE1 PerformanceRecord.recordId). 지금은 company_projects만 찾아 회원 실적이 모두 거절된다.
-- 바꾸는 것: performanceRecordIds의 ID가 company_projects(같은 회사)에 없으면 회원 실적으로 본다.
--   - 회사 공유 분석(COMPANY_SHARED)만 허용한다(PUBLIC_ONLY 프로필에는 회원 실적이 없다).
--   - 같은 회사의 수행 이력 항목(field_code='project')이고 최신 버전이 ACTIVE여야 한다(삭제된 항목은 거절, 다른 보완 항목 ID는 거절).
--   - 제외 목록(PERFORMANCE_RECORD) 검사는 두 출처 모두 그대로 한다.
-- 그 밖의 본문은 V202611071101_03과 같다. 권한은 CREATE OR REPLACE라 그대로다(운영 권한 목록 변경 없음).
-- 번호: backend V202611111800_04와 BE2 !400 V202611112100_02 사이(MR !397 리뷰로 다시 옮김, !397을 !400보다 먼저 병합). 이 파일은 BE1·BE2 표·함수를 건드리지 않는다.

CREATE OR REPLACE FUNCTION fn_be3_llm_sources_usable(analysis uuid,refs jsonb) RETURNS boolean
LANGUAGE plpgsql STABLE SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE a record; entry jsonb; evidence uuid; available boolean;
BEGIN
    IF NOT "${flyway:defaultSchema}".fn_be3_llm_keys(refs,ARRAY['schema_version','companyProfile','evidence','resources'])
       OR refs->'schema_version' IS DISTINCT FROM '1'::jsonb
       OR "${flyway:defaultSchema}".fn_be3_llm_keys(refs->'companyProfile',ARRAY['revisionId','revisionEvidenceIds'],ARRAY['performanceRecordIds','usedValues']) IS DISTINCT FROM true
       OR jsonb_typeof(refs->'evidence') IS DISTINCT FROM 'array' OR jsonb_typeof(refs->'resources') IS DISTINCT FROM 'array'
       OR jsonb_typeof(refs#>'{companyProfile,revisionEvidenceIds}') IS DISTINCT FROM 'array' THEN RETURN false; END IF;
    SELECT x.*,p.company_id,p.profile_status,p.data_basis profile_basis,p.revision_no AS profile_revision_no INTO STRICT a
      FROM "${flyway:defaultSchema}".company_opportunity_analyses x JOIN "${flyway:defaultSchema}".company_profile_revisions p ON p.id=x.company_profile_revision_id
      WHERE x.id=analysis;
    IF refs#>>'{companyProfile,revisionId}' IS DISTINCT FROM a.company_profile_revision_id::text
       OR a.profile_status<>'FINALIZED' OR a.profile_basis<>a.data_basis THEN RETURN false; END IF;
    IF a.data_basis='COMPANY_SHARED' AND EXISTS (
        SELECT 1 FROM "${flyway:defaultSchema}".analysis_invalidations x WHERE x.company_id=a.company_id
            AND x.reason='COMPANY_ABANDONED' AND x.abandoned_profile_revision_no>=a.profile_revision_no
    ) THEN RETURN false; END IF;
    FOR entry IN SELECT value FROM jsonb_array_elements(refs#>'{companyProfile,revisionEvidenceIds}') LOOP
        evidence:=(entry#>>'{}')::uuid;
        IF NOT EXISTS(SELECT FROM "${flyway:defaultSchema}".company_profile_revision_evidence re JOIN "${flyway:defaultSchema}".company_evidence e ON e.id=re.company_evidence_id
            WHERE re.id=evidence AND re.company_profile_revision_id=a.company_profile_revision_id AND e.company_id=a.company_id)
           OR "${flyway:defaultSchema}".fn_be3_profile_evidence_usable(evidence,a.company_id,a.company_profile_revision_id,a.data_basis) IS DISTINCT FROM true
           THEN RETURN false; END IF;
        -- A currently excluded public source is blocked even when 055 remains AVAILABLE.
        IF to_regclass('"${flyway:defaultSchema}".company_profile_exclusions') IS NOT NULL THEN
            EXECUTE 'SELECT EXISTS(SELECT FROM "${flyway:defaultSchema}".company_profile_exclusions x WHERE x.company_id=$1
                AND "${flyway:defaultSchema}".fn_be3_evidence_matches_invalidation($2,$1,''COMPANY_COLLECTED_ITEM'',x.target_type||'':''||x.target_key))'
                INTO available USING a.company_id,evidence;
            IF available THEN RETURN false; END IF;
        END IF;
        -- Evidence may reference an old ACTIVE row while the stable item has since been deleted.
        IF EXISTS(SELECT FROM "${flyway:defaultSchema}".company_profile_revision_evidence re JOIN "${flyway:defaultSchema}".company_evidence e ON e.id=re.company_evidence_id
            JOIN "${flyway:defaultSchema}".user_supplements s ON s.id=e.user_supplement_id
            JOIN LATERAL (SELECT n.item_status FROM "${flyway:defaultSchema}".user_supplements n WHERE n.company_id=s.company_id AND n.item_id=s.item_id
                ORDER BY n.item_version DESC LIMIT 1) current_item ON true
            WHERE re.id=evidence AND current_item.item_status='DELETED') THEN RETURN false; END IF;
    END LOOP;
    FOR entry IN SELECT value FROM jsonb_array_elements(refs->'evidence') LOOP
        IF NOT "${flyway:defaultSchema}".fn_be3_llm_keys(entry,ARRAY['domain','evidenceId','fragmentId','textSha256'])
            OR COALESCE(entry->>'domain','') NOT IN ('COMPANY','NOTICE') OR COALESCE(btrim(entry->>'fragmentId'),'')=''
            OR COALESCE(entry->>'textSha256','') !~ '^[0-9a-f]{64}$'
            OR COALESCE(entry->>'evidenceId','') !~ '^[0-9a-f-]{36}$' THEN RETURN false; END IF;
        IF entry->>'domain'='COMPANY' AND NOT (refs#>'{companyProfile,revisionEvidenceIds}') @> jsonb_build_array(entry->>'evidenceId') THEN RETURN false; END IF;
    END LOOP;
    IF refs->'companyProfile' ? 'performanceRecordIds' THEN
        IF jsonb_typeof(refs#>'{companyProfile,performanceRecordIds}') IS DISTINCT FROM 'array' THEN RETURN false; END IF;
        FOR entry IN SELECT value FROM jsonb_array_elements(refs#>'{companyProfile,performanceRecordIds}') LOOP
            IF EXISTS(SELECT FROM "${flyway:defaultSchema}".company_profile_exclusions x WHERE x.company_id=a.company_id
                    AND x.target_type='PERFORMANCE_RECORD' AND x.target_key=entry#>>'{}') THEN RETURN false; END IF;
            IF EXISTS(SELECT FROM "${flyway:defaultSchema}".company_projects p WHERE p.id=(entry#>>'{}')::uuid AND p.company_id=a.company_id)
                THEN CONTINUE; END IF;
            -- Member performance (6.11 project history): the record ID is user_supplements.item_id, shared basis only,
            -- and the item's latest version must still be ACTIVE.
            IF a.data_basis<>'COMPANY_SHARED' THEN RETURN false; END IF;
            SELECT EXISTS(SELECT FROM "${flyway:defaultSchema}".user_supplements s WHERE s.company_id=a.company_id
                AND s.item_id=(entry#>>'{}')::uuid AND s.field_code='project' AND s.item_status='ACTIVE'
                AND NOT EXISTS(SELECT FROM "${flyway:defaultSchema}".user_supplements n
                    WHERE n.company_id=s.company_id AND n.item_id=s.item_id AND n.item_version>s.item_version)) INTO available;
            IF NOT available THEN RETURN false; END IF;
        END LOOP;
    END IF;
    IF refs->'companyProfile' ? 'usedValues' THEN
        IF jsonb_typeof(refs#>'{companyProfile,usedValues}') IS DISTINCT FROM 'array' THEN RETURN false; END IF;
        FOR entry IN SELECT value FROM jsonb_array_elements(refs#>'{companyProfile,usedValues}') LOOP
            IF NOT "${flyway:defaultSchema}".fn_be3_llm_keys(entry,ARRAY['field','scope']) OR COALESCE(entry->>'field','')=''
               OR jsonb_typeof(entry->'scope') IS DISTINCT FROM 'object'
               OR EXISTS(SELECT FROM "${flyway:defaultSchema}".company_profile_exclusions x WHERE x.company_id=a.company_id AND
                 x.target_type='PROFILE_VALUE' AND x.target_key=entry->>'field'||'|'||"${flyway:defaultSchema}".fn_scope_key(entry->'scope')) THEN RETURN false; END IF;
        END LOOP;
    END IF;
    FOR entry IN SELECT value FROM jsonb_array_elements(refs->'resources') LOOP
        IF NOT "${flyway:defaultSchema}".fn_be3_llm_keys(entry,ARRAY['type','id']) OR COALESCE(entry->>'id','')='' THEN RETURN false; END IF;
        IF entry->>'type' IN ('COMPANY_DOCUMENT','COMPANY_PROFILE_ITEM') THEN
            IF a.data_basis<>'COMPANY_SHARED' THEN RETURN false; END IF;
            IF entry->>'type'='COMPANY_DOCUMENT' THEN
                SELECT EXISTS(SELECT FROM "${flyway:defaultSchema}".company_documents WHERE id=(entry->>'id')::uuid
                    AND company_id=a.company_id AND document_status<>'DELETED') INTO available;
            ELSE
                SELECT EXISTS(SELECT FROM "${flyway:defaultSchema}".user_supplements s WHERE s.company_id=a.company_id AND s.item_id=(entry->>'id')::uuid
                    AND s.item_status='ACTIVE' AND NOT EXISTS(SELECT FROM "${flyway:defaultSchema}".user_supplements n
                        WHERE n.company_id=s.company_id AND n.item_id=s.item_id AND n.item_version>s.item_version)) INTO available;
            END IF;
            IF NOT available THEN RETURN false; END IF;
        ELSIF entry->>'type'='COMPANY_COLLECTED_ITEM' THEN
            IF position(':' in entry->>'id')=0 OR EXISTS(SELECT FROM "${flyway:defaultSchema}".company_profile_exclusions x WHERE x.company_id=a.company_id
                AND x.target_type||':'||x.target_key=entry->>'id') THEN RETURN false; END IF;
        ELSIF entry->>'type'='NOTICE_DOCUMENT' THEN
            SELECT EXISTS(SELECT FROM "${flyway:defaultSchema}".document d JOIN "${flyway:defaultSchema}".stored_object o ON o.id=d.stored_object_id
                WHERE d.id=(entry->>'id')::uuid AND d.opportunity_revision_id=a.opportunity_revision_id
                  AND d.download_status='DOWNLOADED' AND o.storage_status='STORED') INTO available;
            IF NOT available THEN RETURN false; END IF;
        ELSE RETURN false;
        END IF;
    END LOOP;
    RETURN true;
EXCEPTION WHEN invalid_text_representation OR no_data_found THEN RETURN false;
END;
$$;

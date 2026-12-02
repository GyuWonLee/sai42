-- 048 후보 종류에 국민연금 사업장(NPS_WORKPLACE) 추가(ERD 2.4.6 BE1 업무 사전 보완, 2026-10-31).
-- 국민연금 사업장 조회는 사업자번호 앞 6자리·상호로만 찾을 수 있어 대조 전 결과를 후보로 둔다.
-- 061 company_employment_snapshots.company_match_candidate_id가 이 후보를 가리킨다.
ALTER DOMAIN d_company_match_candidates_candidate_type
    DROP CONSTRAINT d_company_match_candidates_candidate_type_check;

ALTER DOMAIN d_company_match_candidates_candidate_type
    ADD CONSTRAINT d_company_match_candidates_candidate_type_check
        CHECK (VALUE IN ('DART_CORPORATION', 'PROCUREMENT_VENDOR', 'PATENT_APPLICANT', 'NTIS_ORGANIZATION',
                         'NPS_WORKPLACE'));

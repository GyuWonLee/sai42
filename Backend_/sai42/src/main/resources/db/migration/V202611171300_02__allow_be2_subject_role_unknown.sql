-- 010 eligibility_rule.subject_role에 UNKNOWN을 허용한다.
-- AI 자격 트리는 적용 주체가 원문에 불분명하면 subjectRole=UNKNOWN을 낸다(ANY는 "원문에 적용 주체가 없음").
-- 허용값에 UNKNOWN이 없어 그런 결과의 저장(R)이 d_subject_role_check 위반으로 실패했다.
-- UNKNOWN을 ANY로 바꿔 저장하면 "모두에게 적용"으로 뜻이 달라지므로, 값 그대로 저장할 수 있게 허용값만 넓힌다.
-- subject_role은 BE2 고정 입력 안에서만 쓰고 BE3 포트로는 넘기지 않는다.
ALTER DOMAIN d_subject_role DROP CONSTRAINT d_subject_role_check;
ALTER DOMAIN d_subject_role ADD CONSTRAINT d_subject_role_check
    CHECK (VALUE IN ('ANY', 'LEAD_ORGANIZATION', 'PARTICIPANT_ORGANIZATION', 'PRINCIPAL_INVESTIGATOR', 'CONSORTIUM', 'UNKNOWN'));

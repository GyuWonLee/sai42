-- BE2 187 — 대응 저장 키에 대응 규칙 버전(matcher_version)을 넣는다 (BE3 은찬님 11-10 대응 스위치 협의 순서 (1))
-- - 번호: 처음 1900_02였으나 AI !340의 V202611102000_04가 먼저 운영에 적용돼 그 뒤로 옮김(운영 Flyway out-of-order=false).
--
-- - 지금 키(공고 버전, 추출 체크섬, 채택 묶음, 포인터 세대)는 규칙 버전을 몰라서, 대응 규칙을 바꿔도 예전 규칙으로 승인된 행을
--   그대로 다시 썼다. 잘못 승인된 행이 남으면 BE3 유료 2·3단계가 그 대응으로 나간다.
-- - 바꾼 뒤: 규칙을 바꾸면 matcher_version을 올린다. 같은 입력이라도 새 버전으로 다시 계산해 새 행을 만들고, 조회는 현재 버전 행만 쓴다.
--   예전 버전 행은 지우지 않고 기록으로 남는다.
-- - 버전을 올리면 같은 입력에 approvedAt이 다른 값이 나간다. BE3는 approvedAt을 해시·원장에 쓰지 않는다(11-10 확인). 진행 중인 분석은
--   실패로 끝날 수 있어, 버전 올리기는 BE3 워커가 닫혀 있거나 한가한 배포 때 한다.
-- - 11-10 기준 운영 행 0건, 스위치 꺼짐(sai42.notice.candidate-mapping.enabled=false).

ALTER TABLE extraction_candidate_mapping DROP CONSTRAINT uq_extraction_candidate_mapping_key;
ALTER TABLE extraction_candidate_mapping ADD CONSTRAINT uq_extraction_candidate_mapping_key
    UNIQUE (opportunity_revision_id, extraction_checksum, adoption_bundle_id, pointer_seq, matcher_version);

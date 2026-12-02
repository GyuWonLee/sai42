-- 010 eligibility_rule FK 등록(ERD v4 6.1 3단계)
--
-- 참조 대상이 모두 있으므로 ERD 정의 그대로 ON DELETE/UPDATE RESTRICT로 등록한다. 보류 FK 없음.
-- 010을 참조하는 BE3 테이블(102 등) FK는 BE3 마이그레이션 담당이다(합의 2번: 참조하는 쪽이 작성).

-- 010 자격 조건 → 003 공고 버전, 상위 조건(같은 공고 버전)
ALTER TABLE eligibility_rule
    ADD CONSTRAINT fk_eligibility_rule_revision
        FOREIGN KEY (opportunity_revision_id)
        REFERENCES opportunity_revision (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_eligibility_rule_parent
        FOREIGN KEY (parent_rule_id, opportunity_revision_id)
        REFERENCES eligibility_rule (id, opportunity_revision_id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

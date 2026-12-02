-- 002 opportunity를 참조하는 BE2 FK 등록(ERD v4 6.1 3단계)
--
-- 이미 만든 BE2 테이블 107·120의 opportunity_id만 등록한다. ERD 정의 그대로 ON DELETE/UPDATE RESTRICT다.
-- 002를 참조하는 다른 테이블은 각 테이블 생성 뒤 등록한다.
--   - BE2 미생성: 003·004·019·020·139
--   - 다른 담당: 113·114·135(BE3), 115·138(BE1), 147·148·149(담당 미정)

-- 107 기업 공용 준비
ALTER TABLE application_checklists
    ADD CONSTRAINT fk_application_checklists_opportunity
        FOREIGN KEY (opportunity_id)
        REFERENCES opportunity (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 120 개인 저장 공고
ALTER TABLE saved_opportunities
    ADD CONSTRAINT fk_saved_opportunities_opportunity
        FOREIGN KEY (opportunity_id)
        REFERENCES opportunity (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

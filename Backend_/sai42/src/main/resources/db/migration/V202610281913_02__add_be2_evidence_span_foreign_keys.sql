-- 009 evidence_span을 참조하는 BE2 FK 등록(ERD v4 6.1 3단계)
--
-- 이미 만든 BE2 테이블 사이의 FK만 등록한다. ERD 정의 그대로 ON DELETE/UPDATE RESTRICT다.
-- 아직 없는 테이블이 필요한 FK는 등록 보류다.
--   - 009 → 006 document·008 document_section(V202610281912_02 머리말)
--   - 009를 참조하는 BE2 미생성 테이블: 013 entity_evidence
-- 근거 문서가 같은 공고 버전 소속인지는 FK로 표현할 수 없어 서비스에서 검사한다(service-rules.md BE2 1절).

-- 123 공고 일정 → 009 근거
ALTER TABLE opportunity_deadlines
    ADD CONSTRAINT fk_opportunity_deadlines_evidence_span
        FOREIGN KEY (evidence_span_id)
        REFERENCES evidence_span (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT;

-- BE1 테이블에서 다른 담당(BE2·BE3) 테이블을 가리키는 FK (ERD v4 6.1 "FK 후단 등록")
-- 089·115·116·117·138을 만들 때(V202610271515_01, V202610281300_01, V202610281500_01) 대상 테이블이 없어
-- 컬럼·인덱스·CHECK만 만들고 FK는 미뤘다. 대상(002·003·023·evidence_span·101)이 모두 병합되어 이제 등록한다.
--
-- - ERD대로 모두 ON DELETE RESTRICT ON UPDATE RESTRICT. 참조 중인 공고·근거·분석·발주기관 행은 지울 수 없다.
-- - 116 분석 FK는 복합 FK(MATCH SIMPLE)다. analysis_id가 있으면 공고 버전·프로필 버전도 모두 있어야 한다는
--   CHECK(ck_ai_messages_analysis_versions)가 이미 있어, 분석을 가리키면 복합 FK로 그 분석의 공고 버전·프로필 버전
--   조합과 같은지 확인한다. 분석 없이 공고 버전만 있는 메시지는 그대로 허용된다.
--   대상 키 UNIQUE (id, opportunity_revision_id, company_profile_revision_id)는 V202611052105_03에 있다.
-- - NOT VALID로 기존 행 검사를 건너뛰지 않는다. 가리키는 행이 없는 값이 있으면 이 마이그레이션이 실패한다.
--   BE1 코드는 089 public_organization_id·138 opportunity_id를 쓰지 않아 운영 값은 NULL이고,
--   AI 대화 칸은 실제 행 번호만 쓴다. 적용 전에 운영 고아 값 유무를 읽기 전용으로 확인한다.
-- - 138 opportunity_id는 인덱스가 없어 대상 행 삭제 검사가 전체를 훑지 않도록 부분 인덱스를 더한다.
--   나머지 칸은 각 테이블 생성 때 인덱스가 있다.
-- - FK 추가는 기존 행을 검사하는 동안 두 테이블의 쓰기를 막는다. 오래 걸린 트랜잭션 뒤에서 잠금을 기다리며 다른 쓰기까지
--   줄 세우지 않도록 이 마이그레이션 트랜잭션에서만 잠금 대기를 10초로 둔다. 넘으면 전체가 되돌아가고 다시 배포한다.

SET LOCAL lock_timeout = '10s';

-- 089 → 023 public_organization (BE2)
ALTER TABLE company_projects
    ADD CONSTRAINT fk_company_projects_public_organization FOREIGN KEY (public_organization_id)
        REFERENCES public_organization (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 115 → 002 opportunity (BE2)
ALTER TABLE ai_conversations
    ADD CONSTRAINT fk_ai_conv_opportunity FOREIGN KEY (opportunity_id)
        REFERENCES opportunity (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 116 → 003 opportunity_revision (BE2), 101 company_opportunity_analyses (BE3 복합 FK)
ALTER TABLE ai_messages
    ADD CONSTRAINT fk_ai_messages_opportunity_revision FOREIGN KEY (opportunity_revision_id)
        REFERENCES opportunity_revision (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    ADD CONSTRAINT fk_ai_messages_analysis FOREIGN KEY (analysis_id, opportunity_revision_id, company_profile_revision_id)
        REFERENCES company_opportunity_analyses (id, opportunity_revision_id, company_profile_revision_id)
        MATCH SIMPLE ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 117 → evidence_span (BE2)
ALTER TABLE ai_message_evidence_links
    ADD CONSTRAINT fk_ai_citation_evidence_span FOREIGN KEY (evidence_span_id)
        REFERENCES evidence_span (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

-- 138 → 002 opportunity (BE2)
ALTER TABLE company_outbox_events
    ADD CONSTRAINT fk_company_outbox_events_opportunity FOREIGN KEY (opportunity_id)
        REFERENCES opportunity (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

CREATE INDEX ix_company_outbox_events_opportunity ON company_outbox_events (opportunity_id)
    WHERE opportunity_id IS NOT NULL;

-- BE2 보류 테이블(009·010·015)용 확정 DOMAIN
--
-- 기준: 통합 ERD 최종 v4(2026-10-27 반영본) 2.4.1 DOMAIN 사전. 포함 기준은 V202610281900_02와 같다(허용값 확정 + BE2 테이블에서만 사용).
-- 세 테이블은 아직 만들지 않는다. 이 DOMAIN은 해결된 값이며, 테이블은 남은 선행 조건이 풀린 뒤 별도 마이그레이션으로 만든다.
--   - 009 evidence_span: 006 document·008 document_section 선행(값 미정 DOMAIN)
--   - 010 eligibility_rule: d_eligibility_rule_rule_kind 값 미정(LOGICAL만 필수 명시)
--   - 015 processing_run: d_processing_run_run_status·run_type 값 미정, AI 처리 이력 컬럼 계약 대기

-- 2.4.1 BE2 확정(2026-10-27) — 009 공고 근거 사용 상태
CREATE DOMAIN d_evidence_span_availability_status AS text
    CHECK (VALUE IN ('AVAILABLE', 'SOURCE_DELETED'));

-- 2.4.1 ERD 3.2 명시 — 015 처리 이력 행 종류
CREATE DOMAIN d_run_event_type AS text
    CHECK (VALUE IN ('PROCESSING', 'QUALITY_TRANSITION'));

-- 2.4.1 010 명시 — 010 자격 조건 적용 주체
CREATE DOMAIN d_subject_role AS text
    CHECK (VALUE IN ('ANY', 'LEAD_ORGANIZATION', 'PARTICIPANT_ORGANIZATION', 'PRINCIPAL_INVESTIGATOR', 'CONSORTIUM'));

-- BE2(공고·저장·준비) 전용 DOMAIN
--
-- 기준: 통합 ERD 최종 v4 2.4 DOMAIN 사전, BE 공통기반 합의 2번(마이그레이션).
-- 포함 기준
--   1) 허용값이 ERD 2.4.1~2.4.9에 모두 적힌 확정 사전일 것('팀 확정', '예:' 표기는 제외)
--   2) BE2 담당 테이블에서만 쓸 것(다른 담당과 함께 쓰는 공통 DOMAIN은 BE1 첫 마이그레이션 담당)
-- 이번 파일은 V202610281901_02 테이블 생성에 필요한 DOMAIN만 만든다.
-- 분류 근거: 아래 13개는 SQL에서 DOMAIN으로 쓰는 컬럼이 모두 BE2 테이블(010·015·028·030·031·040·107·108·109·
-- 121·122·123·125·150)에 있다. 공통 마이그레이션 V202610261530_00(d_call_status, d_response_availability)과 겹치지 않는다.
-- BE1 조율: d_parse_status 값은 공통 JSON 검증 함수 fn_check_raw_values_json(BE1 063·085, BE2 018·029·038·040)이
-- raw_values_json 내부에서도 검사한다. 함수가 이 DOMAIN을 직접 참조하게 구현하면 이 파일이 먼저 적용되어야 한다.

-- 2.4.1 기본 사전 — 010·028 논리 노드 연산자
CREATE DOMAIN d_logical_operator AS text
    CHECK (VALUE IN ('AND', 'OR', 'NOT', 'UNKNOWN'));

-- 2.4.1 기본 사전 — 030·031·040 parse_status, 123 interpretation_status
CREATE DOMAIN d_parse_status AS text
    CHECK (VALUE IN ('SUCCEEDED', 'FAILED', 'NOT_COLLECTED', 'NOT_APPLICABLE'));

-- 2.4.1 기본 사전 — 015·109·122·125·150 처리자 유형
CREATE DOMAIN d_actor_type AS text
    CHECK (VALUE IN ('USER', 'SYSTEM'));

-- 2.4.1 기본 사전(제안) — 108·125 완료 상태
CREATE DOMAIN d_completion_status AS text
    CHECK (VALUE IN ('NOT_STARTED', 'IN_PROGRESS', 'DONE', 'NOT_APPLICABLE', 'UNKNOWN'));

-- 2.4.1 기본 사전 — 108 validity_status
CREATE DOMAIN d_validity_status AS text
    CHECK (VALUE IN ('VALID', 'MODIFIED', 'OBSOLETE'));

-- 2.4.9 v4 MVP 실행 사전 — 107 준비 생명주기
CREATE DOMAIN d_application_checklists_checklist_status AS text
    CHECK (VALUE IN ('IN_PROGRESS', 'COMPLETED', 'STOPPED'));

-- 2.4.9 v4 MVP 실행 사전 — 107 전체 제출 확인 유효성
CREATE DOMAIN d_application_checklists_readiness_status AS text
    CHECK (VALUE IN ('NOT_VERIFIED', 'VERIFIED', 'RECONFIRMATION_REQUIRED'));

-- 2.4.9 v4 MVP 실행 사전 — 108 준비 항목 분류
CREATE DOMAIN d_application_checklist_items_item_type AS text
    CHECK (VALUE IN ('SUBMISSION_DOCUMENT', 'ELIGIBILITY_EVIDENCE', 'PARTNER', 'EXECUTION_PLAN', 'BUDGET', 'OTHER'));

-- 2.4.2 v2 신규 DOMAIN — 121 link_status
CREATE DOMAIN d_checklist_document_link_status AS text
    CHECK (VALUE IN ('PROPOSED', 'CONFIRMED', 'RELEASED', 'REJECTED'));

-- 2.4.5 확정 사전 — 122 유효 상태 변경 전후(API 유효 상태와 같은 값)
CREATE DOMAIN d_checklist_item_status_events_before_status AS text
    CHECK (VALUE IN ('UNCHECKED', 'CHECKED', 'RECONFIRMATION_REQUIRED'));

CREATE DOMAIN d_checklist_item_status_events_after_status AS text
    CHECK (VALUE IN ('UNCHECKED', 'CHECKED', 'RECONFIRMATION_REQUIRED'));

-- 2.4.9 v4 MVP 실행 사전 — 123 일정 종류
CREATE DOMAIN d_opportunity_deadlines_schedule_type AS text
    CHECK (VALUE IN ('APPLICATION', 'DOCUMENT_SUBMISSION', 'REGISTRATION', 'BRIEFING', 'PRESENTATION', 'OTHER', 'UNKNOWN'));

-- 2.4.5 확정 사전 — 125 완료 확인 방법
CREATE DOMAIN d_company_deadline_states_completion_method AS text
    CHECK (VALUE IN ('MANUAL_CONFIRMATION', 'CHECKLIST_VERIFIED', 'VERIFIED_EXTERNAL'));

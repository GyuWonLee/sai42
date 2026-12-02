-- BE2 공고 핵심 테이블(002 opportunity, 003 opportunity_revision) 전용 DOMAIN
--
-- 기준: 통합 ERD 최종 v4 2.4.1·2.4.9 DOMAIN 사전, BE 공통기반 합의 2번(마이그레이션).
-- 포함 기준은 V202610281900_02와 같다(허용값 확정 + BE2 테이블에서만 사용).
-- 아래 4개는 ERD 3장에서 002·003 컬럼에만 쓰인다.
--
-- 이 파일은 DOMAIN만 만든다. 테이블과 나머지 선행 객체는 뒤 파일에서 만든다.
--   - d_opportunity_record_status·fn_check_quality_state_json: V202610281905_02
--   - 002 opportunity: V202610281906_02 / 003 opportunity_revision: V202610281908_02
--   - 139 notice_outbox_events: V202610281909_02(공통 DOMAIN V202610271320_00 재사용)

-- 2.4.1 기본 사전 — 002 opportunity_kind
CREATE DOMAIN d_opportunity_kind AS text
    CHECK (VALUE IN ('PROCUREMENT', 'GOVERNMENT_RND', 'OTHER_RND'));

-- 2.4.1 기본 사전 — 002 unit_type
CREATE DOMAIN d_unit_type AS text
    CHECK (VALUE IN ('ANNOUNCEMENT', 'APPLICATION_UNIT'));

-- 2.4.1 기본 사전(팀 확정)·2.4.9 v4 MVP 실행 사전 — 003 overall_status
CREATE DOMAIN d_overall_status AS text
    CHECK (VALUE IN ('NOT_READY', 'READY', 'NEEDS_REVIEW', 'BLOCKED'));

-- 2.4.1 기본 사전 — 003 history_completeness
CREATE DOMAIN d_history_completeness AS text
    CHECK (VALUE IN ('COMPLETE', 'UNKNOWN'));

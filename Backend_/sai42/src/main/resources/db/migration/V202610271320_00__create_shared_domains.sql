-- 여러 담당이 함께 쓰는 공통 DOMAIN (ERD v4 2.4.1·2.4.3·2.4.5, 합의 2번: 공통 DOMAIN은 BE1이 생성)
-- 한 담당만 쓰는 DOMAIN은 각 담당 마이그레이션에서 만든다. 아래 DOMAIN은 다른 모듈에서 다시 만들지 않는다.
-- 기존 공통 객체(fn_touch_updated_at, d_call_status, d_response_availability)는 V202610261530_00에 있다.

-- 공고 버전(003)·기업 프로필 버전(053)의 초안·확정
CREATE DOMAIN d_revision_status AS text
    CHECK (VALUE IN ('DRAFT', 'FINALIZED'));

-- 근거 범위(API 4.9): 051·053·101·111·113·114·135~139
CREATE DOMAIN d_data_basis AS text
    CHECK (VALUE IN ('PUBLIC_ONLY', 'COMPANY_SHARED'));

-- 재분석 요청·outbox(API 10.1·10.3): 111·136~139
CREATE DOMAIN d_outbox_producer AS text
    CHECK (VALUE IN ('BE1', 'BE2'));

CREATE DOMAIN d_reanalysis_trigger AS text
    CHECK (VALUE IN ('COMPANY_PROFILE_CHANGED', 'COMPANY_EVIDENCE_CONFIRMED', 'COMPANY_EVIDENCE_DELETED',
                     'COMPANY_INFO_RESPONSE_RECORDED', 'ADMIN_AUTHORITY_REVOKED', 'INTEREST_INDUSTRIES_CHANGED',
                     'NOTICE_VERSION_CREATED', 'NOTICE_CORRECTED', 'ON_DEMAND_REQUESTED', 'SCHEDULED_DAILY_REFRESH'));

-- 114 게시 이력의 d_change_type(INITIAL/REPLACE)과 다른 사전이다.
CREATE DOMAIN d_reanalysis_change_type AS text
    CHECK (VALUE IN ('ADDED', 'MODIFIED', 'REMOVED'));

-- 공통 OutboxDispatcher가 DELIVERING(선점·lease)을 쓴다.
CREATE DOMAIN d_delivery_status AS text
    CHECK (VALUE IN ('QUEUED', 'DELIVERING', 'DELIVERED', 'FAILED'));

CREATE DOMAIN d_dispatch_disposition AS text
    CHECK (VALUE IN ('CREATED', 'DUPLICATE', 'MERGED', 'STALE_IGNORED'));

-- 비동기 작업 상태(API 4.6): 047 수집 작업, 111·135 분석 작업
CREATE DOMAIN d_job_status AS text
    CHECK (VALUE IN ('QUEUED', 'PROCESSING', 'SUCCEEDED', 'FAILED', 'CANCELLED'));

-- 관측·연결의 귀속/검증 상태: BE1·BE2 28개 테이블
CREATE DOMAIN d_verification_status AS text
    CHECK (VALUE IN ('UNVERIFIED', 'VERIFIED', 'REJECTED', 'UNKNOWN'));

-- 자격 적용 범위: 010 eligibility_rule, 102 eligibility_results
CREATE DOMAIN d_application_scope AS text
    CHECK (VALUE IN ('SINGLE', 'CONSORTIUM', 'ALL', 'UNKNOWN'));

-- 품질 상태(quality_state_json)의 단계·검수 사전. d_review_status는 048·132 컬럼에서도 쓴다.
CREATE DOMAIN d_stage_status AS text
    CHECK (VALUE IN ('NOT_STARTED', 'RUNNING', 'SUCCEEDED', 'PARTIAL', 'FAILED', 'NOT_APPLICABLE'));

CREATE DOMAIN d_review_status AS text
    CHECK (VALUE IN ('UNREVIEWED', 'IN_REVIEW', 'APPROVED', 'REJECTED', 'REVOKED'));

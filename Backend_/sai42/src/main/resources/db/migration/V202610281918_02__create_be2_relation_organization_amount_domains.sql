-- 004·024·025용 BE2 DOMAIN(BE2 구현안, 2026-10-28)
--
-- ERD v4 2.4의 해당 사전은 "부분 명시"·"팀 확정 사전"이다. 아래 값은 BE2가 결정한 구현 시작값이며
-- 다른 담당의 승인을 뜻하지 않는다. 값의 뜻·남은 확인은 docs/backend/service-rules.md BE2 6-1절에 있다.
-- 값을 추가할 때는 이 파일을 고치지 않고 새 마이그레이션에서 DROP CONSTRAINT → ADD CONSTRAINT로 바꾼다.

-- 004 opportunity_relation.relation_type — 공고 사이 관계. ERD 2.4.1의 명시값 4개로 시작한다.
--   CORRECTION 정정, REPLACEMENT 대체, RENOTICE 재공고(원천 업무 키가 다른 새 공고), HAS_APPLICATION_UNIT 공고 → 신청 단위
CREATE DOMAIN d_relation_type AS text
    CHECK (VALUE IN ('CORRECTION', 'REPLACEMENT', 'RENOTICE', 'HAS_APPLICATION_UNIT'));

-- 024 notice_organization.role(034·039도 같은 사전) — 원천 필드 위치로 정하는 기관 역할.
--   NOTICE_AGENCY 공고기관(나라장터 ntceInstt*), DEMAND_AGENCY 수요기관(나라장터 dminstt*)
--   ORDER_AGENCY 등은 발주계획·사전규격 원천을 확인하기 전까지 넣지 않는다.
CREATE DOMAIN d_organization_role AS text
    CHECK (VALUE IN ('NOTICE_AGENCY', 'DEMAND_AGENCY'));

-- 025 notice_amount.amount_type — 원천 금액 필드별 유형. 두 값은 다른 금액이며 합치지 않는다.
--   ESTIMATED_PRICE 추정가격(나라장터 presmptPrce), ALLOCATED_BUDGET 배정예산(나라장터 asignBdgtAmt)
--   부가세 포함 여부는 원천 기준을 확인하기 전까지 값 이름이나 변환으로 추정하지 않는다. 원문은 amount_raw에 보존한다.
CREATE DOMAIN d_notice_amount_amount_type AS text
    CHECK (VALUE IN ('ESTIMATED_PRICE', 'ALLOCATED_BUDGET'));

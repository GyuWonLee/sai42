-- ERD v4 2026-10-27 대조 누락분 보완: 065·083 주소 줄 컬럼
-- V202610281100_01(원천 관측 테이블)에서 빠진 컬럼을 추가한다. 적용된 마이그레이션은 고치지 않는다.
-- 두 테이블은 아직 데이터가 없어 NOT NULL 컬럼을 기본값 없이 추가할 수 있다.

-- 065 조달업체 등록 정보
ALTER TABLE company_procurement_registrations
    ADD COLUMN address_line1 text NULL,
    ADD COLUMN address_line2 text NULL;

-- 083 주소
ALTER TABLE company_addresses
    ADD COLUMN address_line1 text NOT NULL,
    ADD COLUMN address_line2 text NULL,
    ADD CONSTRAINT ck_addresses_address_line1 CHECK (btrim(address_line1) <> '');

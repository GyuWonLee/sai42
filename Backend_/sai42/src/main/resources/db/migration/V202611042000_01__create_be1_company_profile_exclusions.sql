-- 회원이 지운 자동 수집 항목(기업 정보 직접 보완의 자동 수집 항목 삭제). 원천·관측은 지우지 않고 이 기록으로 프로필 확정에서 뺀다.
-- 다시 수집해도 같은 대상은 계속 빠진다. 사용자가 바꾼 기업 정보라 지운 회원과 시각을 남기고 조회에 이름을 준다(변경자 원칙).
--   PERFORMANCE_RECORD: 089 수행 이력(조달 계약·낙찰, NTIS 과제). target_key = company_projects.id
--   PATENT: KIPRIS 등록 특허. target_key = 출원번호
--   PROFILE_VALUE: 범위 있는 공공 항목 값(지점 지역 등). target_key = 항목 키 + '|' + fn_scope_key(범위)
-- 되돌리기(목록·복원)는 MVP 이후이며 이 테이블에 칸을 더해 만든다.
CREATE TABLE company_profile_exclusions
(
    id                  uuid        NOT NULL,
    created_at          timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    company_id          uuid        NOT NULL,
    target_type         text        NOT NULL,
    target_key          text        NOT NULL,
    excluded_by_user_id uuid        NOT NULL,
    excluded_at         timestamptz NOT NULL,
    CONSTRAINT pk_company_profile_exclusions PRIMARY KEY (id),
    CONSTRAINT fk_profile_exclusions_company FOREIGN KEY (company_id)
        REFERENCES companies (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_profile_exclusions_excluded_by FOREIGN KEY (excluded_by_user_id)
        REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT ck_profile_exclusions_target_type CHECK (target_type IN ('PERFORMANCE_RECORD', 'PATENT', 'PROFILE_VALUE')),
    CONSTRAINT ck_profile_exclusions_target_key CHECK (btrim(target_key) <> ''),
    CONSTRAINT uq_profile_exclusions_target UNIQUE (company_id, target_type, target_key)
);

CREATE INDEX ix_profile_exclusions_excluded_by ON company_profile_exclusions (excluded_by_user_id);

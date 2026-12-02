-- 003 opportunity_revision — 공고 버전 테이블(ERD v4 6.1 2단계)
--
-- 기준: 통합 ERD 최종 v4(2026-10-27 반영본) 003.
-- - d_revision_status는 공통 DOMAIN(V202610271320_00)을 재사용한다.
-- - quality_state_json 검사는 fn_check_quality_state_json(V202610281905_02)을 쓴다.
-- - UNIQUE NULLS NOT DISTINCT는 PostgreSQL 15 이상이 필요하다(팀 로컬·테스트 모두 PG16).
-- - 확정 후 변경 거절·FINALIZED→DRAFT 역전 거절·품질 일치(tg_revision_quality_consistency)·부모 체인 검사·
--   source_refs의 api_call 존재 확인·sp_finalize_revision은 합의 3번에 따라 서비스 코드로 구현한다
--   (docs/backend/service-rules.md BE2 9절). DB 트리거는 tg_touch_updated_at만 둔다.
-- - FK(002 opportunity, 부모 버전 자기참조)는 V202610281910_02에서 등록한다.

CREATE TABLE opportunity_revision (
    id                             uuid                   NOT NULL,
    created_at                     timestamptz            NOT NULL DEFAULT CURRENT_TIMESTAMP,
    opportunity_id                 uuid                   NOT NULL,
    revision_no                    bigint                 NOT NULL CHECK (revision_no > 0),
    source_notice_order            text                   NULL,
    unified_notice_no              text                   NULL,
    business_division_name         text                   NULL,
    notice_title                   text                   NOT NULL CHECK (btrim(notice_title) <> ''),
    notice_published_at            timestamptz            NULL,
    schema_version                 text                   NOT NULL CHECK (btrim(schema_version) <> ''),
    structure_version              text                   NOT NULL CHECK (btrim(structure_version) <> ''),
    input_hash                     text                   NOT NULL CHECK (btrim(input_hash) <> ''),
    canonical_hash                 text                   NOT NULL CHECK (btrim(canonical_hash) <> ''),
    canonical_payload              jsonb                  NOT NULL CHECK (jsonb_typeof(canonical_payload) = 'object'),
    input_source_refs_json         jsonb                  NOT NULL CHECK (jsonb_typeof(input_source_refs_json) = 'array'),
    quality_state_json             jsonb                  NOT NULL
        CHECK (jsonb_typeof(quality_state_json) = 'object')
        CHECK (fn_check_quality_state_json(quality_state_json) IS TRUE),
    overall_status                 d_overall_status       NOT NULL,
    current_transition_seq         bigint                 NOT NULL CHECK (current_transition_seq > 0),
    history_completeness           d_history_completeness NOT NULL,
    revision_status                d_revision_status      NOT NULL,
    finalized_at                   timestamptz            NULL,
    updated_at                     timestamptz            NOT NULL DEFAULT CURRENT_TIMESTAMP,
    parent_opportunity_revision_id uuid                   NULL,
    CONSTRAINT pk_opportunity_revision PRIMARY KEY (id),
    UNIQUE (opportunity_id, revision_no),
    UNIQUE NULLS NOT DISTINCT (opportunity_id, source_notice_order, input_hash, structure_version),
    CHECK (parent_opportunity_revision_id IS NULL OR parent_opportunity_revision_id <> id),
    CHECK (revision_status <> 'FINALIZED' OR finalized_at IS NOT NULL),
    CHECK (source_notice_order IS NULL OR btrim(source_notice_order) <> '')
);

CREATE INDEX ix_opp_rev_parent
    ON opportunity_revision (parent_opportunity_revision_id) WHERE parent_opportunity_revision_id IS NOT NULL;
CREATE INDEX ix_opp_rev_overall
    ON opportunity_revision (overall_status, revision_status);
CREATE INDEX ix_opp_rev_published_at
    ON opportunity_revision (notice_published_at DESC);
CREATE INDEX ix_opp_rev_finalized_latest
    ON opportunity_revision (opportunity_id, revision_no DESC) WHERE revision_status = 'FINALIZED';

CREATE TRIGGER tg_touch_updated_at
    BEFORE UPDATE
    ON opportunity_revision
    FOR EACH ROW
EXECUTE FUNCTION fn_touch_updated_at();

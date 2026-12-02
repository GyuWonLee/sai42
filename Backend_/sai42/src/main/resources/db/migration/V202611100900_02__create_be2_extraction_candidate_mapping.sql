-- BE2 187 — 1단계 추출 후보 ↔ 채택 고정 ID 대응 저장 (BE3 은찬님 11-09 A안 확정, BE3 !314 포트 기본 메서드)
--
-- - 키: (공고 버전, 추출 체크섬, 채택 묶음, 포인터 세대). 같은 키는 한 행만 두고 처음 계산한 값을 그대로 돌려준다
--   (포트 계약 "같은 입력이면 같은 값", approved_at 고정).
-- - mapping_status
--     APPROVED        후보 전부·채택 과업 전부가 대응됨. approval_source(AUTO_MATCH·REVIEWED)와 approved_at이 있다.
--     PENDING_REVIEW  하나라도 남음. 포트는 empty(승인 대기)를 돌려주고, 이 행이 사람 검토(REVIEWED) 대기 목록이다.
-- - matcher_version은 계산 규칙 버전(candidate-matcher/v1). match_rules는 후보별 맞춘 규칙(EVIDENCE_013·EXACT_TEXT·TITLE_EXACT),
--   unmatched는 남은 후보별 사유 코드, unmatched_tasks는 대응되지 않은 채택 과업(S3 대표 011) id 배열.
-- - candidate_ids {candidateId: 고정 id}, citation_spans {candidateId: [{documentId, page, location, spanId, order}]}는
--   BE3 CandidateMapping과 같은 모양이다.

CREATE DOMAIN d_extraction_candidate_mapping_status AS text
    CHECK (VALUE IN ('APPROVED', 'PENDING_REVIEW'));
CREATE DOMAIN d_extraction_candidate_approval_source AS text
    CHECK (VALUE IN ('AUTO_MATCH', 'REVIEWED'));

CREATE TABLE extraction_candidate_mapping (
    id                      uuid                                   NOT NULL,
    created_at              timestamptz                            NOT NULL DEFAULT CURRENT_TIMESTAMP,
    opportunity_revision_id uuid                                   NOT NULL,
    extraction_checksum     text                                   NOT NULL CHECK (btrim(extraction_checksum) <> ''),
    adoption_bundle_id      uuid                                   NOT NULL,
    pointer_seq             bigint                                 NOT NULL CHECK (pointer_seq >= 1),
    matcher_version         text                                   NOT NULL CHECK (btrim(matcher_version) <> ''),
    mapping_status          d_extraction_candidate_mapping_status  NOT NULL,
    approval_source         d_extraction_candidate_approval_source NULL,
    approved_at             timestamptz                            NULL,
    candidate_ids           jsonb                                  NOT NULL CHECK (jsonb_typeof(candidate_ids) = 'object'),
    citation_spans          jsonb                                  NOT NULL CHECK (jsonb_typeof(citation_spans) = 'object'),
    match_rules             jsonb                                  NOT NULL CHECK (jsonb_typeof(match_rules) = 'object'),
    unmatched               jsonb                                  NOT NULL CHECK (jsonb_typeof(unmatched) = 'object'),
    unmatched_tasks         jsonb                                  NOT NULL CHECK (jsonb_typeof(unmatched_tasks) = 'array'),
    CONSTRAINT pk_extraction_candidate_mapping PRIMARY KEY (id),
    CONSTRAINT uq_extraction_candidate_mapping_key
        UNIQUE (opportunity_revision_id, extraction_checksum, adoption_bundle_id, pointer_seq),
    CONSTRAINT ck_extraction_candidate_mapping_approved CHECK (
        (mapping_status = 'APPROVED') = (approval_source IS NOT NULL AND approved_at IS NOT NULL)),
    CONSTRAINT ck_extraction_candidate_mapping_complete CHECK (
        mapping_status <> 'APPROVED'
        OR (candidate_ids <> '{}'::jsonb AND unmatched = '{}'::jsonb AND unmatched_tasks = '[]'::jsonb)),
    CONSTRAINT fk_extraction_candidate_mapping_revision FOREIGN KEY (opportunity_revision_id)
        REFERENCES opportunity_revision (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_extraction_candidate_mapping_bundle FOREIGN KEY (adoption_bundle_id, opportunity_revision_id)
        REFERENCES notice_adoption_bundle (id, opportunity_revision_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);

CREATE INDEX ix_extraction_candidate_mapping_pending ON extraction_candidate_mapping (created_at)
    WHERE mapping_status = 'PENDING_REVIEW';
CREATE INDEX ix_extraction_candidate_mapping_bundle ON extraction_candidate_mapping (adoption_bundle_id);

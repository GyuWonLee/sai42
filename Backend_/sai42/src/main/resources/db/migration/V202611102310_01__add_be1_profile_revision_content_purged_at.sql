-- 053 확정본 내용을 비운 시각. 마지막 회원이 떠난 기업을 정리할 때 지난 기업 공유(COMPANY_SHARED) 확정본의 내용을 비우고 채운다.
-- 값이 있는 확정본은 없는 것으로 본다: 확정본을 읽는 쪽(프로필 조회, 재확정 비교, BE3 분석 입력 고정)은 content_purged_at IS NULL만 고른다.
ALTER TABLE company_profile_revisions ADD COLUMN content_purged_at timestamptz NULL;

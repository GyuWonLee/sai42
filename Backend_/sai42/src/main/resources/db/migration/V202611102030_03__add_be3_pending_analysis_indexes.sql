-- BE3 §15(FE 11-10): 추천 목록(8.1) analysisState의 회사 단위 대기·실행 수 집계용 부분 색인.
-- FE가 "추천 준비 중"일 때 20초마다 8.1을 다시 부른다. 기존 색인으로는 회사의 모든 이력 항목(ix_aji_latest)을 훑거나
-- 플랫폼 전체의 대기 항목(ix_aji_queue)을 훑게 된다. 대기·실행 중인 행만 담는 작은 색인으로 회사 범위를 바로 찾는다.
-- 표 변경·함수 변경·권한 변경은 없다.

CREATE INDEX ix_aji_company_pending ON analysis_job_items (company_id, data_basis, item_status)
    WHERE item_status IN ('QUEUED', 'PROCESSING');

CREATE INDEX ix_analysis_jobs_company_pending ON analysis_jobs (company_id, data_basis)
    WHERE job_status IN ('QUEUED', 'PROCESSING');

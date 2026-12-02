-- 서버 권한 스크립트 반영 뒤 검증 조회: 기존 20개 검사와 BE2 보호 표 6개·006 extraction_status를 확인한다.
--
-- 언제: 최신 backend의 infra/prod/after-migration-grants.sql·Migrate.java 전체를 서버 고정본에 반영하고, 다음 배포
--       (migration_and_grants 단계)가 끝난 뒤.
-- 무엇: 앱 역할(sai42_app)의 실제 권한이 기대와 같은지. BE1 GMS 장부·159 권한·잠금 함수 반영분에 더해
--       BE2 함수 전용 보호 표 6개(after-migration-grants.sql be2_function_only_tables 중 159·163 외)와 006 document.extraction_status
--       (운영 점검에서 앱 역할로 직접 쓸 수 있었던 항목, BE3 요청). 표 단위와 컬럼 단위 권한을 모두 본다.
-- 어떻게: 아무 계정으로나 실행해도 된다(has_*_privilege가 역할 이름을 받는다). 읽기 전용이며 아무것도 바꾸지 않는다.
-- 판정: 마지막 열 ok가 모두 true면 통과. 하나라도 false면 그 줄의 check를 알려 주세요.
-- 참고: 모두 true여도 실행기는 켜기 전에 앱이 스스로 한 번 더 확인한다(NoticeStructuringCallStore.writable()). 권한이 빠져
--       있으면 실행기를 켜도 새 시도를 시작하지 않는다(시도 횟수는 소진되지 않음).

WITH expected(check_name, actual, want) AS (
    VALUES
    -- 159 구조화 호출 기록: 조회만, 직접 쓰기 불가
    ('159 notice_structuring_call SELECT',  has_table_privilege('sai42_app', 'public.notice_structuring_call', 'SELECT'), true),
    ('159 notice_structuring_call INSERT',  has_table_privilege('sai42_app', 'public.notice_structuring_call', 'INSERT'), false),
    ('159 notice_structuring_call UPDATE',  has_table_privilege('sai42_app', 'public.notice_structuring_call', 'UPDATE'), false),
    ('159 notice_structuring_call DELETE',  has_table_privilege('sai42_app', 'public.notice_structuring_call', 'DELETE'), false),
    -- 163 재시도 승인: 조회만, 직접 쓰기 불가
    ('163 notice_structuring_retry_approval SELECT', has_table_privilege('sai42_app', 'public.notice_structuring_retry_approval', 'SELECT'), true),
    ('163 notice_structuring_retry_approval INSERT', has_table_privilege('sai42_app', 'public.notice_structuring_retry_approval', 'INSERT'), false),
    ('163 notice_structuring_retry_approval UPDATE', has_table_privilege('sai42_app', 'public.notice_structuring_retry_approval', 'UPDATE'), false),
    ('163 notice_structuring_retry_approval DELETE', has_table_privilege('sai42_app', 'public.notice_structuring_retry_approval', 'DELETE'), false),
    -- 159 기록 함수 6개: 실행 가능(실행기가 쓰는 경로)
    ('159 fn prepare 실행', has_function_privilege('sai42_app',
        'public.fn_be2_prepare_structuring_call(uuid,uuid,text,text,text,text,bytea,text,integer,integer)', 'EXECUTE'), true),
    ('159 fn mark_sending 실행', has_function_privilege('sai42_app', 'public.fn_be2_mark_structuring_call_sending(uuid,uuid)', 'EXECUTE'), true),
    ('159 fn close_not_sent 실행', has_function_privilege('sai42_app', 'public.fn_be2_close_structuring_call_not_sent(uuid,uuid,text)', 'EXECUTE'), true),
    ('159 fn record_result 실행', has_function_privilege('sai42_app',
        'public.fn_be2_record_structuring_call_result(uuid,uuid,text,integer,bytea,bigint,boolean,text,text,boolean,text,text,integer,integer)',
        'EXECUTE'), true),
    ('159 fn reclaim 실행', has_function_privilege('sai42_app', 'public.fn_be2_reclaim_structuring_attempt(uuid)', 'EXECUTE'), true),
    ('159 fn purge_bodies 실행', has_function_privilege('sai42_app', 'public.fn_be2_purge_structuring_call_bodies(timestamptz)', 'EXECUTE'), true),
    -- 소유자 전용 함수: 앱 실행 불가
    ('163 fn approve_retry 실행 불가', has_function_privilege('sai42_app', 'public.fn_be2_approve_structuring_retry(uuid,uuid,text)', 'EXECUTE'), false),
    ('159 fn lock_run 실행 불가', has_function_privilege('sai42_app', 'public.fn_be2_lock_structuring_run(uuid,uuid)', 'EXECUTE'), false),
    -- BE2 함수 전용 보호 표 6개: 조회만, 표·컬럼 단위 직접 쓰기 불가(쓰기는 SECURITY DEFINER 함수로만)
    ('013 entity_evidence SELECT', has_table_privilege('sai42_app', 'public.entity_evidence', 'SELECT'), true),
    ('013 entity_evidence INSERT', has_table_privilege('sai42_app', 'public.entity_evidence', 'INSERT'), false),
    ('013 entity_evidence UPDATE', has_table_privilege('sai42_app', 'public.entity_evidence', 'UPDATE'), false),
    ('013 entity_evidence DELETE', has_table_privilege('sai42_app', 'public.entity_evidence', 'DELETE'), false),
    ('013 entity_evidence TRUNCATE', has_table_privilege('sai42_app', 'public.entity_evidence', 'TRUNCATE'), false),
    ('013 entity_evidence 컬럼 INSERT', has_any_column_privilege('sai42_app', 'public.entity_evidence', 'INSERT'), false),
    ('013 entity_evidence 컬럼 UPDATE', has_any_column_privilege('sai42_app', 'public.entity_evidence', 'UPDATE'), false),
    ('P notice_document_parse_result SELECT', has_table_privilege('sai42_app', 'public.notice_document_parse_result', 'SELECT'), true),
    ('P notice_document_parse_result INSERT', has_table_privilege('sai42_app', 'public.notice_document_parse_result', 'INSERT'), false),
    ('P notice_document_parse_result UPDATE', has_table_privilege('sai42_app', 'public.notice_document_parse_result', 'UPDATE'), false),
    ('P notice_document_parse_result DELETE', has_table_privilege('sai42_app', 'public.notice_document_parse_result', 'DELETE'), false),
    ('P notice_document_parse_result TRUNCATE', has_table_privilege('sai42_app', 'public.notice_document_parse_result', 'TRUNCATE'), false),
    ('P notice_document_parse_result 컬럼 INSERT', has_any_column_privilege('sai42_app', 'public.notice_document_parse_result', 'INSERT'), false),
    ('P notice_document_parse_result 컬럼 UPDATE', has_any_column_privilege('sai42_app', 'public.notice_document_parse_result', 'UPDATE'), false),
    ('P 본문 notice_document_parse_body SELECT', has_table_privilege('sai42_app', 'public.notice_document_parse_body', 'SELECT'), true),
    ('P 본문 notice_document_parse_body INSERT', has_table_privilege('sai42_app', 'public.notice_document_parse_body', 'INSERT'), false),
    ('P 본문 notice_document_parse_body UPDATE', has_table_privilege('sai42_app', 'public.notice_document_parse_body', 'UPDATE'), false),
    ('P 본문 notice_document_parse_body DELETE', has_table_privilege('sai42_app', 'public.notice_document_parse_body', 'DELETE'), false),
    ('P 본문 notice_document_parse_body TRUNCATE', has_table_privilege('sai42_app', 'public.notice_document_parse_body', 'TRUNCATE'), false),
    ('P 본문 notice_document_parse_body 컬럼 INSERT', has_any_column_privilege('sai42_app', 'public.notice_document_parse_body', 'INSERT'), false),
    ('P 본문 notice_document_parse_body 컬럼 UPDATE', has_any_column_privilege('sai42_app', 'public.notice_document_parse_body', 'UPDATE'), false),
    ('P 블록 notice_parse_block SELECT', has_table_privilege('sai42_app', 'public.notice_parse_block', 'SELECT'), true),
    ('P 블록 notice_parse_block INSERT', has_table_privilege('sai42_app', 'public.notice_parse_block', 'INSERT'), false),
    ('P 블록 notice_parse_block UPDATE', has_table_privilege('sai42_app', 'public.notice_parse_block', 'UPDATE'), false),
    ('P 블록 notice_parse_block DELETE', has_table_privilege('sai42_app', 'public.notice_parse_block', 'DELETE'), false),
    ('P 블록 notice_parse_block TRUNCATE', has_table_privilege('sai42_app', 'public.notice_parse_block', 'TRUNCATE'), false),
    ('P 블록 notice_parse_block 컬럼 INSERT', has_any_column_privilege('sai42_app', 'public.notice_parse_block', 'INSERT'), false),
    ('P 블록 notice_parse_block 컬럼 UPDATE', has_any_column_privilege('sai42_app', 'public.notice_parse_block', 'UPDATE'), false),
    ('현재 P notice_document_current_parse SELECT', has_table_privilege('sai42_app', 'public.notice_document_current_parse', 'SELECT'), true),
    ('현재 P notice_document_current_parse INSERT', has_table_privilege('sai42_app', 'public.notice_document_current_parse', 'INSERT'), false),
    ('현재 P notice_document_current_parse UPDATE', has_table_privilege('sai42_app', 'public.notice_document_current_parse', 'UPDATE'), false),
    ('현재 P notice_document_current_parse DELETE', has_table_privilege('sai42_app', 'public.notice_document_current_parse', 'DELETE'), false),
    ('현재 P notice_document_current_parse TRUNCATE', has_table_privilege('sai42_app', 'public.notice_document_current_parse', 'TRUNCATE'), false),
    ('현재 P notice_document_current_parse 컬럼 INSERT', has_any_column_privilege('sai42_app', 'public.notice_document_current_parse', 'INSERT'), false),
    ('현재 P notice_document_current_parse 컬럼 UPDATE', has_any_column_privilege('sai42_app', 'public.notice_document_current_parse', 'UPDATE'), false),
    ('009 evidence_span SELECT', has_table_privilege('sai42_app', 'public.evidence_span', 'SELECT'), true),
    ('009 evidence_span INSERT', has_table_privilege('sai42_app', 'public.evidence_span', 'INSERT'), false),
    ('009 evidence_span UPDATE', has_table_privilege('sai42_app', 'public.evidence_span', 'UPDATE'), false),
    ('009 evidence_span DELETE', has_table_privilege('sai42_app', 'public.evidence_span', 'DELETE'), false),
    ('009 evidence_span TRUNCATE', has_table_privilege('sai42_app', 'public.evidence_span', 'TRUNCATE'), false),
    ('009 evidence_span 컬럼 INSERT', has_any_column_privilege('sai42_app', 'public.evidence_span', 'INSERT'), false),
    ('009 evidence_span 컬럼 UPDATE', has_any_column_privilege('sai42_app', 'public.evidence_span', 'UPDATE'), false),
    -- BE2 보호 표 쓰기 함수: 실행 가능
    ('013 fn store_entity_evidence 실행', has_function_privilege('sai42_app', 'public.fn_be2_store_entity_evidence(uuid,jsonb)', 'EXECUTE'), true),
    ('R fn seal_result_set(3인자) 실행', has_function_privilege('sai42_app', 'public.fn_be2_seal_result_set(uuid,text,text)', 'EXECUTE'), true),
    ('P fn store_parse_result 실행', has_function_privilege('sai42_app', 'public.fn_be2_store_parse_result(uuid,jsonb,jsonb,text)', 'EXECUTE'), true),
    ('P fn apply_parse_selection 실행', has_function_privilege('sai42_app', 'public.fn_be2_apply_parse_selection(uuid,uuid)', 'EXECUTE'), true),
    ('P fn record_parse_outcome 실행', has_function_privilege('sai42_app', 'public.fn_be2_record_parse_outcome(uuid,uuid,text)', 'EXECUTE'), true),
    ('009 fn set_evidence_availability 실행', has_function_privilege('sai42_app', 'public.fn_be2_set_evidence_availability(uuid,text,text)', 'EXECUTE'), true),
    -- 006 문서: extraction_status만 직접 수정할 수 없다(현재 파싱 선택·결과 기록 함수만 변경). 다른 칸의 수정 권한은 유지한다.
    ('006 document.extraction_status UPDATE 불가', has_column_privilege('sai42_app', 'public.document', 'extraction_status', 'UPDATE'), false),
    ('006 document 표 단위 UPDATE 불가', has_table_privilege('sai42_app', 'public.document', 'UPDATE'), false),
    ('006 document.download_status UPDATE 가능', has_column_privilege('sai42_app', 'public.document', 'download_status', 'UPDATE'), true),
    ('006 document SELECT', has_table_privilege('sai42_app', 'public.document', 'SELECT'), true),
    -- BE1 161 GMS 사용량 기록: 조회·추가만
    ('161 be1_gms_usage_events SELECT', has_table_privilege('sai42_app', 'public.be1_gms_usage_events', 'SELECT'), true),
    ('161 be1_gms_usage_events INSERT', has_table_privilege('sai42_app', 'public.be1_gms_usage_events', 'INSERT'), true),
    ('161 be1_gms_usage_events UPDATE', has_table_privilege('sai42_app', 'public.be1_gms_usage_events', 'UPDATE'), false),
    ('161 be1_gms_usage_events DELETE', has_table_privilege('sai42_app', 'public.be1_gms_usage_events', 'DELETE'), false)
)
SELECT check_name, actual, want, actual = want AS ok
FROM expected
WHERE actual IS DISTINCT FROM want
ORDER BY check_name;

-- 테스트 전용 관심 분야 코드. 운영 코드표 v1(db/migration V202611031500_02)도 함께 들어간다(코드 TEST_ 접두어로 구분).
-- TEST_AI·TEST_DATA·TEST_INDUSTRY는 그룹, TEST_AI_VISION은 TEST_AI 아래 세부다.
INSERT INTO business_fields (id, field_code, field_name, description, is_active, display_order, parent_field_id,
                             field_kind)
VALUES ('00000000-0000-4000-8000-0000000000f1', 'TEST_AI', '테스트 AI', '테스트 전용', true, 1, NULL, 'TECH'),
       ('00000000-0000-4000-8000-0000000000f2', 'TEST_DATA', '테스트 데이터', '테스트 전용', true, 2, NULL, 'TECH'),
       ('00000000-0000-4000-8000-0000000000f3', 'TEST_INACTIVE', '테스트 비활성', '테스트 전용', false, 3, NULL, 'TECH'),
       ('00000000-0000-4000-8000-0000000000f4', 'TEST_AI_VISION', '테스트 AI 비전', '테스트 전용', true, 4,
        '00000000-0000-4000-8000-0000000000f1', 'TECH'),
       ('00000000-0000-4000-8000-0000000000f5', 'TEST_INDUSTRY', '테스트 산업', '테스트 전용', true, 5, NULL, 'INDUSTRY');

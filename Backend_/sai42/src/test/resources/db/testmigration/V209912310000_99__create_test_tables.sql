-- 테스트 전용 테이블. 운영 마이그레이션(db/migration)에는 포함되지 않는다.

-- 엔티티 기반 클래스 검증용
CREATE TABLE test_base_entity
(
    id         uuid        NOT NULL PRIMARY KEY,
    name       text        NOT NULL,
    status     d_call_status NOT NULL DEFAULT 'IN_PROGRESS',
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);

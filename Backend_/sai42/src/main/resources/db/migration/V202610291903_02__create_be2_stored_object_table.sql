-- 007 stored_object — 공고 첨부 원본 파일(ERD v4 6.1 2단계)
--
-- 기준: 통합 ERD 최종 v4(2026-10-28 개정본) 007 + ERD 담당(BE3) 동의 변경(2026-10-28, ERD 반영 전).
-- - mime_type은 원천 Content-Type을 그대로 보존하는 text다. ERD의 d_stored_object_mime_type 사전은 폐기하므로 만들지 않는다.
--   신뢰 판정에 쓰지 않으며 원천 값이 사전 밖이어도 저장을 거절하지 않는다.
-- - storage_status는 공통 d_file_storage_status(V202610281700_00)를 재사용한다.
-- - 서버가 판정하는 file_format 컬럼은 사전(공용 d_file_format 또는 007 전용) 결정 뒤 새 마이그레이션으로 추가한다.
--   판정 불가 파일도 원본은 보존해야 하므로 그때 "STORED이면 file_format NOT NULL" CHECK는 두지 않는다.
-- - 007을 참조하는 FK(006·022 → 007)는 해당 테이블을 만들 때 등록한다.
-- - id는 앱이 발급한다(DEFAULT 없음).

CREATE TABLE stored_object (
    id              uuid                  NOT NULL,
    created_at      timestamptz           NOT NULL DEFAULT CURRENT_TIMESTAMP,
    storage_uri     text                  NULL,
    content_hash    text                  NOT NULL CHECK (btrim(content_hash) <> ''),
    hash_algorithm  text                  NOT NULL CHECK (btrim(hash_algorithm) <> ''),
    byte_size       bigint                NOT NULL CHECK (byte_size >= 0),
    mime_type       text                  NULL,
    storage_status  d_file_storage_status NOT NULL,
    retention_class text                  NOT NULL CHECK (btrim(retention_class) <> ''),
    expires_at      timestamptz           NULL,
    deleted_at      timestamptz           NULL,
    deletion_reason text                  NULL,
    updated_at      timestamptz           NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_stored_object PRIMARY KEY (id)
);

CREATE TRIGGER tg_touch_updated_at
    BEFORE UPDATE
    ON stored_object
    FOR EACH ROW
EXECUTE FUNCTION fn_touch_updated_at();

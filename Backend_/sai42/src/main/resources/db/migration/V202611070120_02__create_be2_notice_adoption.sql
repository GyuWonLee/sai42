-- DB-03 2부 M4 — 채택 구조: S1 입력 선정·S2 검토(입력·영역 채택, 세 증명)·S3 핵심 과업·S4 가중치·B 채택 묶음·H 포인터 이력·S0 현재 포인터
-- (B안 초안 2.4~2.7, BE3 은찬님 11-06 확정 B3·B5·B7)
--
-- - S1~S4·B·H는 만든 뒤 바꾸거나 지울 수 없다(DB 트리거). 같은 내용은 content_hash로 재사용한다(서비스).
-- - S0는 버전당 1행, 유일하게 UPDATE되는 행: 최초 pointer_seq 1, 이후 +1·다른 묶음만, 삭제(해제) 금지.
--   커밋 시 H 최신 행 = S0(지연 제약 트리거).
-- - R·S0는 ANNOUNCEMENT 003에만(B7). 신청 단위는 부모 S0를 따른다.
-- - 값 목록이 정해지지 않은 칸(requiredness·proof_kind·proof_status·disposition·weight_mode·task_readiness)은 text + 비어 있지 않음.
--   DB-05(세 증명·가중치) 값이 정해지면 DOMAIN으로 좁힌다.
-- - BE3 최종화 검증 함수 fn_be2_check_current_adoption: MATCHES / POINTER_ADVANCED / MISMATCH / NO_ADOPTION(허용값만 비교).

-- ---------------------------------------------------------------- S1
CREATE TABLE notice_input_selection (
    id                        uuid        NOT NULL,
    created_at                timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    opportunity_revision_id   uuid        NOT NULL,
    selection_no              bigint      NOT NULL CHECK (selection_no > 0),
    selection_policy_version  text        NOT NULL CHECK (btrim(selection_policy_version) <> ''),
    required_document_count   integer     NULL CHECK (required_document_count IS NULL OR required_document_count >= 0),
    undetermined_count        integer     NOT NULL CHECK (undetermined_count >= 0),
    schema_version            text        NOT NULL CHECK (btrim(schema_version) <> ''),
    content_hash              text        NOT NULL CHECK (btrim(content_hash) <> ''),
    normalized_content        jsonb       NOT NULL CHECK (jsonb_typeof(normalized_content) = 'object'),
    CONSTRAINT pk_notice_input_selection PRIMARY KEY (id),
    CONSTRAINT uq_notice_input_selection_id_revision UNIQUE (id, opportunity_revision_id),
    CONSTRAINT uq_notice_input_selection_no UNIQUE (opportunity_revision_id, selection_no),
    CONSTRAINT uq_notice_input_selection_content UNIQUE (opportunity_revision_id, content_hash),
    CONSTRAINT ck_notice_input_selection_count CHECK (required_document_count IS NOT NULL OR undetermined_count > 0),
    CONSTRAINT fk_notice_input_selection_revision FOREIGN KEY (opportunity_revision_id)
        REFERENCES opportunity_revision (id) ON DELETE RESTRICT ON UPDATE RESTRICT
);

CREATE TABLE notice_input_selection_item (
    input_selection_id   uuid  NOT NULL,
    input_key            text  NOT NULL CHECK (btrim(input_key) <> ''),
    input_kind           text  NOT NULL CHECK (btrim(input_kind) <> ''),
    content_fingerprint  text  NULL,
    -- REQUIRED / OPTIONAL / NOT_APPLICABLE / UNDETERMINED (후보)
    requiredness         text  NOT NULL CHECK (btrim(requiredness) <> ''),
    expected_areas_json  jsonb NOT NULL CHECK (jsonb_typeof(expected_areas_json) = 'array'),
    reason               text  NULL,
    evidence_refs_json   jsonb NULL CHECK (evidence_refs_json IS NULL OR jsonb_typeof(evidence_refs_json) = 'array'),
    CONSTRAINT pk_notice_input_selection_item PRIMARY KEY (input_selection_id, input_key),
    CONSTRAINT fk_notice_isi_selection FOREIGN KEY (input_selection_id)
        REFERENCES notice_input_selection (id) ON DELETE RESTRICT ON UPDATE RESTRICT
);

-- ---------------------------------------------------------------- S2
CREATE TABLE notice_review_snapshot (
    id                          uuid        NOT NULL,
    created_at                  timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    opportunity_revision_id     uuid        NOT NULL,
    review_no                   bigint      NOT NULL CHECK (review_no > 0),
    input_selection_id          uuid        NOT NULL,
    aggregation_policy_version  text        NOT NULL CHECK (btrim(aggregation_policy_version) <> ''),
    eligibility_area_complete   boolean     NOT NULL,
    mandatory_root_rule_count   integer     NULL CHECK (mandatory_root_rule_count IS NULL OR mandatory_root_rule_count >= 0),
    schema_version              text        NOT NULL CHECK (btrim(schema_version) <> ''),
    content_hash                text        NOT NULL CHECK (btrim(content_hash) <> ''),
    normalized_content          jsonb       NOT NULL CHECK (jsonb_typeof(normalized_content) = 'object'),
    CONSTRAINT pk_notice_review_snapshot PRIMARY KEY (id),
    CONSTRAINT uq_notice_review_snapshot_id_revision UNIQUE (id, opportunity_revision_id),
    CONSTRAINT uq_notice_review_snapshot_id_selection UNIQUE (id, input_selection_id),
    CONSTRAINT uq_notice_review_snapshot_no UNIQUE (opportunity_revision_id, review_no),
    CONSTRAINT uq_notice_review_snapshot_content UNIQUE (opportunity_revision_id, content_hash),
    CONSTRAINT ck_notice_review_snapshot_rules CHECK (eligibility_area_complete OR mandatory_root_rule_count IS NULL),
    CONSTRAINT fk_notice_review_snapshot_selection FOREIGN KEY (input_selection_id, opportunity_revision_id)
        REFERENCES notice_input_selection (id, opportunity_revision_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);

CREATE TABLE notice_review_input_adoption (
    review_snapshot_id   uuid NOT NULL,
    input_selection_id   uuid NOT NULL,
    input_key            text NOT NULL,
    result_set_id        uuid NOT NULL,
    CONSTRAINT pk_notice_review_input_adoption PRIMARY KEY (review_snapshot_id, input_key),
    CONSTRAINT uq_notice_ria_with_set UNIQUE (review_snapshot_id, input_key, result_set_id),
    CONSTRAINT fk_notice_ria_snapshot FOREIGN KEY (review_snapshot_id, input_selection_id)
        REFERENCES notice_review_snapshot (id, input_selection_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_notice_ria_expected FOREIGN KEY (input_selection_id, input_key)
        REFERENCES notice_input_selection_item (input_selection_id, input_key) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_notice_ria_result_input FOREIGN KEY (result_set_id, input_key)
        REFERENCES notice_result_set_input (result_set_id, input_key) ON DELETE RESTRICT ON UPDATE RESTRICT
);

CREATE TABLE notice_review_area_adoption (
    review_snapshot_id   uuid NOT NULL,
    input_key            text NOT NULL,
    area                 text NOT NULL,
    result_set_id        uuid NOT NULL,
    CONSTRAINT pk_notice_review_area_adoption PRIMARY KEY (review_snapshot_id, input_key, area),
    -- 한 입력의 모든 영역은 S2i가 정한 같은 R(영역 혼합 금지)
    CONSTRAINT fk_notice_raa_input FOREIGN KEY (review_snapshot_id, input_key, result_set_id)
        REFERENCES notice_review_input_adoption (review_snapshot_id, input_key, result_set_id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_notice_raa_area FOREIGN KEY (result_set_id, area)
        REFERENCES notice_result_set_area (result_set_id, area) ON DELETE RESTRICT ON UPDATE RESTRICT
);

CREATE TABLE notice_review_proof (
    review_snapshot_id  uuid  NOT NULL,
    -- ELIGIBILITY_REVIEW_COMPLETE / REQUIRED_INPUTS_COMPLETE / APPLICATION_SCOPE_VERIFIED (후보, DB-05)
    proof_kind          text  NOT NULL CHECK (btrim(proof_kind) <> ''),
    proof_status        text  NOT NULL CHECK (btrim(proof_status) <> ''),
    proof_json          jsonb NOT NULL CHECK (jsonb_typeof(proof_json) = 'object'),
    CONSTRAINT pk_notice_review_proof PRIMARY KEY (review_snapshot_id, proof_kind),
    CONSTRAINT fk_notice_review_proof_snapshot FOREIGN KEY (review_snapshot_id)
        REFERENCES notice_review_snapshot (id) ON DELETE RESTRICT ON UPDATE RESTRICT
);

-- ---------------------------------------------------------------- S3
CREATE TABLE notice_core_task_selection (
    id                            uuid        NOT NULL,
    created_at                    timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    opportunity_revision_id       uuid        NOT NULL,
    selection_no                  bigint      NOT NULL CHECK (selection_no > 0),
    review_snapshot_id            uuid        NOT NULL,
    task_selection_policy_version text        NOT NULL CHECK (btrim(task_selection_policy_version) <> ''),
    core_task_count               integer     NOT NULL CHECK (core_task_count >= 0),
    unresolved_count              integer     NOT NULL CHECK (unresolved_count >= 0),
    completion_proof_json         jsonb       NULL
        CHECK (completion_proof_json IS NULL OR jsonb_typeof(completion_proof_json) = 'object'),
    schema_version                text        NOT NULL CHECK (btrim(schema_version) <> ''),
    content_hash                  text        NOT NULL CHECK (btrim(content_hash) <> ''),
    normalized_content            jsonb       NOT NULL CHECK (jsonb_typeof(normalized_content) = 'object'),
    CONSTRAINT pk_notice_core_task_selection PRIMARY KEY (id),
    CONSTRAINT uq_notice_cts_id_revision UNIQUE (id, opportunity_revision_id),
    CONSTRAINT uq_notice_cts_id_review UNIQUE (id, review_snapshot_id),
    CONSTRAINT uq_notice_cts_no UNIQUE (opportunity_revision_id, selection_no),
    CONSTRAINT uq_notice_cts_content UNIQUE (opportunity_revision_id, content_hash),
    CONSTRAINT fk_notice_cts_review FOREIGN KEY (review_snapshot_id, opportunity_revision_id)
        REFERENCES notice_review_snapshot (id, opportunity_revision_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);

CREATE TABLE notice_core_task_selection_item (
    task_selection_id    uuid  NOT NULL,
    requirement_id       uuid  NOT NULL,
    result_set_id        uuid  NOT NULL,
    -- ADOPTED / EXCLUDED / MERGED (후보). B1: DELIVERABLE도 채택되면 S3에 포함
    disposition          text  NOT NULL CHECK (btrim(disposition) <> ''),
    core_task_key        text  NULL CHECK (core_task_key IS NULL OR btrim(core_task_key) <> ''),
    merged_into_key      text  NULL,
    reason               text  NULL,
    evidence_refs_json   jsonb NOT NULL CHECK (jsonb_typeof(evidence_refs_json) = 'array'),
    CONSTRAINT pk_notice_cts_item PRIMARY KEY (task_selection_id, requirement_id),
    CONSTRAINT uq_notice_cts_item_key UNIQUE (task_selection_id, core_task_key),
    CONSTRAINT fk_notice_cts_item_selection FOREIGN KEY (task_selection_id)
        REFERENCES notice_core_task_selection (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_notice_cts_item_requirement FOREIGN KEY (requirement_id, result_set_id)
        REFERENCES requirement (id, result_set_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);

-- ---------------------------------------------------------------- S4
CREATE TABLE notice_weight_package (
    id                       uuid        NOT NULL,
    created_at               timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    opportunity_revision_id  uuid        NOT NULL,
    package_no               bigint      NOT NULL CHECK (package_no > 0),
    task_selection_id        uuid        NOT NULL,
    weight_mode              text        NOT NULL CHECK (btrim(weight_mode) <> ''),
    weight_policy_version    text        NOT NULL CHECK (btrim(weight_policy_version) <> ''),
    schema_version           text        NOT NULL CHECK (btrim(schema_version) <> ''),
    content_hash             text        NOT NULL CHECK (btrim(content_hash) <> ''),
    normalized_content       jsonb       NOT NULL CHECK (jsonb_typeof(normalized_content) = 'object'),
    CONSTRAINT pk_notice_weight_package PRIMARY KEY (id),
    CONSTRAINT uq_notice_wp_id_revision UNIQUE (id, opportunity_revision_id),
    CONSTRAINT uq_notice_wp_id_selection UNIQUE (id, task_selection_id),
    CONSTRAINT uq_notice_wp_no UNIQUE (opportunity_revision_id, package_no),
    CONSTRAINT uq_notice_wp_content UNIQUE (opportunity_revision_id, content_hash),
    CONSTRAINT fk_notice_wp_selection FOREIGN KEY (task_selection_id, opportunity_revision_id)
        REFERENCES notice_core_task_selection (id, opportunity_revision_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);

CREATE TABLE notice_weight_package_item (
    weight_package_id   uuid           NOT NULL,
    task_selection_id   uuid           NOT NULL,
    core_task_key       text           NOT NULL,
    weight_text         text           NOT NULL CHECK (weight_text ~ '^(0|[1-9][0-9]{0,7})(\.[0-9]{0,3}[1-9])?$'),
    weight              numeric(12, 4) NOT NULL CHECK (weight >= 0),
    source_value        text           NULL,
    source_unit         text           NULL,
    source_refs_json    jsonb          NOT NULL CHECK (jsonb_typeof(source_refs_json) = 'array'),
    CONSTRAINT pk_notice_wp_item PRIMARY KEY (weight_package_id, core_task_key),
    CONSTRAINT ck_notice_wp_item_exact CHECK (weight = weight_text::numeric),
    CONSTRAINT fk_notice_wp_item_package FOREIGN KEY (weight_package_id, task_selection_id)
        REFERENCES notice_weight_package (id, task_selection_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_notice_wp_item_task FOREIGN KEY (task_selection_id, core_task_key)
        REFERENCES notice_core_task_selection_item (task_selection_id, core_task_key) ON DELETE RESTRICT ON UPDATE RESTRICT
);

-- ---------------------------------------------------------------- B·H·S0
CREATE TABLE notice_adoption_bundle (
    id                       uuid        NOT NULL,
    created_at               timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    opportunity_revision_id  uuid        NOT NULL,
    review_snapshot_id       uuid        NOT NULL,
    task_selection_id        uuid        NULL,
    weight_package_id        uuid        NULL,
    -- READY / NO_CORE_TASKS / TASK_INPUT_NOT_READY / WEIGHT_NOT_READY (후보)
    task_readiness           text        NOT NULL CHECK (btrim(task_readiness) <> ''),
    schema_version           text        NOT NULL CHECK (btrim(schema_version) <> ''),
    content_hash             text        NOT NULL CHECK (btrim(content_hash) <> ''),
    normalized_content       jsonb       NOT NULL CHECK (jsonb_typeof(normalized_content) = 'object'),
    CONSTRAINT pk_notice_adoption_bundle PRIMARY KEY (id),
    CONSTRAINT uq_notice_ab_id_revision UNIQUE (id, opportunity_revision_id),
    CONSTRAINT uq_notice_ab_members UNIQUE NULLS NOT DISTINCT
        (opportunity_revision_id, review_snapshot_id, task_selection_id, weight_package_id),
    CONSTRAINT uq_notice_ab_content UNIQUE (opportunity_revision_id, content_hash),
    CONSTRAINT ck_notice_ab_lineage CHECK (weight_package_id IS NULL OR task_selection_id IS NOT NULL),
    CONSTRAINT fk_notice_ab_review FOREIGN KEY (review_snapshot_id, opportunity_revision_id)
        REFERENCES notice_review_snapshot (id, opportunity_revision_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_notice_ab_task FOREIGN KEY (task_selection_id, review_snapshot_id)
        REFERENCES notice_core_task_selection (id, review_snapshot_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_notice_ab_weight FOREIGN KEY (weight_package_id, task_selection_id)
        REFERENCES notice_weight_package (id, task_selection_id) ON DELETE RESTRICT ON UPDATE RESTRICT
);

CREATE TABLE notice_adoption_pointer_history (
    opportunity_revision_id      uuid         NOT NULL,
    pointer_seq                  bigint       NOT NULL CHECK (pointer_seq > 0),
    adoption_bundle_id           uuid         NOT NULL,
    previous_pointer_seq         bigint       GENERATED ALWAYS AS (NULLIF(pointer_seq - 1, 0)) STORED,
    previous_adoption_bundle_id  uuid         NULL,
    adopted_at                   timestamptz  NOT NULL,
    actor_type                   d_actor_type NOT NULL,
    actor_ref                    text         NOT NULL CHECK (btrim(actor_ref) <> ''),
    reason_code                  text         NOT NULL CHECK (btrim(reason_code) <> ''),
    CONSTRAINT pk_notice_aph PRIMARY KEY (opportunity_revision_id, pointer_seq),
    CONSTRAINT uq_notice_aph_with_bundle UNIQUE (opportunity_revision_id, pointer_seq, adoption_bundle_id),
    -- 최초(1)만 이전 묶음 없음, 그 뒤는 반드시 다른 묶음
    CONSTRAINT ck_notice_aph_first CHECK ((pointer_seq = 1) = (previous_adoption_bundle_id IS NULL)),
    CONSTRAINT ck_notice_aph_changed CHECK (previous_adoption_bundle_id IS NULL
        OR previous_adoption_bundle_id <> adoption_bundle_id),
    CONSTRAINT fk_notice_aph_bundle FOREIGN KEY (adoption_bundle_id, opportunity_revision_id)
        REFERENCES notice_adoption_bundle (id, opportunity_revision_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    -- 빈틈 없는 사슬: seq N의 이전 = (N-1, 그때 묶음)
    CONSTRAINT fk_notice_aph_previous FOREIGN KEY (opportunity_revision_id, previous_pointer_seq,
        previous_adoption_bundle_id)
        REFERENCES notice_adoption_pointer_history (opportunity_revision_id, pointer_seq, adoption_bundle_id)
        ON DELETE RESTRICT ON UPDATE RESTRICT
);

CREATE TABLE notice_adoption_pointer (
    opportunity_revision_id  uuid        NOT NULL,
    adoption_bundle_id       uuid        NOT NULL,
    pointer_seq              bigint      NOT NULL CHECK (pointer_seq > 0),
    updated_at               timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_notice_adoption_pointer PRIMARY KEY (opportunity_revision_id),
    CONSTRAINT fk_notice_ap_revision FOREIGN KEY (opportunity_revision_id)
        REFERENCES opportunity_revision (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_notice_ap_history FOREIGN KEY (opportunity_revision_id, pointer_seq, adoption_bundle_id)
        REFERENCES notice_adoption_pointer_history (opportunity_revision_id, pointer_seq, adoption_bundle_id)
        ON DELETE RESTRICT ON UPDATE RESTRICT
);

-- ---------------------------------------------------------------- 불변성·포인터 규칙
CREATE FUNCTION fn_be2_reject_mutation() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
BEGIN
    RAISE EXCEPTION '% 행은 만든 뒤 바꾸거나 지울 수 없습니다(%)', TG_TABLE_NAME, TG_OP USING ERRCODE = '55000';
END $$;

DO $$
DECLARE
    v_table text;
BEGIN
    FOREACH v_table IN ARRAY ARRAY['notice_input_selection', 'notice_input_selection_item', 'notice_review_snapshot',
        'notice_review_input_adoption', 'notice_review_area_adoption', 'notice_review_proof',
        'notice_core_task_selection', 'notice_core_task_selection_item', 'notice_weight_package',
        'notice_weight_package_item', 'notice_adoption_bundle', 'notice_adoption_pointer_history'] LOOP
        EXECUTE format('CREATE TRIGGER tg_be2_%s_immutable BEFORE UPDATE OR DELETE ON %I '
            || 'FOR EACH ROW EXECUTE FUNCTION fn_be2_reject_mutation()', v_table, v_table);
    END LOOP;
END $$;

-- S2i가 가리키는 R은 봉인(SEALED)된 것만
CREATE FUNCTION fn_be2_review_input_sealed_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM notice_result_set WHERE id = NEW.result_set_id AND set_status = 'SEALED') THEN
        RAISE EXCEPTION '검토가 채택하는 결과 세트 %는 봉인돼 있어야 합니다', NEW.result_set_id USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER tg_be2_review_input_sealed BEFORE INSERT ON notice_review_input_adoption
    FOR EACH ROW EXECUTE FUNCTION fn_be2_review_input_sealed_guard();

-- S0: 최초 1, 이후 +1·다른 묶음만, 삭제 금지(B5·초안 2.7 (4))
CREATE FUNCTION fn_be2_adoption_pointer_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION '채택 포인터는 해제할 수 없습니다' USING ERRCODE = '55000';
    ELSIF TG_OP = 'INSERT' THEN
        IF NEW.pointer_seq <> 1 THEN
            RAISE EXCEPTION '첫 pointerSeq는 1이어야 합니다' USING ERRCODE = '23514';
        END IF;
    ELSIF NEW.opportunity_revision_id <> OLD.opportunity_revision_id OR NEW.pointer_seq <> OLD.pointer_seq + 1
          OR NEW.adoption_bundle_id = OLD.adoption_bundle_id THEN
        RAISE EXCEPTION '채택 포인터는 +1, 다른 묶음으로만 바꿀 수 있습니다' USING ERRCODE = '23514';
    END IF;
    RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
END $$;
CREATE TRIGGER tg_be2_adoption_pointer_guard BEFORE INSERT OR UPDATE OR DELETE ON notice_adoption_pointer
    FOR EACH ROW EXECUTE FUNCTION fn_be2_adoption_pointer_guard();

-- 커밋 시 H 새 행 = S0(H만 넣고 S0를 빠뜨린 TX 차단)
CREATE FUNCTION fn_be2_history_matches_pointer() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM notice_adoption_pointer p
                   WHERE p.opportunity_revision_id = NEW.opportunity_revision_id
                     AND p.pointer_seq = NEW.pointer_seq AND p.adoption_bundle_id = NEW.adoption_bundle_id) THEN
        RAISE EXCEPTION '채택 이력 seq %가 현재 포인터에 반영되지 않았습니다', NEW.pointer_seq USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER tg_be2_aph_matches_pointer AFTER INSERT ON notice_adoption_pointer_history
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION fn_be2_history_matches_pointer();

-- BE3 SQL 최종화가 같은 TX·잠금 아래 부르는 검증(허용값 MATCHES만 비교)
CREATE FUNCTION fn_be2_check_current_adoption(p_opportunity_revision_id uuid, p_pointer_seq bigint,
    p_adoption_bundle_id uuid, p_bundle_content_hash text) RETURNS text
LANGUAGE plpgsql STABLE SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    v_seq    bigint;
    v_bundle uuid;
    v_hash   text;
BEGIN
    IF p_opportunity_revision_id IS NULL OR p_pointer_seq IS NULL OR p_adoption_bundle_id IS NULL
       OR p_bundle_content_hash IS NULL THEN
        RETURN 'MISMATCH';
    END IF;
    SELECT pointer_seq, adoption_bundle_id INTO v_seq, v_bundle
    FROM notice_adoption_pointer WHERE opportunity_revision_id = p_opportunity_revision_id;
    IF NOT FOUND THEN
        RETURN 'NO_ADOPTION';
    END IF;
    IF v_seq > p_pointer_seq THEN
        RETURN 'POINTER_ADVANCED';
    END IF;
    IF v_seq <> p_pointer_seq OR v_bundle <> p_adoption_bundle_id THEN
        RETURN 'MISMATCH';
    END IF;
    SELECT content_hash INTO v_hash FROM notice_adoption_bundle
    WHERE id = p_adoption_bundle_id AND opportunity_revision_id = p_opportunity_revision_id;
    IF v_hash IS DISTINCT FROM p_bundle_content_hash THEN
        RETURN 'MISMATCH';
    END IF;
    RETURN 'MATCHES';
END $$;

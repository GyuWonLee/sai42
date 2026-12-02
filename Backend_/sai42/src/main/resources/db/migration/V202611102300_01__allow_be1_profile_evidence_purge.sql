-- 056 확정본 근거: 마지막 회원이 떠난 기업을 정리할 때만 내용 칸을 비울 수 있다. 그 밖의 수정·삭제는 계속 거절한다.
-- 앱 역할은 056을 직접 고치지 않는다(운영 grants: SELECT·INSERT만). 비우기는 아래 SECURITY DEFINER 함수로만 한다.
-- 보호 트리거는 BE2 parse store(V202611052030_02)처럼 "현재 사용자가 테이블 소유자인가"로 판단하므로, 앱이 설정값 등으로 우회할 수 없다.
--   허용: 테이블 소유자(= 함수 안)가 canonical_text → NULL, included_reason·evidence_hash → 'PURGED'로만 바꾸고 나머지 칸은 그대로
--   함수: 그 기업에 정리 대기(156 PENDING)가 있고 연결 회원(CONNECTED)이 없을 때만 비운다. 남길 확정본(이번 재확정본)은 뺀다
-- 해시도 바꾼다: 짧은 값은 후보를 넣어 보면 원래 값을 알아낼 수 있다. BE3는 본문이 없는 근거를 검증 불가로 건너뛴다.
-- 141 감사 로그가 함께 쓰는 fn_be1_append_only는 그대로 두고 056 트리거만 이 함수로 바꾼다. 054는 append-only 그대로다.

CREATE FUNCTION fn_be1_profile_evidence_purge_only() RETURNS trigger
    LANGUAGE plpgsql
AS
$$
DECLARE
    content_columns CONSTANT text[] := ARRAY ['canonical_text', 'included_reason', 'evidence_hash'];
BEGIN
    IF TG_OP = 'UPDATE'
        AND NEW.canonical_text IS NULL
        AND NEW.included_reason = 'PURGED'
        AND NEW.evidence_hash = 'PURGED'
        AND to_jsonb(NEW) - content_columns = to_jsonb(OLD) - content_columns
        AND (SELECT pg_get_userbyid(relowner) = current_user FROM pg_class WHERE oid = TG_RELID) THEN
        RETURN NEW;
    END IF;
    RAISE EXCEPTION 'append_only_violation: % rows cannot be updated or deleted', TG_TABLE_NAME
        USING ERRCODE = 'integrity_constraint_violation';
END;
$$;

DROP TRIGGER tg_profile_revision_evidence_append_only ON company_profile_revision_evidence;

CREATE TRIGGER tg_profile_revision_evidence_append_only
    BEFORE UPDATE OR DELETE ON company_profile_revision_evidence
    FOR EACH ROW EXECUTE FUNCTION fn_be1_profile_evidence_purge_only();

-- 기업 정리 때 그 기업 확정본(남길 확정본 제외)의 근거 내용을 비운다. 비운 행 수를 돌려준다
CREATE FUNCTION fn_be1_purge_profile_evidence(p_company_id uuid, p_kept_revision_ids uuid[]) RETURNS integer
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp
AS
$$
DECLARE
    purged integer;
BEGIN
    IF NOT EXISTS (SELECT 1 FROM company_abandonment_cleanups
                   WHERE company_id = p_company_id AND cleanup_status = 'PENDING')
        OR EXISTS (SELECT 1 FROM company_members
                   WHERE company_id = p_company_id AND ended_at IS NULL AND connection_status = 'CONNECTED') THEN
        RAISE EXCEPTION 'profile_evidence_purge_not_allowed: company has no pending cleanup or still has connected members'
            USING ERRCODE = 'insufficient_privilege';
    END IF;
    UPDATE company_profile_revision_evidence re
    SET canonical_text = NULL, included_reason = 'PURGED', evidence_hash = 'PURGED'
    FROM company_profile_revisions p
    WHERE re.company_profile_revision_id = p.id
      AND p.company_id = p_company_id
      AND p.id <> ALL (COALESCE(p_kept_revision_ids, ARRAY []::uuid[]))
      AND re.evidence_hash <> 'PURGED';
    GET DIAGNOSTICS purged = ROW_COUNT;
    RETURN purged;
END;
$$;

REVOKE ALL ON FUNCTION fn_be1_purge_profile_evidence(uuid, uuid[]) FROM PUBLIC;

-- 앱 역할이 이미 있는 환경이면 지금 실행 권한을 준다(없으면 운영 grants가 준다)
DO
$$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'sai42_app') AND current_user <> 'sai42_app' THEN
        GRANT EXECUTE ON FUNCTION fn_be1_purge_profile_evidence(uuid, uuid[]) TO sai42_app;
    END IF;
END
$$;

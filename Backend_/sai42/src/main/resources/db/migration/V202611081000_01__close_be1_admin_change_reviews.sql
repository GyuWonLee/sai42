-- 158 관리자 변경 재확인 보류를 대상 변경에 맞춰 닫는다. 삭제 경로(6.11 삭제, 6.12B 문서 삭제와 함께 지워지는 항목,
-- 마지막 회원 이탈 정리)가 여러 곳이라 앱 코드 대신 대상 테이블 트리거로 한 번에 처리한다.
--   050 항목에 DELETED 버전이 들어오면 그 항목 보류 → DELETED(정한 사람 = 그 버전 작성자)
--   050 항목에 옛 작성자가 아닌 사람이 새 ACTIVE 버전을 넣으면(회원이 고침 = 다시 확인함) → KEPT(정한 사람 = 고친 사람)
--   075 문서가 DELETED가 되면 그 문서 보류와 묶인 항목 보류 → DELETED(정한 사람 = 지운 회원, 시스템 정리면 없음)
CREATE FUNCTION fn_close_admin_change_review_item() RETURNS trigger
    LANGUAGE plpgsql
AS
$$
BEGIN
    IF NEW.item_status = 'DELETED' THEN
        UPDATE company_admin_change_reviews
        SET status = 'DELETED', decided_by_user_id = NEW.author_user_id, decided_at = NEW.submitted_at,
            version = version + 1
        WHERE company_id = NEW.company_id AND target_type = 'PROFILE_ITEM' AND target_id = NEW.item_id
          AND status = 'PENDING';
    ELSIF NEW.item_status = 'ACTIVE' THEN
        UPDATE company_admin_change_reviews
        SET status = 'KEPT', decided_by_user_id = NEW.author_user_id, decided_at = NEW.submitted_at,
            version = version + 1
        WHERE company_id = NEW.company_id AND target_type = 'PROFILE_ITEM' AND target_id = NEW.item_id
          AND status = 'PENDING' AND previous_author_user_id <> NEW.author_user_id;
    END IF;
    RETURN NULL;
END;
$$;

CREATE TRIGGER tg_close_admin_change_review_item
    AFTER INSERT ON user_supplements
    FOR EACH ROW EXECUTE FUNCTION fn_close_admin_change_review_item();

CREATE FUNCTION fn_close_admin_change_review_document() RETURNS trigger
    LANGUAGE plpgsql
AS
$$
BEGIN
    UPDATE company_admin_change_reviews
    SET status = 'DELETED', decided_by_user_id = NEW.deleted_by_user_id, decided_at = NEW.deleted_at,
        version = version + 1
    WHERE company_id = NEW.company_id AND status = 'PENDING'
      AND ((target_type = 'DOCUMENT' AND target_id = NEW.id)
        OR parent_review_id IN (SELECT r.id FROM company_admin_change_reviews r
                                WHERE r.company_id = NEW.company_id AND r.target_type = 'DOCUMENT'
                                  AND r.target_id = NEW.id));
    RETURN NULL;
END;
$$;

CREATE TRIGGER tg_close_admin_change_review_document
    AFTER UPDATE OF document_status ON company_documents
    FOR EACH ROW
    WHEN (NEW.document_status = 'DELETED' AND OLD.document_status <> 'DELETED')
    EXECUTE FUNCTION fn_close_admin_change_review_document();

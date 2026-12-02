-- 141 운영 감사 이력은 추가만 한다(OPS-004 바꿀 수 없는 감사 이력, ERD tg_append_only). 앱은 INSERT만 하지만
-- DB에서도 고치거나 지우지 못하게 막는다. 무결성 위반(23000)으로 던져 앱에서는 제약 위반과 같게 보인다.
CREATE FUNCTION fn_be1_append_only() RETURNS trigger
    LANGUAGE plpgsql
AS
$$
BEGIN
    RAISE EXCEPTION 'append_only_violation: % rows cannot be updated or deleted', TG_TABLE_NAME
        USING ERRCODE = 'integrity_constraint_violation';
END;
$$;

CREATE TRIGGER tg_operator_audit_logs_append_only
    BEFORE UPDATE OR DELETE ON operator_audit_logs
    FOR EACH ROW EXECUTE FUNCTION fn_be1_append_only();

-- BE2 테이블 updated_at 자동 갱신 트리거(ERD v4 tg_touch_updated_at)
--
-- 공통 함수 fn_touch_updated_at은 공통 마이그레이션 V202610261530_00이 만든다(합의 2번). 여기서는 트리거만 설치한다.
-- 대상은 V202610281901_02의 BE2 테이블 중 ERD가 tg_touch_updated_at을 지정한 4개(모두 updated_at 컬럼 보유)다.

-- 107 application_checklists
CREATE TRIGGER tg_touch_updated_at
    BEFORE UPDATE
    ON application_checklists
    FOR EACH ROW
EXECUTE FUNCTION fn_touch_updated_at();

-- 108 application_checklist_items
CREATE TRIGGER tg_touch_updated_at
    BEFORE UPDATE
    ON application_checklist_items
    FOR EACH ROW
EXECUTE FUNCTION fn_touch_updated_at();

-- 121 checklist_document_links
CREATE TRIGGER tg_touch_updated_at
    BEFORE UPDATE
    ON checklist_document_links
    FOR EACH ROW
EXECUTE FUNCTION fn_touch_updated_at();

-- 125 company_deadline_states
CREATE TRIGGER tg_touch_updated_at
    BEFORE UPDATE
    ON company_deadline_states
    FOR EACH ROW
EXECUTE FUNCTION fn_touch_updated_at();

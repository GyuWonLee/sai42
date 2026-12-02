-- 103 requirement_results → 011 requirement 참조(BE2 11-08 합의, 체크리스트 §4).
--
-- 011은 BE2 트리거(tg_be2_guard_requirement)가 삭제를 막고 봉인 뒤 수정도 거절하므로 RESTRICT로 둔다.
-- 011 쪽 UNIQUE(uq_requirement_id_revision 등)는 이미 있어 BE2 테이블은 바꾸지 않는다.
-- 103이 가리키는 011이 채택 묶음 S3 대표인지(같은 부모 공고·TASK 채택 R)는 최종화(sp_finalize_analysis)가 잠금 아래 검사한다.
-- 이 FK는 존재하지 않는 011을 가리키는 행 자체를 막는다.
-- 운영 103은 구조화 실행기 전이라 0행으로 보고 이행 없이 건다. 운영 적용 전 행 수 확인은 인프라 조회로 한다.
-- 순서: BE1 V202611081900_01(근거 고정 본문) 뒤로 번호를 둔다.

ALTER TABLE requirement_results
    ADD CONSTRAINT fk_be3_103_requirement FOREIGN KEY (requirement_id)
        REFERENCES requirement (id) ON DELETE RESTRICT ON UPDATE RESTRICT;

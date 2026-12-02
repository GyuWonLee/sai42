-- 010 eligibility_rule.rule_kind DOMAIN(2026-10-28)
--
-- ERD v4 2.4의 "팀 확정 사전"이며 LOGICAL은 2.4.4 필수값(010 CHECK가 직접 비교)이다.
-- 값 근거: BE3 트리 소비 규칙(LOGICAL 그룹 + 그 외 잎) 제안에 AI가 LOGICAL 그룹 / CONDITION 잎 구조로 동의(2026-10-28).
--   LOGICAL   그룹 노드. logical_operator(AND·OR·NOT)로 자식을 결합한다. 같은 버전에서 102 결과 1행을 가진다(BE3 계약).
--   CONDITION 잎 노드. 실제 판정 조건이며 predicate_json·required_value_json을 쓴다.
-- 예외 연결·UNCLASSIFIED는 노드 종류가 아니므로 값으로 두지 않는다(docs/backend/service-rules.md BE2 14절).
-- 값을 추가할 때는 이 파일을 고치지 않고 새 마이그레이션에서 DROP CONSTRAINT → ADD CONSTRAINT로 바꾼다.
CREATE DOMAIN d_eligibility_rule_rule_kind AS text
    CHECK (VALUE IN ('LOGICAL', 'CONDITION'));

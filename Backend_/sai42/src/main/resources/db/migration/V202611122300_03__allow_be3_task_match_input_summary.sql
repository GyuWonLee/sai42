-- 9.6 요청 크기 처리 v1(task-match-input-budget-v1) 기록: 101 result_summary_json에 선택 키 task_match_input을 허용한다.
-- 실적 설명을 줄였거나 실적 일부를 빼고 보낸 분석만 이 키를 가진다(8.2 안내 "설명 일부 축약"·"일부 실적 제외" 구분용).
-- 기존 문서는 그대로 통과한다(키가 없으면 이전과 같은 검사). CREATE OR REPLACE라 함수 권한(ACL)은 그대로다.

CREATE OR REPLACE FUNCTION fn_check_result_summary_json(doc jsonb) RETURNS boolean
LANGUAGE plpgsql IMMUTABLE STRICT AS $$
DECLARE list_key text; item jsonb; ref jsonb; sort jsonb; flags jsonb; key text; score jsonb; lim jsonb; total numeric; sent numeric; shortened numeric;
BEGIN
 IF jsonb_typeof(doc)<>'object'
    OR NOT (doc ?& ARRAY['schema_version','reasons','company_strengths','required_actions','sorting_basis','flags'])
    OR (doc - ARRAY['schema_version','reasons','company_strengths','required_actions','sorting_basis','flags','task_match_input'])<>'{}'::jsonb
    OR jsonb_typeof(doc->'schema_version')<>'number' OR (doc->'schema_version')::text<>'1' THEN
   RETURN false;
 END IF;
 FOREACH list_key IN ARRAY ARRAY['reasons','company_strengths','required_actions'] LOOP
   IF jsonb_typeof(doc->list_key)<>'array' THEN RETURN false; END IF;
   FOR item IN SELECT value FROM jsonb_array_elements(doc->list_key) LOOP
     IF jsonb_typeof(item)<>'object' OR NOT (item ?& ARRAY['code','text','ref'])
        OR (item - ARRAY['code','text','ref'])<>'{}'::jsonb
        OR jsonb_typeof(item->'code')<>'string' OR (item->>'code') !~ '^[A-Z][A-Z0-9_]{1,63}$'
        OR jsonb_typeof(item->'text')<>'string' OR btrim(item->>'text')='' THEN
       RETURN false;
     END IF;
     ref:=item->'ref';
     IF jsonb_typeof(ref)<>'null' THEN
       IF jsonb_typeof(ref)<>'object' OR NOT (ref ?& ARRAY['type','id']) OR (ref - ARRAY['type','id'])<>'{}'::jsonb
          OR jsonb_typeof(ref->'type')<>'string'
          OR (ref->>'type') NOT IN ('ELIGIBILITY_RESULT','REQUIREMENT_RESULT','EVALUATION_PREPARATION_RESULT')
          OR jsonb_typeof(ref->'id')<>'string'
          OR (ref->>'id') !~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$' THEN
         RETURN false;
       END IF;
     END IF;
   END LOOP;
 END LOOP;
 sort:=doc->'sorting_basis';
 IF jsonb_typeof(sort)<>'object' OR NOT (sort ?& ARRAY['task_fit_score','eligibility_confirmation_ratio','effective_deadline_at'])
    OR (sort - ARRAY['task_fit_score','eligibility_confirmation_ratio','effective_deadline_at'])<>'{}'::jsonb THEN
   RETURN false;
 END IF;
 FOREACH key IN ARRAY ARRAY['task_fit_score','eligibility_confirmation_ratio'] LOOP
   score:=sort->key;
   IF jsonb_typeof(score)<>'null' THEN
     -- 0~1 JSON number already rounded half up to 4 decimals (trailing zeros optional).
     IF jsonb_typeof(score)<>'number' OR (score#>>'{}')::numeric<0 OR (score#>>'{}')::numeric>1
        OR scale((score#>>'{}')::numeric)>4 THEN
       RETURN false;
     END IF;
   END IF;
 END LOOP;
 IF jsonb_typeof(sort->'effective_deadline_at')<>'null' THEN
   -- RFC 3339 with a time zone (Z or ±HH:MM). Format only; no timestamptz cast in an IMMUTABLE function.
   IF jsonb_typeof(sort->'effective_deadline_at')<>'string'
      OR (sort->>'effective_deadline_at') !~* '^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\.[0-9]+)?(Z|[+-][0-9]{2}:[0-9]{2})$' THEN
     RETURN false;
   END IF;
 END IF;
 flags:=doc->'flags';
 IF jsonb_typeof(flags)<>'object' OR NOT (flags ?& ARRAY['needs_company_input','needs_source_review'])
    OR (flags - ARRAY['needs_company_input','needs_source_review'])<>'{}'::jsonb
    OR jsonb_typeof(flags->'needs_company_input')<>'boolean' OR jsonb_typeof(flags->'needs_source_review')<>'boolean' THEN
   RETURN false;
 END IF;
 -- 9.6 요청 크기 처리 기록(선택, 11-12): 줄였을 때만 둔다. 전체·전달·축약 실적 수와 규칙 버전
 IF doc ? 'task_match_input' THEN
   lim:=doc->'task_match_input';
   IF jsonb_typeof(lim)<>'object'
      OR NOT (lim ?& ARRAY['rule_version','total_projects','sent_projects','shortened_projects'])
      OR (lim - ARRAY['rule_version','total_projects','sent_projects','shortened_projects'])<>'{}'::jsonb
      OR jsonb_typeof(lim->'rule_version')<>'string' OR (lim->>'rule_version') !~ '^[a-z0-9][a-z0-9.-]{0,63}$'
      OR jsonb_typeof(lim->'total_projects')<>'number' OR jsonb_typeof(lim->'sent_projects')<>'number'
      OR jsonb_typeof(lim->'shortened_projects')<>'number' THEN
     RETURN false;
   END IF;
   total:=(lim->>'total_projects')::numeric; sent:=(lim->>'sent_projects')::numeric; shortened:=(lim->>'shortened_projects')::numeric;
   IF scale(total)<>0 OR scale(sent)<>0 OR scale(shortened)<>0 OR sent<0 OR shortened<0 OR sent>total OR shortened>sent
      OR (sent=total AND shortened=0) THEN
     RETURN false;
   END IF;
 END IF;
 RETURN true;
END;
$$;

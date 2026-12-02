-- BE3 11-10(BE1 217 #2 합의): 기업 이탈 정리(COMPANY_ABANDONED) 무효화가 그 기업의 공개(PUBLIC_ONLY) 분석까지 내리고,
-- 분석 결과의 회사·회원 내용 칸을 같은 트랜잭션에서 비운다.
--   대상: 기업 공유·공개 기준 모두. 무효화·현재 추천 차단·대기/실행 항목 취소·LLM 원장 파기(기존 경로)에 공개 기준을 더한다.
--   비우는 칸: 101 fixed_input_json('{}')·model_output_json·result_summary_json·primary_reason·recommendation_reason(NULL) + content_purged_at,
--             102~105·필터 결과 reason_text('CONTENT_PURGED')·company_value_json/citation_json(NULL)·missing_information_json('[]'),
--             추천 변경 diff_json(NULL)·change_reason('CONTENT_PURGED'), 디스패치 request_payload_json(원래 본문 SHA-256만).
--   남기는 것: 행·ID·외래키·상태·유효성·무효화 정보·버전·해시. application_context_json은 고정 열거값(참가 역할·단일 신청)뿐이라 그대로 둔다.
--   예외: 성공 분석 불변·추가 전용 가드는 "소유자 작업 + 이 트랜잭션의 정리 표시(sai42.be3_abandonment_purge) + 그 기업의
--         COMPANY_ABANDONED 무효화 기록"일 때 정해진 값으로 비우는 것만 통과시킨다. 비운 분석은 다시 채우거나 하위 결과를 쓸 수 없다.
--   디스패치 재전달: 비운 본문은 원래 본문의 SHA-256과 대조한다(접수 함수·ReanalysisAcceptanceRepository.replay).
-- 053 파기 판(BE1 217 #1, content_purged_at): 재분석 접수 함수의 프로필 판 확인과 101 가드의 최초 성공 확인에서 파기 판을 거절한다.
-- 요청 형식(이유·대상·기준 COMPANY_SHARED·ID)은 바뀌지 않는다. 새 함수는 없고 같은 시그니처 교체라 권한 목록은 그대로다.

ALTER TABLE company_opportunity_analyses ADD COLUMN content_purged_at timestamptz NULL;

-- 성공 분석 필수 칸: 정리로 비운 분석은 모델 출력·주요 사유·요약이 없어도 된다
DO $be3_success_fields$
DECLARE name text;
BEGIN
    SELECT conname INTO STRICT name FROM pg_constraint
    WHERE conrelid='"${flyway:defaultSchema}".company_opportunity_analyses'::regclass AND contype='c'
      AND pg_get_constraintdef(oid) LIKE '%finalized_at IS NOT NULL%' AND pg_get_constraintdef(oid) LIKE '%primary_reason IS NOT NULL%';
    EXECUTE format('ALTER TABLE %I.company_opportunity_analyses DROP CONSTRAINT %I','${flyway:defaultSchema}',name);
END
$be3_success_fields$;
ALTER TABLE company_opportunity_analyses ADD CONSTRAINT ck_be3_analysis_success_fields CHECK (analysis_status <> 'SUCCEEDED' OR (
    start_quality_transition_id IS NOT NULL AND final_quality_transition_id IS NOT NULL AND quality_decision_json IS NOT NULL
    AND eligibility_summary IS NOT NULL AND task_fit_summary IS NOT NULL AND recommendation_group IS NOT NULL
    AND decision_basis_at IS NOT NULL AND completed_at IS NOT NULL AND finalized_at IS NOT NULL
    AND (content_purged_at IS NOT NULL OR (model_output_json IS NOT NULL AND primary_reason IS NOT NULL AND result_summary_json IS NOT NULL))));

CREATE OR REPLACE FUNCTION fn_be3_invalidation_targets(kind text,target text,company uuid)
RETURNS TABLE(analysis_id uuid,company_id uuid,opportunity_id uuid,data_basis text,opportunity_revision_id uuid)
LANGUAGE sql STABLE SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
 SELECT DISTINCT a.id,cr.company_id,cr.opportunity_id,cr.data_basis::text,a.opportunity_revision_id
 FROM "${flyway:defaultSchema}".current_recommendations cr JOIN "${flyway:defaultSchema}".company_opportunity_analyses a ON a.id=cr.analysis_id
 WHERE a.publication_outcome='PUBLISHED' AND a.current_validity IN ('CURRENT','REVIEW_REQUIRED') AND
 ((kind='NOTICE' AND cr.opportunity_id::text=target) OR
  (kind NOT IN ('NOTICE','COMPANY') AND cr.company_id=company
  AND (kind='COMPANY_COLLECTED_ITEM' OR cr.data_basis='COMPANY_SHARED') AND EXISTS(
   SELECT FROM "${flyway:defaultSchema}".analysis_evidence_links l WHERE l.analysis_id=a.id AND
    "${flyway:defaultSchema}".fn_be3_evidence_matches_invalidation(l.company_profile_revision_evidence_id,company,kind,target))))
 UNION
 SELECT a.id,p.company_id,r.opportunity_id,a.data_basis::text,a.opportunity_revision_id
 FROM "${flyway:defaultSchema}".company_opportunity_analyses a
 JOIN "${flyway:defaultSchema}".company_profile_revisions p ON p.id=a.company_profile_revision_id
 JOIN "${flyway:defaultSchema}".opportunity_revision r ON r.id=a.opportunity_revision_id
 WHERE kind='COMPANY' AND p.company_id=company AND target=company::text
   AND a.publication_outcome='PUBLISHED' AND a.current_validity IN ('CURRENT','REVIEW_REQUIRED')
$$;

CREATE OR REPLACE FUNCTION fn_be3_llm_invalidation_targets(kind text,target text,company uuid)
RETURNS TABLE(analysis_id uuid,company_id uuid,opportunity_id uuid,data_basis text,opportunity_revision_id uuid)
LANGUAGE sql STABLE SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
    SELECT DISTINCT a.id,p.company_id,r.opportunity_id,a.data_basis::text,a.opportunity_revision_id
    FROM "${flyway:defaultSchema}".analysis_llm_ledger l JOIN "${flyway:defaultSchema}".company_opportunity_analyses a ON a.id=l.analysis_id
    JOIN "${flyway:defaultSchema}".company_profile_revisions p ON p.id=a.company_profile_revision_id
    JOIN "${flyway:defaultSchema}".opportunity_revision r ON r.id=a.opportunity_revision_id
    WHERE l.kind='CALL' AND p.company_id=company AND
      (CASE WHEN $1='COMPANY' THEN target=company::text ELSE
       EXISTS(SELECT FROM jsonb_array_elements_text(l.source_refs_json#>'{companyProfile,revisionEvidenceIds}') e
          WHERE "${flyway:defaultSchema}".fn_be3_evidence_matches_invalidation(e.value::uuid,$3,$1,$2))
       OR EXISTS(SELECT FROM jsonb_array_elements(l.source_refs_json->'resources') e
          WHERE e->>'type'=$1 AND e->>'id'=$2)
       OR $1='COMPANY_COLLECTED_ITEM' AND split_part(target,':',1)='PERFORMANCE_RECORD'
          AND (l.source_refs_json#>'{companyProfile,performanceRecordIds}') @> jsonb_build_array(substr(target,position(':' in target)+1))
       OR $1='COMPANY_COLLECTED_ITEM' AND split_part(target,':',1)='PROFILE_VALUE' AND EXISTS(
          SELECT FROM jsonb_array_elements(COALESCE(l.source_refs_json#>'{companyProfile,usedValues}','[]'::jsonb)) v
          WHERE v->>'field'||'|'||"${flyway:defaultSchema}".fn_scope_key(v->'scope')=substr(target,position(':' in target)+1)) END)
$$;

CREATE OR REPLACE FUNCTION fn_be3_analysis_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE pr "${flyway:defaultSchema}".company_profile_revisions%ROWTYPE; rev "${flyway:defaultSchema}".opportunity_revision%ROWTYPE;
        job "${flyway:defaultSchema}".analysis_jobs%ROWTYPE; item "${flyway:defaultSchema}".analysis_job_items%ROWTYPE; transition record;
BEGIN
    IF TG_OP='DELETE' THEN
        IF OLD.analysis_status='SUCCEEDED' THEN
            RAISE EXCEPTION 'Successful analysis is immutable' USING ERRCODE='23514';
        END IF;
        RETURN OLD;
    END IF;
    IF TG_OP='UPDATE' THEN
        -- 11-10 기업 이탈 정리(BE1 217 #2): 정리 무효화와 같은 트랜잭션의 소유자 작업만 내용 칸을 비운다. 그 밖의 칸은 그대로여야 한다.
        IF NEW.content_purged_at IS NOT NULL AND OLD.content_purged_at IS NULL THEN
            IF fn_be3_is_table_owner(TG_RELID) THEN
                IF EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_invalidations purge_event
               WHERE purge_event.id=NULLIF(current_setting('sai42.be3_abandonment_purge',true),'')::uuid
                 AND purge_event.reason='COMPANY_ABANDONED' AND purge_event.company_id=(SELECT p.company_id FROM "${flyway:defaultSchema}".company_profile_revisions p WHERE p.id=OLD.company_profile_revision_id))
                   AND (to_jsonb(NEW)-ARRAY['fixed_input_json','model_output_json','result_summary_json','primary_reason','recommendation_reason','content_purged_at'])
                       IS NOT DISTINCT FROM
                       (to_jsonb(OLD)-ARRAY['fixed_input_json','model_output_json','result_summary_json','primary_reason','recommendation_reason','content_purged_at'])
                   AND NEW.fixed_input_json='{}'::jsonb AND NEW.model_output_json IS NULL AND NEW.result_summary_json IS NULL
                   AND NEW.primary_reason IS NULL AND NEW.recommendation_reason IS NULL THEN
                    RETURN NEW;
                END IF;
            END IF;
            RAISE EXCEPTION 'Only company cleanup purges analysis content' USING ERRCODE='42501';
        END IF;
        IF OLD.content_purged_at IS NOT NULL AND
           (NEW.content_purged_at,NEW.fixed_input_json,NEW.model_output_json,NEW.result_summary_json,NEW.primary_reason,NEW.recommendation_reason)
           IS DISTINCT FROM
           (OLD.content_purged_at,OLD.fixed_input_json,OLD.model_output_json,OLD.result_summary_json,OLD.primary_reason,OLD.recommendation_reason) THEN
            RAISE EXCEPTION 'Purged analysis content cannot be refilled' USING ERRCODE='23514';
        END IF;
        IF (NEW.id,NEW.opportunity_revision_id,NEW.company_profile_revision_id,NEW.analysis_job_id,
            NEW.analysis_job_item_id,NEW.data_basis,NEW.request_sequence,NEW.policy_version,NEW.model_version,
            NEW.prompt_version,NEW.input_hash,NEW.fixed_input_json,NEW.target_item_ids_json,NEW.application_context_json)
           IS DISTINCT FROM
           (OLD.id,OLD.opportunity_revision_id,OLD.company_profile_revision_id,OLD.analysis_job_id,
            OLD.analysis_job_item_id,OLD.data_basis,OLD.request_sequence,OLD.policy_version,OLD.model_version,
            OLD.prompt_version,OLD.input_hash,OLD.fixed_input_json,OLD.target_item_ids_json,OLD.application_context_json) THEN
            RAISE EXCEPTION 'Analysis identity and fixed inputs are immutable' USING ERRCODE='23514';
        END IF;
        IF OLD.analysis_status='SUCCEEDED' AND
           (to_jsonb(NEW)-ARRAY['publication_outcome','current_validity','invalidation_id','invalidation_reason','invalidated_at'])
           IS DISTINCT FROM
           (to_jsonb(OLD)-ARRAY['publication_outcome','current_validity','invalidation_id','invalidation_reason','invalidated_at']) THEN
            RAISE EXCEPTION 'Successful analysis input/results are immutable' USING ERRCODE='23514';
        END IF;
        IF NEW.publication_outcome IS DISTINCT FROM OLD.publication_outcome AND NOT (
            (OLD.publication_outcome='PENDING' AND NEW.publication_outcome IN ('PUBLISHED','SUPERSEDED','QUALITY_NOT_ALLOWED')) OR
            (OLD.publication_outcome='PUBLISHED' AND NEW.publication_outcome='SUPERSEDED')) THEN
            RAISE EXCEPTION 'Invalid publication transition' USING ERRCODE='23514';
        END IF;
        IF NEW.current_validity IS DISTINCT FROM OLD.current_validity AND NOT (
            (OLD.current_validity='NO_RESULT' AND NEW.current_validity='CURRENT') OR
            (OLD.current_validity='CURRENT' AND NEW.current_validity='REVIEW_REQUIRED') OR
            (OLD.current_validity IN ('CURRENT','REVIEW_REQUIRED') AND NEW.current_validity='INVALIDATED')) THEN
            RAISE EXCEPTION 'Invalid current-validity transition' USING ERRCODE='23514';
        END IF;
        IF (NEW.analysis_status='SUCCEEDED' OR NEW.current_validity IS DISTINCT FROM OLD.current_validity OR
            NEW.publication_outcome IS DISTINCT FROM OLD.publication_outcome) AND
           NOT fn_be3_is_table_owner(TG_RELID) THEN
            RAISE EXCEPTION 'Protected analysis writes require owner workflow' USING ERRCODE='42501';
        END IF;
    ELSIF NEW.content_purged_at IS NOT NULL THEN
        RAISE EXCEPTION 'Insert analysis content, purge only through company cleanup' USING ERRCODE='23514';
    ELSIF NEW.analysis_status='SUCCEEDED' OR NEW.current_validity<>'NO_RESULT' OR NEW.publication_outcome<>'PENDING' THEN
        RAISE EXCEPTION 'Insert a draft analysis, then finalize it' USING ERRCODE='23514';
    END IF;
    SELECT * INTO STRICT pr FROM "${flyway:defaultSchema}".company_profile_revisions WHERE id=NEW.company_profile_revision_id;
    -- 11-10(BE1 217 #1): 고정한 프로필 판이 기업 이탈 정리로 비워졌으면 처음 성공(최종화)으로 바꿀 수 없다
    IF NEW.analysis_status='SUCCEEDED' AND (TG_OP='INSERT' OR OLD.analysis_status IS DISTINCT FROM 'SUCCEEDED')
       AND pr.content_purged_at IS NOT NULL THEN
        RAISE EXCEPTION 'Fixed company profile revision was purged' USING ERRCODE='23514';
    END IF;
    SELECT * INTO STRICT rev FROM "${flyway:defaultSchema}".opportunity_revision WHERE id=NEW.opportunity_revision_id;
    IF pr.data_basis IS DISTINCT FROM NEW.data_basis OR
       NOT EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".opportunity WHERE id=rev.opportunity_id AND unit_type='APPLICATION_UNIT') THEN
        RAISE EXCEPTION 'Analysis profile basis/application unit mismatch' USING ERRCODE='23514';
    END IF;
    IF (NEW.analysis_job_id IS NULL) <> (NEW.analysis_job_item_id IS NULL) THEN
        RAISE EXCEPTION 'Analysis job and item must both be present or absent' USING ERRCODE='23514';
    END IF;
    IF NEW.analysis_job_id IS NOT NULL THEN
        SELECT * INTO STRICT job FROM "${flyway:defaultSchema}".analysis_jobs WHERE id=NEW.analysis_job_id;
        SELECT * INTO STRICT item FROM "${flyway:defaultSchema}".analysis_job_items WHERE id=NEW.analysis_job_item_id;
        IF TG_OP='INSERT' AND (job.job_status<>'PROCESSING' OR item.item_status<>'PROCESSING') THEN
            RAISE EXCEPTION 'Claim the job and item before creating analysis input' USING ERRCODE='23514';
        END IF;
        IF job.data_basis IS DISTINCT FROM NEW.data_basis OR item.data_basis IS DISTINCT FROM NEW.data_basis OR
           item.analysis_job_id<>job.id OR item.company_id<>pr.company_id OR item.opportunity_id<>rev.opportunity_id OR
           (job.company_id IS NOT NULL AND job.company_id<>pr.company_id) OR
           job.application_context_json IS DISTINCT FROM NEW.application_context_json OR
           item.request_sequence<>NEW.request_sequence OR
           (item.target_profile_version IS NOT NULL AND item.target_profile_version<>pr.revision_no) OR
           (item.target_notice_version_no IS NOT NULL AND item.target_notice_version_no<>rev.revision_no) THEN
            RAISE EXCEPTION 'Analysis job/company/notice/context mismatch' USING ERRCODE='23514';
        END IF;
    END IF;
    FOR transition IN
        SELECT p.id,p.opportunity_revision_id,p.event_type,p.transition_seq
        FROM "${flyway:defaultSchema}".processing_run p WHERE p.id IN (NEW.start_quality_transition_id,NEW.final_quality_transition_id)
    LOOP
        IF transition.opportunity_revision_id<>rev.id OR transition.event_type<>'QUALITY_TRANSITION' THEN
            RAISE EXCEPTION 'Analysis quality transition belongs to another revision' USING ERRCODE='23514';
        END IF;
        -- Current quality must match when FIRST finalizing, not when editing the explicitly mutable
        -- publication/validity metadata of an already successful historical result. Otherwise a quality
        -- transition would prevent invalidation and SUPERSEDED replacement of the older publication.
        IF NEW.analysis_status='SUCCEEDED' AND transition.id=NEW.final_quality_transition_id THEN
            IF TG_OP='INSERT' OR OLD.analysis_status IS DISTINCT FROM 'SUCCEEDED' THEN
                IF transition.transition_seq IS DISTINCT FROM rev.current_transition_seq THEN
                    RAISE EXCEPTION 'Final quality transition is stale' USING ERRCODE='23514';
                END IF;
            END IF;
        END IF;
    END LOOP;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION fn_be3_llm_analysis_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE p "${flyway:defaultSchema}".analysis_llm_ledger%ROWTYPE; c "${flyway:defaultSchema}".analysis_llm_ledger%ROWTYPE;
BEGIN
    IF TG_OP='UPDATE' AND OLD.execution_manifest_checksum IS NOT NULL AND NEW.execution_manifest_checksum IS DISTINCT FROM OLD.execution_manifest_checksum THEN
        RAISE EXCEPTION 'LLM configuration cannot change' USING ERRCODE='23514'; END IF;
    IF TG_OP='UPDATE' AND NEW.adopted_plan_id IS DISTINCT FROM OLD.adopted_plan_id AND NOT "${flyway:defaultSchema}".fn_be3_is_table_owner(TG_RELID) THEN
        RAISE EXCEPTION 'Only finalization adopts plans' USING ERRCODE='42501'; END IF;
    -- 11-10 기업 이탈 정리: 채택 결과 비우기는 101 가드가 정리 무효화 조건을 검사한다. 계획·설정 지문은 그대로여야 한다.
    IF TG_OP='UPDATE' AND NEW.content_purged_at IS NOT NULL AND OLD.content_purged_at IS NULL
       AND "${flyway:defaultSchema}".fn_be3_is_table_owner(TG_RELID)
       AND (NEW.adopted_plan_id,NEW.execution_manifest_checksum) IS NOT DISTINCT FROM (OLD.adopted_plan_id,OLD.execution_manifest_checksum)
       AND NEW.model_output_json IS NULL AND NEW.recommendation_reason IS NULL THEN
        RETURN NEW;
    END IF;
    -- Invalidation must still work after CALL purge; adopted data stays immutable.
    IF TG_OP='UPDATE' AND OLD.analysis_status='SUCCEEDED' THEN
        IF (NEW.adopted_plan_id,NEW.model_output_json,NEW.execution_manifest_checksum,NEW.recommendation_reason) IS DISTINCT FROM
           (OLD.adopted_plan_id,OLD.model_output_json,OLD.execution_manifest_checksum,OLD.recommendation_reason) THEN
            RAISE EXCEPTION 'Adopted result is immutable' USING ERRCODE='23514'; END IF;
        RETURN NEW;
    END IF;
    IF NEW.execution_manifest_checksum IS NOT NULL AND NEW.analysis_status='SUCCEEDED' THEN
        IF NOT "${flyway:defaultSchema}".fn_be3_is_table_owner(TG_RELID) OR "${flyway:defaultSchema}".fn_check_model_output_json(NEW.model_output_json) IS DISTINCT FROM true THEN
            RAISE EXCEPTION 'LLM success requires trusted finalization/output' USING ERRCODE='42501'; END IF;
        IF EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_llm_ledger l WHERE l.analysis_id=NEW.id AND l.kind='PLAN'
            AND l.plan_json#>'{eligibility,reviewRequired}'='true'::jsonb) THEN
            RAISE EXCEPTION 'Unresolved gate review prevents LLM finalization' USING ERRCODE='23514'; END IF;
        SELECT * INTO p FROM "${flyway:defaultSchema}".analysis_llm_ledger WHERE id=(NEW.model_output_json->>'planRowId')::uuid;
        IF NEW.model_output_json->>'result_kind'='ELIGIBILITY_ONLY' THEN
            -- 11-10 자격 전용 결과: 채점 호출 없이 계획의 자격 판정만으로 닫는다. 자격 충족 계획과 이미 채점된 분석에는 쓸 수 없다.
            IF p.kind IS DISTINCT FROM 'PLAN' OR p.analysis_id<>NEW.id
               OR p.plan_id::text<>NEW.model_output_json->>'planId' OR p.plan_hash<>NEW.model_output_json->>'planHash'
               OR p.manifest_checksum<>NEW.execution_manifest_checksum
               OR NEW.model_output_json->>'manifestChecksum' IS DISTINCT FROM NEW.execution_manifest_checksum
               OR p.input_hash<>NEW.input_hash OR p.access_blocked_at IS NOT NULL OR p.purged_at IS NOT NULL
               OR COALESCE(p.plan_json#>>'{eligibility,summary}','') NOT IN ('COMPANY_INFO_REQUIRED','ACTION_REQUIRED','PARTICIPATION_RESTRICTED')
               OR NEW.eligibility_summary IS NOT DISTINCT FROM 'SATISFIED'
               OR EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_llm_ledger s WHERE s.analysis_id=NEW.id AND s.kind='CALL'
                         AND s.stage='SCORING' AND s.validation_status='VALIDATED') THEN
                RAISE EXCEPTION 'Eligibility-only result/plan mismatch' USING ERRCODE='23514'; END IF;
            NEW.adopted_plan_id:=p.id;
            NEW.recommendation_reason:=NULL;
            RETURN NEW;
        END IF;
        SELECT * INTO c FROM "${flyway:defaultSchema}".analysis_llm_ledger WHERE id=(NEW.model_output_json->>'scoringCallId')::uuid;
        IF p.kind IS DISTINCT FROM 'PLAN' OR c.kind IS DISTINCT FROM 'CALL' OR c.stage<>'SCORING'
           OR p.analysis_id<>NEW.id OR c.analysis_id<>NEW.id OR c.plan_row_id<>p.id
           OR p.plan_id::text<>NEW.model_output_json->>'planId' OR p.plan_hash<>NEW.model_output_json->>'planHash'
           OR p.manifest_checksum<>NEW.execution_manifest_checksum OR c.manifest_checksum<>p.manifest_checksum
           OR NEW.model_output_json->>'manifestChecksum' IS DISTINCT FROM NEW.execution_manifest_checksum
           OR p.input_hash<>NEW.input_hash OR c.validation_status<>'VALIDATED' OR c.access_blocked_at IS NOT NULL
           OR c.purged_at IS NOT NULL OR "${flyway:defaultSchema}".fn_be3_llm_sources_usable(NEW.id,c.source_refs_json) IS DISTINCT FROM true
           OR (c.validated_result_json-ARRAY['scoringRequestId','planHash']) IS DISTINCT FROM
              (NEW.model_output_json-ARRAY['schema_version','result_kind','planRowId','planId','planHash','manifestChecksum','scoringCallId']) THEN
            RAISE EXCEPTION 'LLM adopted result/plan/source mismatch' USING ERRCODE='23514'; END IF;
        NEW.adopted_plan_id:=p.id;
        -- 추천 이유는 채택된 채점 결과에서만 온다. 호출자가 넣은 값은 쓰지 않는다.
        NEW.recommendation_reason:=NEW.model_output_json#>>'{recommendationSummary,text}';
    ELSIF NEW.recommendation_reason IS NOT NULL THEN
        RAISE EXCEPTION 'Recommendation reason comes only from an adopted scoring result' USING ERRCODE='23514';
    ELSIF NEW.adopted_plan_id IS NOT NULL THEN
        RAISE EXCEPTION 'A running analysis has no adopted plan' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION "${flyway:defaultSchema}".fn_be3_result_guard() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE parent "${flyway:defaultSchema}".company_opportunity_analyses%ROWTYPE; old_status text; related_revision uuid;
        related_analysis uuid; related_profile uuid; parent_revision uuid; content_columns text[];
BEGIN
    -- 11-10 기업 이탈 정리(BE1 217 #2): 정리 무효화와 같은 트랜잭션의 소유자 작업만 사유·근거 내용 칸을 정해진 값으로 비운다.
    content_columns:=CASE TG_TABLE_NAME
        WHEN 'eligibility_results' THEN ARRAY['reason_text','company_value_json']
        WHEN 'requirement_results' THEN ARRAY['reason_text','missing_information_json']
        WHEN 'evaluation_preparation_results' THEN ARRAY['reason_text','missing_information_json']
        WHEN 'analysis_evidence_links' THEN ARRAY['reason_text','citation_json']
        ELSE ARRAY['reason_text'] END;
    IF TG_OP='UPDATE' AND fn_be3_is_table_owner(TG_RELID)
       AND COALESCE(current_setting('sai42.be3_abandonment_purge',true),'')<>'' THEN
        IF EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_invalidations purge_event
               WHERE purge_event.id=NULLIF(current_setting('sai42.be3_abandonment_purge',true),'')::uuid
                 AND purge_event.reason='COMPANY_ABANDONED' AND purge_event.company_id=(SELECT p.company_id FROM "${flyway:defaultSchema}".company_opportunity_analyses a JOIN "${flyway:defaultSchema}".company_profile_revisions p ON p.id=a.company_profile_revision_id WHERE a.id=OLD.analysis_id))
           AND (to_jsonb(NEW)-content_columns) IS NOT DISTINCT FROM (to_jsonb(OLD)-content_columns)
           AND NEW.reason_text='CONTENT_PURGED'
           AND (to_jsonb(NEW)->'company_value_json' IS NULL OR to_jsonb(NEW)->'company_value_json'='null'::jsonb)
           AND (to_jsonb(NEW)->'citation_json' IS NULL OR to_jsonb(NEW)->'citation_json'='null'::jsonb)
           AND (to_jsonb(NEW)->'missing_information_json' IS NULL OR to_jsonb(NEW)->'missing_information_json'='[]'::jsonb) THEN
            RETURN NEW;
        END IF;
    END IF;
    IF TG_OP<>'INSERT' THEN
        SELECT analysis_status INTO old_status FROM "${flyway:defaultSchema}".company_opportunity_analyses WHERE id=OLD.analysis_id FOR SHARE;
        IF old_status='SUCCEEDED' THEN
            RAISE EXCEPTION 'Children of successful analysis are immutable' USING ERRCODE='23514';
        END IF;
        IF TG_OP='DELETE' THEN RETURN OLD; END IF;
        IF NEW.analysis_id<>OLD.analysis_id THEN
            RAISE EXCEPTION 'Analysis result cannot be reparented' USING ERRCODE='23514';
        END IF;
    END IF;
    SELECT * INTO STRICT parent FROM "${flyway:defaultSchema}".company_opportunity_analyses WHERE id=NEW.analysis_id FOR SHARE;
    IF parent.content_purged_at IS NOT NULL THEN
        RAISE EXCEPTION 'Results of a purged analysis cannot be written' USING ERRCODE='23514';
    END IF;
    IF parent.analysis_status='SUCCEEDED' THEN
        RAISE EXCEPTION 'Children of successful analysis are immutable' USING ERRCODE='23514';
    END IF;
    CASE TG_TABLE_NAME
      WHEN 'eligibility_results' THEN
        SELECT opportunity_revision_id INTO related_revision FROM "${flyway:defaultSchema}".eligibility_rule WHERE id=NEW.eligibility_rule_id;
      WHEN 'requirement_results' THEN
        SELECT opportunity_revision_id INTO related_revision FROM "${flyway:defaultSchema}".requirement WHERE id=NEW.requirement_id;
      WHEN 'evaluation_preparation_results' THEN
        SELECT opportunity_revision_id INTO related_revision FROM "${flyway:defaultSchema}".evaluation_criterion WHERE id=NEW.evaluation_criterion_id;
      WHEN 'analysis_evidence_links' THEN
        IF NEW.eligibility_result_id IS NOT NULL THEN
            SELECT analysis_id INTO related_analysis FROM "${flyway:defaultSchema}".eligibility_results WHERE id=NEW.eligibility_result_id;
        ELSIF NEW.requirement_result_id IS NOT NULL THEN
            SELECT analysis_id INTO related_analysis FROM "${flyway:defaultSchema}".requirement_results WHERE id=NEW.requirement_result_id;
        ELSE
            SELECT analysis_id INTO related_analysis FROM "${flyway:defaultSchema}".evaluation_preparation_results WHERE id=NEW.evaluation_preparation_result_id;
        END IF;
        SELECT company_profile_revision_id INTO related_profile FROM "${flyway:defaultSchema}".company_profile_revision_evidence
        WHERE id=NEW.company_profile_revision_evidence_id;
        IF related_analysis IS DISTINCT FROM parent.id OR related_profile IS DISTINCT FROM parent.company_profile_revision_id THEN
            RAISE EXCEPTION 'Evidence/result belongs to another analysis/profile' USING ERRCODE='23514';
        END IF;
      ELSE NULL;
    END CASE;
    IF TG_TABLE_NAME IN ('eligibility_results','requirement_results','evaluation_preparation_results') THEN
        SELECT parent_opportunity_revision_id INTO parent_revision FROM "${flyway:defaultSchema}".opportunity_revision
        WHERE id=parent.opportunity_revision_id;
        IF related_revision IS NULL OR (related_revision<>parent.opportunity_revision_id
            AND related_revision IS DISTINCT FROM parent_revision) THEN
            RAISE EXCEPTION 'Result item belongs to another notice revision' USING ERRCODE='23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION fn_be3_append_only() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE content_columns text[];
BEGIN
    -- 11-10 기업 이탈 정리(BE1 217 #2): 추천 변경 사유·차이와 디스패치 본문만, 정리 무효화와 같은 트랜잭션의 소유자 작업이 비운다.
    -- 디스패치 본문은 원래 본문의 SHA-256만 남겨 같은 디스패치 ID 재전달 판별을 유지한다. 무효화 기록은 언제나 추가 전용이다.
    IF TG_OP='UPDATE' AND TG_TABLE_NAME IN ('recommendation_changes','analysis_job_dispatches') AND fn_be3_is_table_owner(TG_RELID)
       AND COALESCE(current_setting('sai42.be3_abandonment_purge',true),'')<>'' THEN
        content_columns:=CASE TG_TABLE_NAME WHEN 'recommendation_changes' THEN ARRAY['diff_json','change_reason'] ELSE ARRAY['request_payload_json'] END;
        IF EXISTS(SELECT FROM "${flyway:defaultSchema}".analysis_invalidations purge_event
               WHERE purge_event.id=NULLIF(current_setting('sai42.be3_abandonment_purge',true),'')::uuid
                 AND purge_event.reason='COMPANY_ABANDONED' AND purge_event.company_id=OLD.company_id)
           AND (to_jsonb(NEW)-content_columns) IS NOT DISTINCT FROM (to_jsonb(OLD)-content_columns)
           AND (TG_TABLE_NAME<>'recommendation_changes' OR (to_jsonb(NEW)->'diff_json'='null'::jsonb AND to_jsonb(NEW)->>'change_reason'='CONTENT_PURGED'))
           AND (TG_TABLE_NAME<>'analysis_job_dispatches' OR (to_jsonb(NEW)->'request_payload_json')=jsonb_build_object('contentPurgedPayloadSha256',
                encode(sha256(convert_to((to_jsonb(OLD)->'request_payload_json')::text,'UTF8')),'hex'))) THEN
            RETURN NEW;
        END IF;
    END IF;
    RAISE EXCEPTION '% is append-only', TG_TABLE_NAME USING ERRCODE='23514';
END;
$$;

CREATE OR REPLACE FUNCTION sp_invalidate_analyses(
    p_invalidation_id uuid,p_reason text,p_target_type text,p_target_id text,
    p_company_id uuid,p_producer text,p_occurred_at timestamptz,p_data_basis text DEFAULT NULL)
RETURNS integer LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE previous "${flyway:defaultSchema}".analysis_invalidations%ROWTYPE; revs uuid[]; before_ids uuid[]; after_ids uuid[];
        target record; affected integer; profile_cutoff bigint;
BEGIN
    IF p_target_type='COMPANY' AND (p_reason IS DISTINCT FROM 'COMPANY_ABANDONED'
        OR p_company_id IS NULL OR p_target_id IS DISTINCT FROM p_company_id::text
        OR p_data_basis IS DISTINCT FROM 'COMPANY_SHARED' OR p_producer IS DISTINCT FROM 'BE1') THEN
        RAISE EXCEPTION 'Invalid company abandonment scope' USING ERRCODE='23514';
    END IF;
    PERFORM "${flyway:defaultSchema}".fn_be3_lock_invalidation_id(p_invalidation_id);
    SELECT * INTO previous FROM "${flyway:defaultSchema}".analysis_invalidations WHERE id=p_invalidation_id;
    IF FOUND THEN
        IF (previous.reason,previous.target_type,previous.target_id,previous.company_id,
            previous.requested_by_module,previous.occurred_at,previous.data_basis) IS DISTINCT FROM
           (p_reason,p_target_type,p_target_id,p_company_id,p_producer,p_occurred_at,p_data_basis) THEN
            RAISE EXCEPTION 'Invalidation ID reused with a different request' USING ERRCODE='23514';
        END IF;
        RETURN previous.invalidated_analysis_count;
    END IF;
    SELECT array_agg(analysis_id ORDER BY analysis_id),array_agg(DISTINCT opportunity_revision_id)
    INTO before_ids,revs FROM "${flyway:defaultSchema}".fn_be3_invalidation_lock_targets(p_target_type,p_target_id,p_company_id);
    -- 11-10(BE1 합의): 공고·판 잠금은 공고 대상 무효화만 잡는다. 회사 범위 대상(COMPANY·COMPANY_DOCUMENT·COMPANY_PROFILE_ITEM·
    -- COMPANY_COLLECTED_ITEM·COMPANY_MEMBER)이 바꾸는 행은 모두 그 기업의 것이고, 같은 기업에 쓰는 최종화·공고 정정 무효화도
    -- 기업 행 FOR UPDATE를 잡아 기업 행 하나로 직렬화된다. BE1 최초 관리자 확정은 기업 행을 먼저 잠근 뒤 이 함수를 부르므로,
    -- 여기서 공고를 잠그면 BE2 공고 정정(공고 FOR UPDATE → 기업)과 교착할 수 있다. 기업 잠금 뒤 대상 재확인은 그대로 둔다.
    IF p_target_type='NOTICE' THEN
        -- Include versions with no pointer yet: block a concurrent first publication too.
        SELECT array_agg(id) INTO revs FROM "${flyway:defaultSchema}".opportunity_revision WHERE opportunity_id=p_target_id::uuid;
        PERFORM "${flyway:defaultSchema}".fn_be3_lock_revision_chain(revs,true);
        SELECT array_agg(analysis_id ORDER BY analysis_id) INTO after_ids
        FROM "${flyway:defaultSchema}".fn_be3_invalidation_lock_targets(p_target_type,p_target_id,p_company_id);
        IF NOT (COALESCE(after_ids,ARRAY[]::uuid[]) <@ COALESCE(before_ids,ARRAY[]::uuid[])) THEN
            RAISE EXCEPTION 'Invalidation targets changed before lower locks; retry' USING ERRCODE='40001';
        END IF;
    END IF;
    PERFORM c.id FROM "${flyway:defaultSchema}".companies c WHERE c.id=p_company_id OR c.id IN (
        SELECT company_id FROM "${flyway:defaultSchema}".fn_be3_invalidation_lock_targets(p_target_type,p_target_id,p_company_id))
        ORDER BY c.id FOR UPDATE;
    FOR target IN SELECT DISTINCT company_id,opportunity_id,data_basis
        FROM "${flyway:defaultSchema}".fn_be3_invalidation_lock_targets(p_target_type,p_target_id,p_company_id)
        ORDER BY company_id,opportunity_id,data_basis LOOP
        PERFORM "${flyway:defaultSchema}".fn_lock_company_opportunity_basis(target.company_id,target.opportunity_id,target.data_basis);
    END LOOP;
    PERFORM cr.id FROM "${flyway:defaultSchema}".current_recommendations cr WHERE cr.analysis_id=ANY(before_ids)
        ORDER BY cr.company_id,cr.opportunity_id,cr.data_basis FOR UPDATE;
    PERFORM a.id FROM "${flyway:defaultSchema}".company_opportunity_analyses a WHERE a.id=ANY(before_ids) ORDER BY a.id FOR UPDATE;
    SELECT array_agg(analysis_id ORDER BY analysis_id) INTO after_ids
    FROM "${flyway:defaultSchema}".fn_be3_invalidation_lock_targets(p_target_type,p_target_id,p_company_id);
    IF NOT (COALESCE(after_ids,ARRAY[]::uuid[]) <@ COALESCE(before_ids,ARRAY[]::uuid[])) THEN
        RAISE EXCEPTION 'Invalidation target set grew during locking; retry entire transaction' USING ERRCODE='40001';
    END IF;
    SELECT array_agg(analysis_id ORDER BY analysis_id) INTO after_ids
    FROM "${flyway:defaultSchema}".fn_be3_invalidation_targets(p_target_type,p_target_id,p_company_id);
    affected:=COALESCE(cardinality(after_ids),0);
    IF p_target_type='COMPANY' THEN
        SELECT COALESCE(max(revision_no),0) INTO profile_cutoff FROM "${flyway:defaultSchema}".company_profile_revisions
            WHERE company_id=p_company_id AND data_basis='COMPANY_SHARED';
    END IF;
    INSERT INTO "${flyway:defaultSchema}".analysis_invalidations
        (id,reason,target_type,target_id,company_id,data_basis,requested_by_module,
         invalidated_analysis_count,occurred_at,processed_at,abandoned_profile_revision_no)
    VALUES(p_invalidation_id,p_reason,p_target_type,p_target_id,p_company_id,p_data_basis,p_producer,
           affected,p_occurred_at,statement_timestamp(),profile_cutoff);
    UPDATE "${flyway:defaultSchema}".company_opportunity_analyses SET current_validity='INVALIDATED',invalidation_id=p_invalidation_id,
        invalidation_reason=p_reason,invalidated_at=statement_timestamp() WHERE id=ANY(after_ids);
    UPDATE "${flyway:defaultSchema}".current_recommendations SET publication_status='BLOCKED',blocked_at=statement_timestamp(),block_reason=p_reason
    WHERE analysis_id=ANY(after_ids);
    IF to_regprocedure('"${flyway:defaultSchema}".sp_be3_llm_purge(uuid,text,uuid,text,text,timestamp with time zone)') IS NOT NULL THEN
        PERFORM "${flyway:defaultSchema}".sp_be3_llm_purge(p_invalidation_id,p_reason,p_company_id,p_target_type,p_target_id,p_occurred_at);
    END IF;
    IF p_target_type='COMPANY' THEN
        -- Claim and cancellation both lock the parent job before touching its items.
        FOR target IN SELECT j.id FROM "${flyway:defaultSchema}".analysis_jobs j WHERE EXISTS (
            SELECT 1 FROM "${flyway:defaultSchema}".analysis_job_items i WHERE i.analysis_job_id=j.id
                AND i.company_id=p_company_id AND i.item_status IN ('QUEUED','PROCESSING'))
            ORDER BY j.id FOR UPDATE LOOP
            UPDATE "${flyway:defaultSchema}".analysis_jobs SET job_status='PROCESSING',
                started_at=COALESCE(started_at,statement_timestamp())
                WHERE id=target.id AND job_status='QUEUED';
            UPDATE "${flyway:defaultSchema}".analysis_job_items SET item_status='CANCELLED',error_code='COMPANY_ABANDONED',
                completed_at=GREATEST(clock_timestamp(),started_at),next_retry_at=NULL,updated_at=clock_timestamp()
                WHERE analysis_job_id=target.id AND company_id=p_company_id
                    AND item_status IN ('QUEUED','PROCESSING');
            -- Refresh counts even before the phase-2 job-count trigger is installed.
            UPDATE "${flyway:defaultSchema}".analysis_jobs j SET completed_notice_count=counts.ended,
                job_status=CASE WHEN counts.ended=counts.total THEN
                    CASE WHEN counts.failed>0 THEN 'FAILED' WHEN counts.total=counts.cancelled THEN 'CANCELLED' ELSE 'SUCCEEDED' END
                    ELSE j.job_status::text END,
                completed_at=CASE WHEN counts.ended=counts.total THEN clock_timestamp() ELSE j.completed_at END,
                error_code=CASE WHEN counts.ended=counts.total AND counts.failed>0 THEN 'ANALYSIS_ITEM_FAILED' ELSE j.error_code END
            FROM (SELECT count(*) AS total,count(*) FILTER (WHERE item_status IN ('SUCCEEDED','FAILED','CANCELLED')) AS ended,
                count(*) FILTER (WHERE item_status='CANCELLED') AS cancelled,count(*) FILTER (WHERE item_status='FAILED') AS failed
                FROM "${flyway:defaultSchema}".analysis_job_items WHERE analysis_job_id=target.id) counts
            WHERE j.id=target.id AND j.job_status='PROCESSING';
        END LOOP;
    END IF;
    IF p_target_type='COMPANY' THEN
        -- 11-10(BE1 217 #2): 정리된 기업의 분석 결과에서 회사·회원 내용을 비운다. 기업 공유·공개 기준 모두, 상태와 관계없이.
        -- 행·ID·상태·유효성·버전·해시는 남긴다. 가드는 이 트랜잭션 표시와 위 무효화 기록이 함께 있을 때만 비우기를 허용한다.
        PERFORM set_config('sai42.be3_abandonment_purge',p_invalidation_id::text,true);
        UPDATE "${flyway:defaultSchema}".eligibility_results r SET reason_text='CONTENT_PURGED',company_value_json=NULL
            FROM "${flyway:defaultSchema}".company_opportunity_analyses a JOIN "${flyway:defaultSchema}".company_profile_revisions p ON p.id=a.company_profile_revision_id
            WHERE r.analysis_id=a.id AND p.company_id=p_company_id AND a.content_purged_at IS NULL;
        UPDATE "${flyway:defaultSchema}".requirement_results r SET reason_text='CONTENT_PURGED',missing_information_json='[]'::jsonb
            FROM "${flyway:defaultSchema}".company_opportunity_analyses a JOIN "${flyway:defaultSchema}".company_profile_revisions p ON p.id=a.company_profile_revision_id
            WHERE r.analysis_id=a.id AND p.company_id=p_company_id AND a.content_purged_at IS NULL;
        UPDATE "${flyway:defaultSchema}".evaluation_preparation_results r SET reason_text='CONTENT_PURGED',missing_information_json='[]'::jsonb
            FROM "${flyway:defaultSchema}".company_opportunity_analyses a JOIN "${flyway:defaultSchema}".company_profile_revisions p ON p.id=a.company_profile_revision_id
            WHERE r.analysis_id=a.id AND p.company_id=p_company_id AND a.content_purged_at IS NULL;
        UPDATE "${flyway:defaultSchema}".analysis_evidence_links r SET reason_text='CONTENT_PURGED',citation_json=NULL
            FROM "${flyway:defaultSchema}".company_opportunity_analyses a JOIN "${flyway:defaultSchema}".company_profile_revisions p ON p.id=a.company_profile_revision_id
            WHERE r.analysis_id=a.id AND p.company_id=p_company_id AND a.content_purged_at IS NULL;
        UPDATE "${flyway:defaultSchema}".analysis_filter_results r SET reason_text='CONTENT_PURGED'
            FROM "${flyway:defaultSchema}".company_opportunity_analyses a JOIN "${flyway:defaultSchema}".company_profile_revisions p ON p.id=a.company_profile_revision_id
            WHERE r.analysis_id=a.id AND p.company_id=p_company_id AND a.content_purged_at IS NULL;
        UPDATE "${flyway:defaultSchema}".company_opportunity_analyses a SET fixed_input_json='{}'::jsonb,model_output_json=NULL,
                result_summary_json=NULL,primary_reason=NULL,recommendation_reason=NULL,content_purged_at=statement_timestamp()
            FROM "${flyway:defaultSchema}".company_profile_revisions p
            WHERE p.id=a.company_profile_revision_id AND p.company_id=p_company_id AND a.content_purged_at IS NULL;
        UPDATE "${flyway:defaultSchema}".recommendation_changes SET diff_json=NULL,change_reason='CONTENT_PURGED'
            WHERE company_id=p_company_id AND (diff_json IS NOT NULL OR change_reason<>'CONTENT_PURGED');
        UPDATE "${flyway:defaultSchema}".analysis_job_dispatches SET request_payload_json=jsonb_build_object('contentPurgedPayloadSha256',
                encode(sha256(convert_to(request_payload_json::text,'UTF8')),'hex'))
            WHERE company_id=p_company_id AND NOT (request_payload_json ? 'contentPurgedPayloadSha256');
        PERFORM set_config('sai42.be3_abandonment_purge','',true);
    END IF;
    RETURN affected;
END;
$$;

CREATE OR REPLACE FUNCTION sp_accept_reanalysis_request(
    p_dispatch_request_id uuid, p_producer text, p_company_id uuid, p_data_basis text,
    p_trigger_type text, p_change_type text,
    p_changed_resource_type text, p_changed_resource_id uuid, p_changed_resource_version bigint,
    p_source_profile_version bigint, p_source_notice_version_no bigint,
    p_application_context_json jsonb, p_rules_version text,
    p_requested_at timestamptz, p_request_payload_json jsonb,
    p_job_id uuid, p_targets jsonb)
RETURNS TABLE(accepted_job_id uuid, accepted_job_status text, accepted_disposition text)
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,"${flyway:defaultSchema}",pg_temp AS $$
DECLARE
    p_application_context_hash text;
    active_job record;
    existing "${flyway:defaultSchema}".analysis_job_dispatches%ROWTYPE;
    queued "${flyway:defaultSchema}".analysis_jobs%ROWTYPE;
    queued_item "${flyway:defaultSchema}".analysis_job_items%ROWTYPE;
    target "${flyway:defaultSchema}".be3_accept_target;
    targets "${flyway:defaultSchema}".be3_accept_target[];
    kept "${flyway:defaultSchema}".be3_accept_target[] := '{}';
    latest record;
    internal_trigger boolean := p_trigger_type IN ('ON_DEMAND_REQUESTED','SCHEDULED_DAILY_REFRESH');
    revs uuid[]; analysis_ids uuid[];
    stale_job uuid; stale_seq bigint; stale_count integer := 0; next_seq bigint;
    result_disposition text; result_job uuid;
    adoption_event boolean := p_trigger_type IN ('NOTICE_VERSION_READY','NOTICE_ANALYSIS_INPUT_CHANGED');
    event_unit uuid; event_parent uuid; event_transition uuid; event_seq bigint; event_bundle uuid; event_pointer bigint;
    current_quality record; adoption_state text;
BEGIN
    -- ERD 5장: normalize/reconstruct in the DB, then hash the normalized jsonb text (fn_be3_application_context_hash).
    p_application_context_json:="${flyway:defaultSchema}".fn_be3_normalize_application_context(p_application_context_json);
    p_application_context_hash:="${flyway:defaultSchema}".fn_be3_application_context_hash(p_application_context_json);
    -- 0. Argument contract.
    IF p_data_basis IS NULL OR p_data_basis NOT IN ('PUBLIC_ONLY','COMPANY_SHARED') THEN
        RAISE EXCEPTION 'Invalid dataBasis' USING ERRCODE='22023';
    END IF;
    IF p_trigger_type IS NULL OR p_requested_at IS NULL OR
       jsonb_typeof(p_application_context_json) IS DISTINCT FROM 'object' OR
       "${flyway:defaultSchema}".fn_check_application_context_json(p_application_context_json) IS DISTINCT FROM true OR
       p_application_context_hash IS NULL OR p_application_context_hash !~ '^[0-9a-f]{64}$' OR
       p_rules_version IS NULL OR btrim(p_rules_version)='' OR
       p_source_profile_version<=0 OR p_source_notice_version_no<=0 THEN
        RAISE EXCEPTION 'Valid trigger, timestamp, context, context hash, rules and positive source versions required' USING ERRCODE='22023';
    END IF;
    IF p_trigger_type='ON_DEMAND_REQUESTED' AND (p_data_basis<>'COMPANY_SHARED' OR p_company_id IS NULL) THEN
        RAISE EXCEPTION 'On-demand analysis requires COMPANY_SHARED and a company' USING ERRCODE='23514';
    END IF;
    IF (p_dispatch_request_id IS NULL) <> internal_trigger OR (p_dispatch_request_id IS NULL) <> (p_producer IS NULL) THEN
        RAISE EXCEPTION 'Outbox triggers carry dispatchRequestId and producer; BE3-internal triggers carry neither' USING ERRCODE='22023';
    END IF;
    IF p_dispatch_request_id IS NOT NULL AND jsonb_typeof(p_request_payload_json) IS DISTINCT FROM 'object' THEN
        RAISE EXCEPTION 'Dispatch acceptance stores the original 10.1 request body' USING ERRCODE='22023';
    END IF;
    IF jsonb_typeof(p_targets) IS DISTINCT FROM 'array' THEN
        RAISE EXCEPTION 'targets must be a JSON array of {itemId, companyId, opportunityId, targetNoticeVersionNo, targetProfileVersion}' USING ERRCODE='22023';
    END IF;

    -- 1. Dispatch idempotency: same dispatchRequestId -> DUPLICATE with the stored mapping, no new row (ERD 136).
    IF p_dispatch_request_id IS NOT NULL THEN
        PERFORM "${flyway:defaultSchema}".fn_be3_lock_dispatch_id(p_dispatch_request_id);
        SELECT * INTO existing FROM "${flyway:defaultSchema}".analysis_job_dispatches d WHERE d.dispatch_request_id=p_dispatch_request_id;
        IF FOUND THEN
            IF (existing.producer,existing.company_id,existing.data_basis,existing.trigger_type,existing.change_type,
                existing.source_profile_version,existing.source_notice_version_no) IS DISTINCT FROM
               (p_producer,p_company_id,p_data_basis,p_trigger_type,p_change_type,
                p_source_profile_version,p_source_notice_version_no) OR
               (existing.request_payload_json IS DISTINCT FROM p_request_payload_json AND
                existing.request_payload_json IS DISTINCT FROM jsonb_build_object('contentPurgedPayloadSha256',
                    encode(sha256(convert_to(p_request_payload_json::text,'UTF8')),'hex'))) THEN
                RAISE EXCEPTION 'dispatchRequestId reused with a different request' USING ERRCODE='23514';
            END IF;
            RETURN QUERY SELECT j.id,j.job_status::text,'DUPLICATE'::text FROM "${flyway:defaultSchema}".analysis_jobs j WHERE j.id=existing.analysis_job_id;
            RETURN;
        END IF;
    END IF;

    -- 2. Parse and validate the expanded targets (ERD 135: snapshot of 003/053 revision_no at acceptance).
    SELECT COALESCE(array_agg(ROW(t."itemId",t."companyId",t."opportunityId",t."targetNoticeVersionNo",t."targetProfileVersion")::"${flyway:defaultSchema}".be3_accept_target
                              ORDER BY t."companyId",t."opportunityId"),'{}')
    INTO targets
    FROM jsonb_to_recordset(p_targets) AS t("itemId" uuid,"companyId" uuid,"opportunityId" uuid,
                                           "targetNoticeVersionNo" bigint,"targetProfileVersion" bigint);
    IF EXISTS (SELECT 1 FROM unnest(targets) t WHERE t.item_id IS NULL OR t.company_id IS NULL OR t.opportunity_id IS NULL
               OR COALESCE(t.target_notice_version_no,1)<=0 OR COALESCE(t.target_profile_version,1)<=0) THEN
        RAISE EXCEPTION 'Each target requires itemId, companyId, opportunityId and positive snapshot versions' USING ERRCODE='22023';
    END IF;
    IF (SELECT count(*)<>count(DISTINCT (t.company_id,t.opportunity_id)) FROM unnest(targets) t) THEN
        RAISE EXCEPTION 'Duplicate company/notice target in one request' USING ERRCODE='22023';
    END IF;
    IF p_company_id IS NOT NULL AND EXISTS (SELECT 1 FROM unnest(targets) t WHERE t.company_id<>p_company_id) THEN
        RAISE EXCEPTION 'Targets must belong to the requesting company' USING ERRCODE='23514';
    END IF;
    -- ERD 111/135 (2026-10-28): the target version is a FINALIZED 003 revision_no; a DRAFT is never a snapshot.
    IF EXISTS (SELECT 1 FROM unnest(targets) t WHERE t.target_notice_version_no IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM "${flyway:defaultSchema}".opportunity_revision r WHERE r.opportunity_id=t.opportunity_id
              AND r.revision_no=t.target_notice_version_no AND r.revision_status='FINALIZED')) THEN
        RAISE EXCEPTION 'Unknown or unfinalized notice version snapshot' USING ERRCODE='23503';
    END IF;
    IF EXISTS (SELECT 1 FROM unnest(targets) t WHERE t.target_profile_version IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM "${flyway:defaultSchema}".company_profile_revisions p WHERE p.company_id=t.company_id AND p.revision_no=t.target_profile_version
              AND p.data_basis=p_data_basis AND p.content_purged_at IS NULL)) THEN
        -- 11-10(BE1 217 #1): 기업 이탈 정리로 내용을 비운 확정본(053 content_purged_at)은 없는 판으로 본다
        RAISE EXCEPTION 'Unknown profile version snapshot for this dataBasis' USING ERRCODE='23503';
    END IF;

    IF adoption_event THEN
        SELECT e.opportunity_id,r.parent_opportunity_revision_id,
               COALESCE(e.source_pointer_seq,(e.payload_json#>>'{ready,bundle,pointerSeq}')::bigint),
               COALESCE(h.adoption_bundle_id,(e.payload_json#>>'{ready,bundle,bundleId}')::uuid)
          INTO event_unit,event_parent,event_pointer,event_bundle
        FROM "${flyway:defaultSchema}".notice_outbox_events e
        JOIN "${flyway:defaultSchema}".opportunity_revision r ON r.id=e.aggregate_id AND r.opportunity_id=e.opportunity_id
        LEFT JOIN "${flyway:defaultSchema}".notice_adoption_pointer_history h
          ON h.opportunity_revision_id=r.parent_opportunity_revision_id AND h.pointer_seq=e.source_pointer_seq
        WHERE e.id=p_dispatch_request_id AND e.producer='BE2' AND p_producer='BE2' AND p_company_id IS NULL
          AND e.trigger_type=p_trigger_type AND e.data_basis=p_data_basis AND e.payload_json=p_request_payload_json
          AND r.id=p_changed_resource_id AND r.revision_no=p_source_notice_version_no
          AND r.revision_status='FINALIZED';
        IF NOT FOUND OR event_parent IS NULL OR event_pointer IS NULL OR event_bundle IS NULL OR EXISTS (
            SELECT 1 FROM unnest(targets) t WHERE t.opportunity_id<>event_unit
                OR t.target_notice_version_no IS DISTINCT FROM p_source_notice_version_no) THEN
            RAISE EXCEPTION 'Invalid READY or adoption event origin/targets' USING ERRCODE='23514';
        END IF;
        SELECT array_agg(r.id) INTO revs FROM "${flyway:defaultSchema}".opportunity_revision r WHERE r.opportunity_id=event_unit;
        PERFORM "${flyway:defaultSchema}".fn_be3_lock_revision_chain(COALESCE(revs,'{}'),false);
        SELECT p.overall_status,p.current_transition_seq,t.id AS transition_id,
               (o.record_status='CANCELLED' OR po.record_status='CANCELLED') AS cancelled
          INTO STRICT current_quality
        FROM "${flyway:defaultSchema}".opportunity_revision p
        JOIN "${flyway:defaultSchema}".opportunity po ON po.id=p.opportunity_id
        JOIN "${flyway:defaultSchema}".opportunity o ON o.id=event_unit
        JOIN "${flyway:defaultSchema}".processing_run t ON t.opportunity_revision_id=p.id
            AND t.event_type='QUALITY_TRANSITION' AND t.transition_seq=p.current_transition_seq
        WHERE p.id=event_parent;
        IF p_trigger_type='NOTICE_VERSION_READY' THEN
            event_transition:=(p_request_payload_json#>>'{ready,transition,transitionId}')::uuid;
            event_seq:=(p_request_payload_json#>>'{ready,transition,seq}')::bigint;
            IF event_parent IS DISTINCT FROM (p_request_payload_json#>>'{ready,transition,parentNoticeVersionId}')::uuid
               OR event_transition IS NULL OR event_transition IS DISTINCT FROM (p_request_payload_json#>>'{ready,eventId}')::uuid
               OR event_seq IS NULL OR event_seq>current_quality.current_transition_seq
               OR (event_seq=current_quality.current_transition_seq AND event_transition<>current_quality.transition_id) THEN
                RAISE EXCEPTION 'READY transition identity mismatch' USING ERRCODE='23514';
            END IF;
        END IF;
        IF current_quality.cancelled OR EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".opportunity_revision r
            WHERE r.opportunity_id=event_unit AND r.revision_status='FINALIZED' AND r.revision_no>p_source_notice_version_no)
            OR event_seq<current_quality.current_transition_seq THEN
            RETURN QUERY SELECT NULL::uuid,NULL::text,'STALE_IGNORED'::text;
            RETURN;
        END IF;
        PERFORM 1 FROM "${flyway:defaultSchema}".notice_adoption_pointer WHERE opportunity_revision_id=event_parent FOR SHARE;
        SELECT "${flyway:defaultSchema}".fn_be2_check_current_adoption(event_parent,event_pointer,event_bundle,
            (SELECT b.content_hash FROM "${flyway:defaultSchema}".notice_adoption_bundle b
                WHERE b.id=event_bundle AND b.opportunity_revision_id=event_parent)) INTO adoption_state;
        IF adoption_state='POINTER_ADVANCED' OR (adoption_state='MATCHES' AND current_quality.overall_status<>'READY') THEN
            RETURN QUERY SELECT NULL::uuid,NULL::text,'STALE_IGNORED'::text;
            RETURN;
        END IF;
        IF adoption_state IS DISTINCT FROM 'MATCHES' THEN
            RAISE EXCEPTION 'Current adoption does not match the event' USING ERRCODE='23514';
        END IF;
    END IF;

    -- 3. ERD 5.3 lock order: notice chain (only when validity changes) -> companies -> sorted company/notice/basis locks.
    IF cardinality(targets)>0 THEN
        -- Cancellation must serialize even when change_type is NULL/ADDED.
        SELECT array_agg(r.id) INTO revs FROM "${flyway:defaultSchema}".opportunity_revision r
        WHERE r.opportunity_id IN (SELECT t.opportunity_id FROM unnest(targets) t);
        PERFORM "${flyway:defaultSchema}".fn_be3_lock_revision_chain(COALESCE(revs,'{}'),false);
        IF EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".opportunity o JOIN unnest(targets) t ON t.opportunity_id=o.id
                   WHERE o.record_status='CANCELLED') THEN
            RAISE EXCEPTION 'Cancelled notice cannot accept analysis' USING ERRCODE='23514';
        END IF;
        PERFORM c.id FROM "${flyway:defaultSchema}".companies c WHERE c.id IN (SELECT t.company_id FROM unnest(targets) t) ORDER BY c.id FOR UPDATE;
        FOR target IN SELECT * FROM unnest(targets) t ORDER BY t.company_id,t.opportunity_id LOOP
            PERFORM "${flyway:defaultSchema}".fn_lock_company_opportunity_basis(target.company_id,target.opportunity_id,p_data_basis);
        END LOOP;
    END IF;

    -- 4. B-1: PUBLIC_ONLY expands only to companies that still have an active admin candidate (checked under lock).
    IF p_data_basis='PUBLIC_ONLY' THEN
        SELECT COALESCE(array_agg(t ORDER BY t.company_id,t.opportunity_id),'{}') INTO targets
        FROM unnest(targets) t WHERE "${flyway:defaultSchema}".fn_be3_has_active_admin_candidate(t.company_id);
    END IF;
    -- 프로필을 먼저 본다(둘 다 낡았으면 프로필 미확정으로 분류, 기존 Java 분류와 같음)
    IF p_source_profile_version IS NOT NULL AND EXISTS (SELECT 1 FROM unnest(targets) t WHERE
          t.target_profile_version IS NULL OR t.target_profile_version<p_source_profile_version) THEN
        RAISE EXCEPTION 'Expanded target snapshot is older than the triggering source version'
            USING ERRCODE='23514', HINT='BE3_TARGET_PROFILE_BEHIND';
    END IF;
    IF p_source_notice_version_no IS NOT NULL AND EXISTS (SELECT 1 FROM unnest(targets) t WHERE
          t.target_notice_version_no IS NULL OR t.target_notice_version_no<p_source_notice_version_no) THEN
        RAISE EXCEPTION 'Expanded target snapshot is older than the triggering source version'
            USING ERRCODE='23514', HINT='BE3_TARGET_NOTICE_BEHIND';
    END IF;

    -- Same company/notice/basis lock also covers PROCESSING reuse, not only queued-job merging.
    IF p_trigger_type='ON_DEMAND_REQUESTED' AND cardinality(targets)=1 THEN
        target:=targets[1];
        SELECT j.id,j.job_status INTO active_job
        FROM "${flyway:defaultSchema}".analysis_job_items i JOIN "${flyway:defaultSchema}".analysis_jobs j ON j.id=i.analysis_job_id
        WHERE i.company_id=target.company_id AND i.opportunity_id=target.opportunity_id AND i.data_basis=p_data_basis
          AND i.target_notice_version_no IS NOT DISTINCT FROM target.target_notice_version_no
          AND i.target_profile_version IS NOT DISTINCT FROM target.target_profile_version
          AND i.item_status IN ('QUEUED','PROCESSING') AND j.job_status IN ('QUEUED','PROCESSING')
          AND j.application_context_hash=p_application_context_hash AND j.rules_version=p_rules_version
          AND j.application_context_json=p_application_context_json
        ORDER BY i.request_sequence DESC LIMIT 1;
        IF FOUND THEN
            RETURN QUERY SELECT active_job.id,active_job.job_status::text,'DUPLICATE'::text;
            RETURN;
        END IF;
    END IF;

    -- 5. Stale ordering (API 10.1, ERD 111): compare sourceVersions with the latest accepted item of the same
    --    comparison key (company, basis, notice) inside the same context hash + rules_version.
    FOR target IN SELECT * FROM unnest(targets) t ORDER BY t.company_id,t.opportunity_id LOOP
        SELECT i.analysis_job_id,i.request_sequence,i.target_notice_version_no,i.target_profile_version,
               j.application_context_json AS context_json INTO latest
        FROM "${flyway:defaultSchema}".analysis_job_items i JOIN "${flyway:defaultSchema}".analysis_jobs j ON j.id=i.analysis_job_id
        WHERE i.company_id=target.company_id AND i.opportunity_id=target.opportunity_id AND i.data_basis=p_data_basis
          AND j.application_context_hash=p_application_context_hash AND j.rules_version=p_rules_version
        ORDER BY i.request_sequence DESC LIMIT 1;
        IF FOUND AND latest.context_json<>p_application_context_json THEN
            RAISE EXCEPTION 'Context hash collision: same hash with a different normalized context is not compared or merged' USING ERRCODE='23514';
        END IF;
        IF FOUND AND NOT adoption_event AND (p_source_profile_version IS NOT NULL OR p_source_notice_version_no IS NOT NULL)
           AND (p_source_profile_version IS NULL OR
                (latest.target_profile_version IS NOT NULL AND p_source_profile_version<=latest.target_profile_version))
           AND (p_source_notice_version_no IS NULL OR
                (latest.target_notice_version_no IS NOT NULL AND p_source_notice_version_no<=latest.target_notice_version_no)) THEN
            stale_count:=stale_count+1;
            IF stale_job IS NULL OR latest.request_sequence>stale_seq THEN
                stale_job:=latest.analysis_job_id; stale_seq:=latest.request_sequence;
            END IF;
        ELSE
            kept:=kept||target;
        END IF;
    END LOOP;
    targets:=kept;

    -- 6. Disposition.
    IF cardinality(targets)=0 AND stale_count>0 THEN
        result_disposition:='STALE_IGNORED'; result_job:=stale_job;   -- latest job already covering this scope
    ELSE
        result_disposition:='CREATED';
        IF p_company_id IS NOT NULL THEN
            -- Serialize job creation per queue key so uqx_analysis_jobs_queued never races between two acceptances.
            PERFORM "${flyway:defaultSchema}".fn_be3_lock_job_queue_key(p_company_id,p_data_basis,p_application_context_hash,p_rules_version);
            SELECT * INTO queued FROM "${flyway:defaultSchema}".analysis_jobs j
            WHERE j.company_id=p_company_id AND j.data_basis=p_data_basis AND j.application_context_hash=p_application_context_hash
              AND j.rules_version=p_rules_version AND j.job_status='QUEUED' FOR UPDATE;
            IF FOUND THEN
                IF queued.application_context_json<>p_application_context_json THEN
                    RAISE EXCEPTION 'Context hash collision: same hash with a different normalized context is not merged' USING ERRCODE='23514';
                END IF;
                result_disposition:='MERGED'; result_job:=queued.id;
            END IF;
        END IF;
        IF result_disposition='CREATED' THEN
            IF p_job_id IS NULL THEN RAISE EXCEPTION 'jobId is required to create a job' USING ERRCODE='22023'; END IF;
            INSERT INTO "${flyway:defaultSchema}".analysis_jobs
                (id,company_id,data_basis,trigger_type,change_type,changed_resource_type,changed_resource_id,changed_resource_version,
                 source_profile_version,source_notice_version_no,application_context_json,rules_version,requested_at,application_context_hash)
            VALUES (p_job_id,p_company_id,p_data_basis,p_trigger_type,p_change_type,p_changed_resource_type,p_changed_resource_id,
                    p_changed_resource_version,p_source_profile_version,p_source_notice_version_no,p_application_context_json,
                    p_rules_version,p_requested_at,p_application_context_hash);
            result_job:=p_job_id;
        END IF;
        FOR target IN SELECT * FROM unnest(targets) t ORDER BY t.company_id,t.opportunity_id LOOP
            -- An identical queued target is idempotent. A newer input must not be silently lost.
            IF result_disposition='MERGED' THEN
                SELECT * INTO queued_item FROM "${flyway:defaultSchema}".analysis_job_items i
                WHERE i.analysis_job_id=result_job AND i.company_id=target.company_id AND i.opportunity_id=target.opportunity_id
                FOR UPDATE;
                IF FOUND THEN
                    IF (GREATEST(queued_item.target_notice_version_no,target.target_notice_version_no),
                        GREATEST(queued_item.target_profile_version,target.target_profile_version)) IS DISTINCT FROM
                       (queued_item.target_notice_version_no,queued_item.target_profile_version) THEN
                        SELECT COALESCE(max(i.request_sequence),0)+1 INTO next_seq FROM "${flyway:defaultSchema}".analysis_job_items i
                        WHERE i.company_id=target.company_id AND i.opportunity_id=target.opportunity_id AND i.data_basis=p_data_basis;
                        UPDATE "${flyway:defaultSchema}".analysis_job_items SET
                            target_notice_version_no=GREATEST(queued_item.target_notice_version_no,target.target_notice_version_no),
                            target_profile_version=GREATEST(queued_item.target_profile_version,target.target_profile_version),
                            request_sequence=next_seq WHERE id=queued_item.id;
                    END IF;
                    CONTINUE;
                END IF;
            END IF;
            SELECT COALESCE(max(i.request_sequence),0)+1 INTO next_seq FROM "${flyway:defaultSchema}".analysis_job_items i
            WHERE i.company_id=target.company_id AND i.opportunity_id=target.opportunity_id AND i.data_basis=p_data_basis;
            INSERT INTO "${flyway:defaultSchema}".analysis_job_items
                (id,analysis_job_id,company_id,opportunity_id,data_basis,target_notice_version_no,target_profile_version,request_sequence)
            VALUES (target.item_id,result_job,target.company_id,target.opportunity_id,p_data_basis,
                    target.target_notice_version_no,target.target_profile_version,next_seq);
        END LOOP;
        -- API 4.7 / tg_current_validity_transition: a MODIFIED source turns the current published result into REVIEW_REQUIRED
        -- at acceptance. ADDED keeps validity; REMOVED was already invalidated synchronously (API 10.2).
        IF p_change_type='MODIFIED' AND cardinality(targets)>0 THEN
            PERFORM cr.id FROM "${flyway:defaultSchema}".current_recommendations cr
            JOIN unnest(targets) t ON t.company_id=cr.company_id AND t.opportunity_id=cr.opportunity_id
            WHERE cr.data_basis=p_data_basis ORDER BY cr.company_id,cr.opportunity_id,cr.data_basis FOR UPDATE OF cr;
            SELECT array_agg(a.id ORDER BY a.id) INTO analysis_ids FROM "${flyway:defaultSchema}".current_recommendations cr
            JOIN unnest(targets) t ON t.company_id=cr.company_id AND t.opportunity_id=cr.opportunity_id
            JOIN "${flyway:defaultSchema}".company_opportunity_analyses a ON a.id=cr.analysis_id
            WHERE cr.data_basis=p_data_basis AND a.publication_outcome='PUBLISHED' AND a.current_validity='CURRENT';
            PERFORM a.id FROM "${flyway:defaultSchema}".company_opportunity_analyses a WHERE a.id=ANY(COALESCE(analysis_ids,'{}')) ORDER BY a.id FOR UPDATE;
            UPDATE "${flyway:defaultSchema}".company_opportunity_analyses a SET current_validity='REVIEW_REQUIRED'
            WHERE a.id=ANY(COALESCE(analysis_ids,'{}')) AND a.publication_outcome='PUBLISHED' AND a.current_validity='CURRENT';
        END IF;
        -- API 4.9 / ERD 111: no expanded target (e.g. PUBLIC_ONLY without candidates) succeeds with no results.
        IF result_disposition='CREATED' AND cardinality(targets)=0 THEN
            UPDATE "${flyway:defaultSchema}".analysis_jobs SET job_status='PROCESSING',started_at=statement_timestamp() WHERE id=result_job;
            UPDATE "${flyway:defaultSchema}".analysis_jobs SET job_status='SUCCEEDED',completed_at=GREATEST(statement_timestamp(),p_requested_at) WHERE id=result_job;
        END IF;
    END IF;

    -- 7. Dispatch ledger (append-only; BE3-internal triggers have no outbox dispatch).
    IF p_dispatch_request_id IS NOT NULL THEN
        INSERT INTO "${flyway:defaultSchema}".analysis_job_dispatches
            (dispatch_request_id,analysis_job_id,producer,disposition,company_id,data_basis,trigger_type,change_type,
             source_profile_version,source_notice_version_no,request_payload_json,received_at)
        VALUES (p_dispatch_request_id,result_job,p_producer,result_disposition,p_company_id,p_data_basis,p_trigger_type,p_change_type,
                p_source_profile_version,p_source_notice_version_no,p_request_payload_json,statement_timestamp());
    END IF;
    RETURN QUERY SELECT j.id,j.job_status::text,result_disposition FROM "${flyway:defaultSchema}".analysis_jobs j WHERE j.id=result_job;
END;
$$;

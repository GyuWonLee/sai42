package a509.sai42.recommendation.repository;
import java.math.BigDecimal;
import java.util.*;
import org.springframework.jdbc.core.namedparam.*;
import org.springframework.stereotype.Repository;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.recommendation.dto.RecommendationFilters;
import a509.sai42.recommendation.service.RecommendationRankingPolicy.Key;
@Repository
public class RecommendationListQueryRepository {
    private final NamedParameterJdbcTemplate jdbc;
    public RecommendationListQueryRepository(NamedParameterJdbcTemplate jdbc) { this.jdbc=jdbc; }
    /** @param parentNoticeId 분석한 신청 단위의 소속 공고(ANNOUNCEMENT) id. 부모 버전을 찾지 못하면 null(BE2·FE 11-13, 7.1 공고 id와 잇기) */
    public record Row(UUID recommendationId,UUID noticeId,UUID noticeVersionId,UUID profileRevisionId,UUID analysisId,
                      String group,String eligibility,String taskFit,String summaryJson,String primaryReason,String validity,
                      long analysisVersion,Key key,UUID parentNoticeId) {
        public Row(UUID recommendationId,UUID noticeId,UUID noticeVersionId,UUID profileRevisionId,UUID analysisId,
                   String group,String eligibility,String taskFit,String summaryJson,String primaryReason,String validity,
                   long analysisVersion,Key key) {
            this(recommendationId,noticeId,noticeVersionId,profileRevisionId,analysisId,group,eligibility,taskFit,summaryJson,primaryReason,
                validity,analysisVersion,key,null);
        }
    }
    /** @param queued 대기 중 분석 수(대상 공고가 아직 없는 대기 접수 포함), @param processing 실행 중 분석 수 */
    public record Pending(int queued,int processing) {}
    /**
     * 회사·근거 범위의 진행 중 분석 수(8.1 {@code analysisState}, FE가 20초마다 다시 부른다).
     * 항목(111)·접수(109) 모두 대기·실행 중인 행만 담는 회사 범위 부분 색인({@code ix_aji_company_pending},
     * {@code ix_analysis_jobs_company_pending}, V202611102030_03)을 탄다.
     * 대상 공고가 아직 정해지지 않은 대기 접수(프로필·분류 미준비로 항목이 0개인 접수)는 대기 1건으로 센다.
     */
    public Pending pending(UUID company,DataBasis basis) {
        return jdbc.queryForObject("""
            SELECT (SELECT count(*) FROM analysis_job_items i
                    WHERE i.item_status='QUEUED' AND i.company_id=:company AND i.data_basis=:basis)
                 + (SELECT count(*) FROM analysis_jobs j
                    WHERE j.company_id=:company AND j.data_basis=:basis AND j.job_status IN ('QUEUED','PROCESSING')
                      AND NOT EXISTS (SELECT 1 FROM analysis_job_items i WHERE i.analysis_job_id=j.id)) AS queued,
                   (SELECT count(*) FROM analysis_job_items i
                    WHERE i.item_status='PROCESSING' AND i.company_id=:company AND i.data_basis=:basis) AS processing
            """,new MapSqlParameterSource("company",company).addValue("basis",basis.name()),
            (r,row)->new Pending(r.getInt("queued"),r.getInt("processing")));
    }
    /** 자격 조건 수(해당 없음 제외)와 그중 충족 수(102). */
    public record EligibilityCount(int satisfied,int total) {}
    /** 직접·부분 관련 과업 결과(103)와 9.6이 그 과업에 연결한 회사 실적 ID({@code input_refs_json} COMPANY_PROJECT). */
    public record RelatedTask(UUID resultId,Set<UUID> projectIds) {}
    public record CardFacts(EligibilityCount eligibility,List<RelatedTask> relatedTasks) {}
    /** 8.1 카드 보조 값(FE 11-11 요청). 분석마다 하나씩, 결과 행이 없으면 0건으로 준다. */
    /** 카드 추천 이유를 만들 과업 비교 요약: 관련도가 가장 높은 과업 결과와 그 관련도, 관련 실적이 있는 과업 수, 비교한 과업 수. */
    public record TaskReason(UUID resultId,String relevance,int matched,int comparable) {}
    /**
     * 분석마다 관련도가 가장 높은(같은 종류 > 일부 겹침 > 간접) 과업 결과 하나. 관련 실적이 있는 과업이 없으면 넣지 않는다.
     * 같은 관련도면 결과 id가 작은 것을 고른다.
     */
    public Map<UUID,TaskReason> taskReasons(Collection<UUID> analyses) {
        Map<UUID,TaskReason> result=new HashMap<>();
        if(analyses.isEmpty()) return result;
        jdbc.query("""
            SELECT DISTINCT ON (rr.analysis_id) rr.analysis_id, rr.id, rr.relevance_status,
                   count(*) FILTER (WHERE rr.relevance_status IN ('DIRECT','PARTIAL','INDIRECT')) OVER w matched,
                   count(*) FILTER (WHERE rr.comparable) OVER w comparable
            FROM requirement_results rr
            WHERE rr.analysis_id IN (:analyses)
            WINDOW w AS (PARTITION BY rr.analysis_id)
            ORDER BY rr.analysis_id,
                     CASE rr.relevance_status WHEN 'DIRECT' THEN 0 WHEN 'PARTIAL' THEN 1 WHEN 'INDIRECT' THEN 2 ELSE 3 END, rr.id
            """,new MapSqlParameterSource("analyses",analyses),(org.springframework.jdbc.core.RowCallbackHandler) r->{
                String relevance=r.getString("relevance_status");
                // 비교 불가 과업은 관련도가 NULL이다(V202611121600_03). 그런 행만 있는 분석은 DISTINCT ON이 NULL 행을 고르고,
                // Set.of(...).contains(null)은 NPE라 목록 전체가 실패했다(운영 11-17 19:56). NULL은 카드 이유 없음으로 둔다
                if(relevance==null || !Set.of("DIRECT","PARTIAL","INDIRECT").contains(relevance)) return;
                result.put(r.getObject("analysis_id",UUID.class),
                    new TaskReason(r.getObject("id",UUID.class),relevance,r.getInt("matched"),r.getInt("comparable")));
            });
        return result;
    }
    public Map<UUID,CardFacts> cardFacts(Collection<UUID> analyses) {
        Map<UUID,EligibilityCount> counts=new HashMap<>(); Map<UUID,List<RelatedTask>> tasks=new HashMap<>();
        if(analyses.isEmpty()) return Map.of();
        var args=new MapSqlParameterSource("analyses",analyses);
        jdbc.query("""
            SELECT er.analysis_id, count(*) FILTER (WHERE NOT er.is_not_applicable) total,
                   count(*) FILTER (WHERE NOT er.is_not_applicable AND er.judgment_status='SATISFIED') satisfied
            FROM eligibility_results er LEFT JOIN v_be3_eligibility_rule r ON r.id=er.eligibility_rule_id
            -- 11-14: 묶음(010 LOGICAL) 판정 줄은 세지 않는다. 잎 조건만 "N개 중 M개"에 든다
            WHERE er.analysis_id IN (:analyses) AND r.rule_kind IS DISTINCT FROM 'LOGICAL'
            GROUP BY er.analysis_id
            """,args,(org.springframework.jdbc.core.RowCallbackHandler) r->counts.put(r.getObject("analysis_id",UUID.class),
                new EligibilityCount(r.getInt("satisfied"),r.getInt("total"))));
        jdbc.query("""
            SELECT rr.analysis_id, rr.id, ref->>'id' project_id
            FROM requirement_results rr
            LEFT JOIN LATERAL jsonb_array_elements(rr.input_refs_json) ref ON ref->>'type'='COMPANY_PROJECT'
            WHERE rr.analysis_id IN (:analyses) AND rr.relevance_status IN ('DIRECT','PARTIAL')
            ORDER BY rr.analysis_id, rr.id
            """,args,(org.springframework.jdbc.core.RowCallbackHandler) r->{
                var list=tasks.computeIfAbsent(r.getObject("analysis_id",UUID.class),k->new ArrayList<>());
                UUID id=r.getObject("id",UUID.class); String project=r.getString("project_id");
                if(list.isEmpty() || !list.getLast().resultId().equals(id)) list.add(new RelatedTask(id,new HashSet<>()));
                if(project!=null) list.getLast().projectIds().add(UUID.fromString(project));
            });
        Map<UUID,CardFacts> result=new HashMap<>();
        for(UUID analysis:analyses) result.put(analysis,new CardFacts(counts.getOrDefault(analysis,new EligibilityCount(0,0)),
            tasks.getOrDefault(analysis,List.of()).stream().map(t->new RelatedTask(t.resultId(),Set.copyOf(t.projectIds()))).toList()));
        return result;
    }
    public List<Row> page(UUID company,DataBasis basis,RecommendationFilters filters,Key after,int size) {
        if(size<1 || size>100) throw new IllegalArgumentException();
        if(!filters.includesPublished() || filters.visibleGroups().isEmpty()) return List.of();
        MapSqlParameterSource args=new MapSqlParameterSource().addValue("company",company).addValue("basis",basis.name())
            .addValue("groups",filters.visibleGroups()).addValue("validities",filters.validities().isEmpty()?List.of("CURRENT","REVIEW_REQUIRED"):filters.validities())
            .addValue("size",size);
        String boundary="";
        if(after!=null) {
            args.addValue("unscored",after.officialScore()==null?1:0)
                .addValue("official", after.officialScore()==null?BigDecimal.ZERO:after.officialScore().negate())
                .addValue("bonus", after.bonusScore().negate()).addValue("notice", after.noticeId());
            boundary = " WHERE ROW(CASE WHEN official_score IS NULL THEN 1 ELSE 0 END, -COALESCE(official_score,0), -bonus_score, opportunity_id) "
                + "> ROW(:unscored::integer, :official::numeric, :bonus::numeric, :notice::uuid) ";
        }
        return jdbc.query("""
            WITH ranked AS (
              SELECT cr.id recommendation_id,a.id analysis_id,cr.opportunity_id,a.opportunity_revision_id,
                a.company_profile_revision_id,a.recommendation_group,a.eligibility_summary,a.task_fit_summary,
                a.result_summary_json::text summary,a.primary_reason,a.current_validity,a.analysis_version,
                official.total AS official_score, bonus.total AS bonus_score,
                -- 신청 단위 분석이면 소속 공고 id(부모 공고 버전의 공고). 공고 단위면 null
                parent.opportunity_id AS parent_notice_id
              FROM current_recommendations cr JOIN company_opportunity_analyses a ON a.id=cr.analysis_id
              LEFT JOIN opportunity_revision ar ON ar.id=a.opportunity_revision_id
              LEFT JOIN opportunity_revision parent ON parent.id=ar.parent_opportunity_revision_id
              JOIN v_current_recommendation_detail v ON v.company_id=cr.company_id AND v.opportunity_id=cr.opportunity_id
                AND v.data_basis=cr.data_basis AND v.analysis_id=cr.analysis_id
              CROSS JOIN LATERAL (
                SELECT SUM(CASE WHEN value->>'status'='EVALUATED' AND jsonb_typeof(value->'score')='number'
                                THEN (value->>'score')::numeric END) total,
                       -- 평가 불가 항목은 점수에서 빼고 목록에 남긴다(FE 11-12: "평가 불가 N개 항목(M점) 제외"). 모양이 틀린 항목이 있으면 뺀다
                       COUNT(*) FILTER (WHERE (value->>'status'='EVALUATED' AND jsonb_typeof(value->'score')='number')
                           OR value->>'status'='NOT_EVALUABLE') = COUNT(*) complete
                FROM jsonb_array_elements(CASE WHEN jsonb_typeof(a.model_output_json->'officialScores')='array'
                    THEN a.model_output_json->'officialScores' ELSE '[]'::jsonb END)
              ) official
              CROSS JOIN LATERAL (
                SELECT COALESCE(SUM(CASE WHEN value->>'status'='EVALUATED' AND jsonb_typeof(value->'score')='number'
                                        THEN (value->>'score')::numeric END), 0) total
                FROM jsonb_array_elements(CASE WHEN jsonb_typeof(a.model_output_json->'bonusScores')='array'
                    THEN a.model_output_json->'bonusScores' ELSE '[]'::jsonb END)
              ) bonus
              WHERE a.adopted_plan_id IS NOT NULL AND (
                  -- 11-17: 자격 정보 필요(판정 불가)여도 채점한 분석은 점수와 함께 올린다(추천 그룹은 확인 후 검토·보완 필요)
                  (a.eligibility_summary IN ('SATISFIED','COMPANY_INFO_REQUIRED') AND a.model_output_json->>'result_kind'='LLM_ASSESSMENT'
                    AND official.complete AND official.total IS NOT NULL)
                  OR (a.model_output_json->>'result_kind' IN ('ELIGIBILITY_ONLY','NOT_SCORED')
                    AND a.eligibility_summary IN ('SATISFIED','SOURCE_REVIEW_REQUIRED','COMPANY_INFO_REQUIRED','ACTION_REQUIRED')
                    AND official.complete AND official.total IS NULL AND bonus.total=0))
                AND cr.company_id=:company AND cr.data_basis=:basis AND a.data_basis=cr.data_basis
                AND v.is_exposable IS TRUE AND cr.publication_status='VISIBLE' AND a.analysis_status='SUCCEEDED'
                AND a.publication_outcome='PUBLISHED' AND a.current_validity IN (:validities)
                -- 증명된 빈 과업(NO_CORE_TASKS)은 분석 상세에만 두고 추천 목록에는 올리지 않는다(BE2 11-08 합의)
                AND a.primary_reason IS DISTINCT FROM 'NO_CORE_TASKS'
                AND a.current_validity IN ('CURRENT','REVIEW_REQUIRED') AND a.recommendation_group IN (:groups)
            ) SELECT * FROM ranked
            """+boundary+" ORDER BY (official_score IS NULL), -official_score, -bonus_score, opportunity_id LIMIT :size",
            args,(r,n)->new Row(r.getObject("recommendation_id",UUID.class),r.getObject("opportunity_id",UUID.class),
                r.getObject("opportunity_revision_id",UUID.class),r.getObject("company_profile_revision_id",UUID.class),
                r.getObject("analysis_id",UUID.class),r.getString("recommendation_group"),r.getString("eligibility_summary"),
                r.getString("task_fit_summary"),r.getString("summary"),r.getString("primary_reason"),r.getString("current_validity"),r.getLong("analysis_version"),
                new Key(r.getBigDecimal("official_score"), r.getBigDecimal("bonus_score"),
                    r.getObject("opportunity_id", UUID.class)),r.getObject("parent_notice_id",UUID.class)));
    }

}

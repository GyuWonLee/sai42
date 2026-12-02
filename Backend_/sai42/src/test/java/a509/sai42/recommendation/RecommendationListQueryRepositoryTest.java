package a509.sai42.recommendation;
import java.util.*;
import java.math.BigDecimal;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.*;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.recommendation.dto.RecommendationFilters;
import a509.sai42.recommendation.repository.RecommendationListQueryRepository;
import a509.sai42.recommendation.service.RecommendationRankingPolicy;
import static org.junit.jupiter.api.Assertions.*;
@Testcontainers
class RecommendationListQueryRepositoryTest {
    @Test void publishedUnscoredResultsAreReturnedAfterScoredZeroAndPaginateWithoutOmission() {
        UUID zero=insert("FIT_REVIEW",null,"0","CURRENT",true,"COMPANY_SHARED");
        UUID scored=insert("PRIORITY_REVIEW",null,"85","CURRENT",true,"COMPANY_SHARED");
        UUID first=insertUnscored("ELIGIBILITY_ONLY","SOURCE_REVIEW_REQUIRED",true);
        UUID second=insertUnscored("NOT_SCORED","SATISFIED",true);
        var allRows=repository.page(company,DataBasis.COMPANY_SHARED,all,null,100);
        assertEquals(List.of(scored,zero),allRows.subList(0,2).stream().map(RecommendationListQueryRepository.Row::noticeId).toList());
        assertEquals(Set.of(first,second),new HashSet<>(allRows.subList(2,4).stream().map(RecommendationListQueryRepository.Row::noticeId).toList()));
        assertNull(allRows.get(2).key().officialScore());assertNull(allRows.get(3).key().officialScore());
        var collected=new ArrayList<RecommendationListQueryRepository.Row>();RecommendationRankingPolicy.Key after=null;
        for(int i=0;i<5;i++){var page=repository.page(company,DataBasis.COMPANY_SHARED,all,after,1);if(page.isEmpty())break;collected.addAll(page);after=page.getLast().key();}
        assertEquals(allRows,collected);
        insertUnscored("ELIGIBILITY_ONLY","PARTICIPATION_RESTRICTED",true);
        insertUnscored("ELIGIBILITY_ONLY","SOURCE_REVIEW_REQUIRED",false);
        assertEquals(4,repository.page(company,DataBasis.COMPANY_SHARED,all,null,100).size());
    }
    private UUID insertUnscored(String kind,String eligibility,boolean exposable){
        var notice=insert("ENRICHMENT_REQUIRED",null,null,"CURRENT",exposable,"COMPANY_SHARED");
        jdbc.update("UPDATE company_opportunity_analyses SET eligibility_summary=?,model_output_json=jsonb_build_object('result_kind',?::text) WHERE id=(SELECT analysis_id FROM current_recommendations WHERE opportunity_id=?)",eligibility,kind,notice);return notice;
    }
    @Container static final PostgreSQLContainer DB=new PostgreSQLContainer("postgres:16-alpine");
    JdbcTemplate jdbc;RecommendationListQueryRepository repository;UUID company=UUID.randomUUID();
    RecommendationFilters all=new RecommendationFilters(null,null,null);
    @BeforeEach void setup() {
        var ds=new DriverManagerDataSource(DB.getJdbcUrl(),DB.getUsername(),DB.getPassword());jdbc=new JdbcTemplate(ds);
        repository=new RecommendationListQueryRepository(new NamedParameterJdbcTemplate(ds));
        jdbc.execute("DROP VIEW IF EXISTS v_current_recommendation_detail; DROP TABLE IF EXISTS current_recommendations,company_opportunity_analyses,opportunity_revision");
        jdbc.execute("CREATE TABLE opportunity_revision(id uuid,opportunity_id uuid,parent_opportunity_revision_id uuid)");
        jdbc.execute("CREATE TABLE current_recommendations(id uuid,company_id uuid,opportunity_id uuid,data_basis text,analysis_id uuid,publication_status text DEFAULT 'VISIBLE',exposable boolean)");
        jdbc.execute("CREATE TABLE company_opportunity_analyses(id uuid,opportunity_revision_id uuid,company_profile_revision_id uuid,data_basis text,adopted_plan_id uuid,model_output_json jsonb,recommendation_group text,eligibility_summary text,task_fit_summary text,result_summary_json jsonb,primary_reason text,current_validity text,analysis_version bigint,analysis_status text DEFAULT 'SUCCEEDED',publication_outcome text DEFAULT 'PUBLISHED')");
        // Owner quality/status view is tested separately; this fixture isolates use of its explicit TRUE attestation.
        jdbc.execute("CREATE VIEW v_current_recommendation_detail AS SELECT company_id,opportunity_id,data_basis,analysis_id,exposable is_exposable FROM current_recommendations");
    }
    UUID insert(String group,String ratio,String score,String validity,Boolean exposable,String basis) {
        return insert(UUID.randomUUID(),group,ratio,score,validity,exposable,basis);
    }
    UUID insert(UUID notice,String group,String ratio,String score,String validity,Boolean exposable,String basis) {
        UUID analysis=UUID.randomUUID();Map<String,Object> sorting=new LinkedHashMap<>();
        sorting.put("eligibility_confirmation_ratio",ratio==null?null:new BigDecimal(ratio));
        sorting.put("task_fit_score",score==null?null:new BigDecimal(score));sorting.put("effective_deadline_at",null);
        String summary=new JsonMapper().writeValueAsString(Map.of("sorting_basis",sorting));
        jdbc.update("INSERT INTO company_opportunity_analyses(id,opportunity_revision_id,company_profile_revision_id,data_basis,recommendation_group,eligibility_summary,task_fit_summary,result_summary_json,primary_reason,current_validity,analysis_version,adopted_plan_id,model_output_json) VALUES(?,?,?,?,?,'SATISFIED','HIGH',?::jsonb,'private',?,1,?,?::jsonb)",
            analysis,UUID.randomUUID(),UUID.randomUUID(),basis,group,summary,validity,UUID.randomUUID(),scores(score==null?"0":score,"0",null));
        jdbc.update("INSERT INTO current_recommendations(id,company_id,opportunity_id,data_basis,analysis_id,exposable) VALUES(?,?,?,?,?,?)",UUID.randomUUID(),company,notice,basis,analysis,exposable);
        return notice;
    }
    @Test void parentNoticeIdIsTheAnnouncementOfTheAnalyzedApplicationUnit() {
        // BE2·FE 11-13: 분석 공고 버전의 부모 버전 → 그 공고 id. 부모가 없으면(또는 버전 행이 없으면) null
        UUID unit=insert("PRIORITY_REVIEW",null,"0.9000","CURRENT",true,"COMPANY_SHARED");
        UUID solo=insert("PRIORITY_REVIEW",null,"0.8000","CURRENT",true,"COMPANY_SHARED");
        UUID announcement=UUID.randomUUID(), parentRevision=UUID.randomUUID(), unitRevision=UUID.randomUUID(), soloRevision=UUID.randomUUID();
        jdbc.update("INSERT INTO opportunity_revision(id,opportunity_id,parent_opportunity_revision_id) VALUES(?,?,NULL)",parentRevision,announcement);
        jdbc.update("INSERT INTO opportunity_revision(id,opportunity_id,parent_opportunity_revision_id) VALUES(?,?,?)",unitRevision,unit,parentRevision);
        jdbc.update("INSERT INTO opportunity_revision(id,opportunity_id,parent_opportunity_revision_id) VALUES(?,?,NULL)",soloRevision,solo);
        jdbc.update("UPDATE company_opportunity_analyses SET opportunity_revision_id=? WHERE id=(SELECT analysis_id FROM current_recommendations WHERE opportunity_id=?)",unitRevision,unit);
        jdbc.update("UPDATE company_opportunity_analyses SET opportunity_revision_id=? WHERE id=(SELECT analysis_id FROM current_recommendations WHERE opportunity_id=?)",soloRevision,solo);
        var rows=repository.page(company,DataBasis.COMPANY_SHARED,all,null,100);
        Map<UUID,UUID> parents=new HashMap<>(); rows.forEach(r->parents.put(r.noticeId(),r.parentNoticeId()));
        assertEquals(announcement,parents.get(unit));
        assertTrue(parents.containsKey(solo)); assertNull(parents.get(solo));
    }
    @Test void onlyVisibleAllowedPublishedResultsInRequestedCompanyAndBasisAreSelected() {
        UUID good=insert("PRIORITY_REVIEW",null,"0.9000","CURRENT",true,"COMPANY_SHARED");
        insert("FIT_REVIEW",null,"0.5000","INVALIDATED",true,"COMPANY_SHARED");
        insert("FIT_REVIEW",null,"0.5000","CURRENT",false,"COMPANY_SHARED");
        insert("FIT_REVIEW",null,"0.5000","CURRENT",null,"COMPANY_SHARED");
        insert("EXCLUDED_TASK_FIT",null,"0.1000","CURRENT",true,"COMPANY_SHARED");
        insert("PRIORITY_REVIEW",null,"0.9000","CURRENT",true,"PUBLIC_ONLY");
        var rows=repository.page(company,DataBasis.COMPANY_SHARED,all,null,100);
        assertEquals(List.of(good),rows.stream().map(RecommendationListQueryRepository.Row::noticeId).toList());
        assertTrue(repository.page(UUID.randomUUID(),DataBasis.COMPANY_SHARED,all,null,100).isEmpty());
        jdbc.update("UPDATE current_recommendations SET publication_status='BLOCKED' WHERE opportunity_id=?",good);
        assertTrue(repository.page(company,DataBasis.COMPANY_SHARED,all,null,100).isEmpty());
    }
    private String scores(String quantitative, String qualitative, String bonus) {
        return new JsonMapper().writeValueAsString(Map.of("result_kind","LLM_ASSESSMENT",
            "officialScores", List.of(evaluated(quantitative), evaluated(qualitative)),
            "bonusScores", bonus == null ? List.of() : List.of(evaluated(bonus))));
    }
    private Map<String,Object> evaluated(String score) {
        return Map.of("status","EVALUATED","score",new BigDecimal(score));
    }
    private void setScores(UUID notice, String quantitative, String qualitative, String bonus) {
        jdbc.update("UPDATE company_opportunity_analyses SET model_output_json=?::jsonb WHERE id=(SELECT analysis_id FROM current_recommendations WHERE opportunity_id=?)",
            scores(quantitative,qualitative,bonus),notice);
    }
    @Test void rankedByOfficialTotalThenBonusAcrossGroupsWithStablePages() {
        var top=insert("FIT_REVIEW",null,"0.1","REVIEW_REQUIRED",true,"COMPANY_SHARED");
        var bonusWinner=insert("FIT_REVIEW",null,"0.1","CURRENT",true,"COMPANY_SHARED");
        var low=UUID.fromString("00000000-0000-4000-8000-000000000001");
        var high=UUID.fromString("f0000000-0000-4000-8000-000000000001");
        insert(high,"PRIORITY_REVIEW",null,"0.9","CURRENT",true,"COMPANY_SHARED");
        insert(low,"PRIORITY_REVIEW",null,"0.9","CURRENT",true,"COMPANY_SHARED");
        setScores(top,"54.50","40.75",null);
        setScores(bonusWinner,"50","40","4");
        setScores(low,"60","30",null);
        setScores(high,"45","45",null);
        var whole=repository.page(company,DataBasis.COMPANY_SHARED,all,null,100);
        assertEquals(List.of(top,bonusWinner,low,high), whole.stream().map(RecommendationListQueryRepository.Row::noticeId).toList());
        var sorted=new ArrayList<>(whole);
        sorted.sort(Comparator.comparing(RecommendationListQueryRepository.Row::key, RecommendationRankingPolicy.ORDER));
        assertEquals(whole,sorted);
        var page=repository.page(company,DataBasis.COMPANY_SHARED,all,null,2);
        assertEquals(whole.subList(2,4),repository.page(company,DataBasis.COMPANY_SHARED,all,page.getLast().key(),2));
    }
    @Test void ineligibleLegacyMalformedAndWhollyUnevaluatedOfficialResultsAreNotRanked() {
        var ineligible=insert("PRIORITY_REVIEW",null,"0.9","CURRENT",true,"COMPANY_SHARED");
        var legacy=insert("PRIORITY_REVIEW",null,"0.9","CURRENT",true,"COMPANY_SHARED");
        var malformed=insert("PRIORITY_REVIEW",null,"0.9","CURRENT",true,"COMPANY_SHARED");
        var unevaluated=insert("PRIORITY_REVIEW",null,"0.9","CURRENT",true,"COMPANY_SHARED");
        // 11-17: 자격 정보 필요는 채점하면 목록에 오르므로(아래 시험), 여기서는 참가 제한으로 미노출을 확인한다
        jdbc.update("UPDATE company_opportunity_analyses SET eligibility_summary='PARTICIPATION_RESTRICTED' WHERE id=(SELECT analysis_id FROM current_recommendations WHERE opportunity_id=?)",ineligible);
        jdbc.update("UPDATE company_opportunity_analyses SET adopted_plan_id=NULL,model_output_json='{}' WHERE id=(SELECT analysis_id FROM current_recommendations WHERE opportunity_id=?)",legacy);
        jdbc.update("""
            UPDATE company_opportunity_analyses
            SET model_output_json=jsonb_set(model_output_json,'{officialScores,0}','{"status":"EVALUATED","score":null}')
            WHERE id=(SELECT analysis_id FROM current_recommendations WHERE opportunity_id=?)
            """,malformed);
        // 평가된 항목이 하나도 없으면 점수가 없다
        jdbc.update("""
            UPDATE company_opportunity_analyses
            SET model_output_json=jsonb_set(jsonb_set(model_output_json,'{officialScores,0}','{"status":"NOT_EVALUABLE","score":null}'),
                '{officialScores,1}','{"status":"NOT_EVALUABLE","score":null}')
            WHERE id=(SELECT analysis_id FROM current_recommendations WHERE opportunity_id=?)
            """,unevaluated);
        assertTrue(repository.page(company,DataBasis.COMPANY_SHARED,all,null,100).isEmpty());
    }
    /** 11-17: 자격 정보 필요(판정 불가)여도 채점한 분석은 점수와 함께 목록에 오른다(추천 그룹은 확인 후 검토). */
    @Test void scoredResultsWithCompanyInfoRequiredAreRanked() {
        var pending=insert("CHECK_BEFORE_REVIEW",null,"0.9","CURRENT",true,"COMPANY_SHARED");
        jdbc.update("UPDATE company_opportunity_analyses SET eligibility_summary='COMPANY_INFO_REQUIRED' WHERE id=(SELECT analysis_id FROM current_recommendations WHERE opportunity_id=?)",pending);
        var rows=repository.page(company,DataBasis.COMPANY_SHARED,all,null,100);
        assertEquals(List.of(pending),rows.stream().map(RecommendationListQueryRepository.Row::noticeId).toList());
        assertEquals("COMPANY_INFO_REQUIRED",rows.getFirst().eligibility());
        assertNotNull(rows.getFirst().key().officialScore());
    }
    /** FE 11-12: 평가 불가 항목은 점수에서 빼고 목록에 남긴다(점수 옆에 "평가 불가 N개 항목(M점) 제외"). */
    @Test void partlyUnevaluableOfficialResultsAreRankedByEvaluatedItems() {
        var partly=insert("PRIORITY_REVIEW",null,"0.9","CURRENT",true,"COMPANY_SHARED");
        setScores(partly,"40","35",null);
        jdbc.update("""
            UPDATE company_opportunity_analyses
            SET model_output_json=jsonb_set(model_output_json,'{officialScores,1}','{"status":"NOT_EVALUABLE","score":null}')
            WHERE id=(SELECT analysis_id FROM current_recommendations WHERE opportunity_id=?)
            """,partly);
        var rows=repository.page(company,DataBasis.COMPANY_SHARED,all,null,100);
        assertEquals(List.of(partly),rows.stream().map(RecommendationListQueryRepository.Row::noticeId).toList());
        assertEquals(0,new BigDecimal("40").compareTo(rows.getFirst().key().officialScore()));
    }
    /** BE2 11-08 합의: 증명된 빈 과업(101 사유 NO_CORE_TASKS)은 113에 있어도 추천 목록에 올리지 않는다(분석 상세에서만). */
    @Test void provenEmptyTaskResultsStayOutOfTheList() {
        var listed=insert("PRIORITY_REVIEW",null,"0.9000","CURRENT",true,"COMPANY_SHARED");
        var empty=insert("PRIORITY_REVIEW",null,"0.8000","CURRENT",true,"COMPANY_SHARED");
        jdbc.update("UPDATE company_opportunity_analyses SET primary_reason='NO_CORE_TASKS' WHERE id=(SELECT analysis_id FROM current_recommendations WHERE opportunity_id=?)",empty);
        assertEquals(List.of(listed),repository.page(company,DataBasis.COMPANY_SHARED,all,null,100).stream()
            .map(RecommendationListQueryRepository.Row::noticeId).toList());
    }
    @Test void filtersDoNotExposeExcludedGroupsOrFailedJobs() {
        insert("PRIORITY_REVIEW",null,"0.9000","CURRENT",true,"COMPANY_SHARED");
        assertTrue(repository.page(company,DataBasis.COMPANY_SHARED,new RecommendationFilters(Set.of("EXCLUDED_ELIGIBILITY"),null,null),null,10).isEmpty());
        assertTrue(repository.page(company,DataBasis.COMPANY_SHARED,new RecommendationFilters(null,Set.of("FAILED"),null),null,10).isEmpty());
    }
    /** FE 11-11: 자격 충족 수(해당 없음 제외)와 직접·부분 관련 과업의 실적 참조. */
    @Test void taskReasonPicksMostRelevantTaskAndCountsMatchedAmongComparable() {
        jdbc.execute("DROP VIEW IF EXISTS v_be3_eligibility_rule");
        jdbc.execute("DROP TABLE IF EXISTS eligibility_results, requirement_results, eligibility_rule");
        jdbc.execute("CREATE TABLE requirement_results(id uuid,analysis_id uuid,relevance_status text,comparable boolean)");
        UUID analysis=UUID.randomUUID(),none=UUID.randomUUID(),empty=UUID.randomUUID();
        UUID low=UUID.fromString("00000000-0000-0000-0000-000000000001"),high=UUID.fromString("00000000-0000-0000-0000-000000000002");
        jdbc.update("INSERT INTO requirement_results VALUES(?,?,'INDIRECT',true)",low,analysis);
        jdbc.update("INSERT INTO requirement_results VALUES(?,?,'PARTIAL',true)",high,analysis);
        jdbc.update("INSERT INTO requirement_results VALUES(?,?,'NO_EVIDENCE',true)",UUID.randomUUID(),analysis);
        jdbc.update("INSERT INTO requirement_results VALUES(?,?,NULL,false)",UUID.randomUUID(),analysis);
        jdbc.update("INSERT INTO requirement_results VALUES(?,?,'NO_EVIDENCE',true)",UUID.randomUUID(),none);
        var reasons=repository.taskReasons(List.of(analysis,none,empty));
        assertEquals(new RecommendationListQueryRepository.TaskReason(high,"PARTIAL",2,3),reasons.get(analysis));
        assertFalse(reasons.containsKey(none));
        assertFalse(reasons.containsKey(empty));
    }
    /** 운영 11-17 19:56: 과업이 모두 비교 불가(관련도 NULL)인 분석이 있으면 DISTINCT ON이 NULL 행을 골라 목록 전체가 NPE로 실패했다. */
    @Test void taskReasonSkipsAnalysisWhoseTasksAreAllNonComparable() {
        jdbc.execute("DROP VIEW IF EXISTS v_be3_eligibility_rule");
        jdbc.execute("DROP TABLE IF EXISTS eligibility_results, requirement_results, eligibility_rule");
        jdbc.execute("CREATE TABLE requirement_results(id uuid,analysis_id uuid,relevance_status text,comparable boolean)");
        UUID nonComparable=UUID.randomUUID(),mixed=UUID.randomUUID(),related=UUID.randomUUID();
        jdbc.update("INSERT INTO requirement_results VALUES(?,?,NULL,false)",UUID.randomUUID(),nonComparable);
        jdbc.update("INSERT INTO requirement_results VALUES(?,?,NULL,false)",UUID.randomUUID(),nonComparable);
        // 관련도 순위가 같은(NO_EVIDENCE·NULL) 행 중 id가 작은 NULL 행이 뽑히는 경우
        jdbc.update("INSERT INTO requirement_results VALUES(?,?,NULL,false)",UUID.fromString("00000000-0000-0000-0000-000000000001"),mixed);
        jdbc.update("INSERT INTO requirement_results VALUES(?,?,'NO_EVIDENCE',true)",UUID.fromString("00000000-0000-0000-0000-000000000002"),mixed);
        UUID direct=UUID.randomUUID();
        jdbc.update("INSERT INTO requirement_results VALUES(?,?,'DIRECT',true)",direct,related);
        var reasons=repository.taskReasons(List.of(nonComparable,mixed,related));
        assertFalse(reasons.containsKey(nonComparable));
        assertFalse(reasons.containsKey(mixed));
        assertEquals(new RecommendationListQueryRepository.TaskReason(direct,"DIRECT",1,1),reasons.get(related));
    }
    @Test void cardFactsCountApplicableConditionsAndCollectProjectsOfRelatedTasks() {
        jdbc.execute("DROP VIEW IF EXISTS v_be3_eligibility_rule");
        jdbc.execute("DROP TABLE IF EXISTS eligibility_results, requirement_results, eligibility_rule");
        jdbc.execute("CREATE TABLE eligibility_results(id uuid,analysis_id uuid,judgment_status text,is_not_applicable boolean,eligibility_rule_id uuid)");
        jdbc.execute("CREATE TABLE eligibility_rule(id uuid,parent_rule_id uuid,rule_kind text,logical_operator text)");
        // 11-17: 카드 집계는 BE2 010과 공고 추출 규칙을 합친 통합 뷰를 읽는다(V202611171000_03)
        jdbc.execute("CREATE VIEW v_be3_eligibility_rule AS SELECT * FROM eligibility_rule");
        jdbc.execute("CREATE TABLE requirement_results(id uuid,analysis_id uuid,relevance_status text,input_refs_json jsonb)");
        UUID analysis=UUID.randomUUID(),empty=UUID.randomUUID(),direct=UUID.randomUUID(),partial=UUID.randomUUID(),p1=UUID.randomUUID(),p2=UUID.randomUUID();
        for(Object[] r:new Object[][]{{"SATISFIED",false},{"SATISFIED",false},{"COMPANY_INFO_REQUIRED",false},{null,true}}) {
            UUID rule=UUID.randomUUID();
            jdbc.update("INSERT INTO eligibility_rule VALUES(?,NULL,'CONDITION',NULL)",rule);
            jdbc.update("INSERT INTO eligibility_results VALUES(?,?,?,?,?)",UUID.randomUUID(),analysis,r[0],r[1],rule);
        }
        // 11-14: 묶음(LOGICAL) 판정 줄은 충족이어도 "N개 중 M개"에 세지 않는다
        for(String operator:List.of("AND","UNKNOWN")) {
            UUID group=UUID.randomUUID();
            jdbc.update("INSERT INTO eligibility_rule VALUES(?,NULL,'LOGICAL',?)",group,operator);
            jdbc.update("INSERT INTO eligibility_results VALUES(?,?,'SATISFIED',false,?)",UUID.randomUUID(),analysis,group);
        }
        String refs="[{\"type\":\"COMPANY_PROJECT\",\"id\":\"%s\"},{\"type\":\"COMPANY_PROJECT\",\"id\":\"%s\"},{\"type\":\"OTHER\",\"id\":\"%s\"}]";
        jdbc.update("INSERT INTO requirement_results VALUES(?,?,'DIRECT',?::jsonb)",direct,analysis,refs.formatted(p1,p2,UUID.randomUUID()));
        jdbc.update("INSERT INTO requirement_results VALUES(?,?,'PARTIAL','[]'::jsonb)",partial,analysis);
        jdbc.update("INSERT INTO requirement_results VALUES(?,?,'INDIRECT',?::jsonb)",UUID.randomUUID(),analysis,refs.formatted(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID()));
        var facts=repository.cardFacts(List.of(analysis,empty));
        assertEquals(new RecommendationListQueryRepository.EligibilityCount(2,3),facts.get(analysis).eligibility());
        var tasks=new HashMap<UUID,Set<UUID>>(); facts.get(analysis).relatedTasks().forEach(t->tasks.put(t.resultId(),t.projectIds()));
        assertEquals(Map.of(direct,Set.of(p1,p2),partial,Set.of()),tasks);
        assertEquals(new RecommendationListQueryRepository.EligibilityCount(0,0),facts.get(empty).eligibility());
        assertTrue(facts.get(empty).relatedTasks().isEmpty());
    }
}

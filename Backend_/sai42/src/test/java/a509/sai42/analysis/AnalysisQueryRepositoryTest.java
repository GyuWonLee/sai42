package a509.sai42.analysis;

import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import static org.junit.jupiter.api.Assertions.*;
import a509.sai42.analysis.repository.AnalysisQueryRepository;
import a509.sai42.common.domain.DataBasis;

@Testcontainers
class AnalysisQueryRepositoryTest {
    @Container static final PostgreSQLContainer DB=new PostgreSQLContainer("postgres:16-alpine");
    JdbcTemplate jdbc; AnalysisQueryRepository repository;
    UUID company=UUID.randomUUID(),notice=UUID.randomUUID(),analysis=UUID.randomUUID(),item=UUID.randomUUID();
    @BeforeEach void setup() {
        var ds=new DriverManagerDataSource(DB.getJdbcUrl(),DB.getUsername(),DB.getPassword());
        jdbc=new JdbcTemplate(ds);repository=new AnalysisQueryRepository(new NamedParameterJdbcTemplate(ds));
        jdbc.execute("DROP VIEW IF EXISTS v_be3_eligibility_rule");
        jdbc.execute("DROP TABLE IF EXISTS current_recommendations,company_opportunity_analyses,analysis_job_items,analysis_evidence_links,eligibility_results,requirement_results,evaluation_preparation_results,eligibility_rule,analysis_filter_results");
        jdbc.execute("CREATE TABLE analysis_filter_results(analysis_id uuid,rule_code text,reason_text text,application_status text)");
        jdbc.execute("CREATE TABLE eligibility_rule(id uuid,parent_rule_id uuid,rule_kind text,logical_operator text,predicate_json jsonb,is_mandatory boolean DEFAULT true)");
        // 11-17: 조회는 BE2 010과 공고 추출 규칙을 합친 통합 뷰를 읽는다(V202611171000_03). 이 시험은 BE2 쪽만 둔다
        jdbc.execute("CREATE VIEW v_be3_eligibility_rule AS SELECT * FROM eligibility_rule");
        jdbc.execute("CREATE TABLE current_recommendations(company_id uuid,opportunity_id uuid,data_basis text,analysis_id uuid,publication_status text DEFAULT 'VISIBLE')");
        jdbc.execute("CREATE TABLE company_opportunity_analyses(id uuid,opportunity_revision_id uuid,company_profile_revision_id uuid,analysis_status text,publication_outcome text,data_basis text,current_validity text,recommendation_group text,eligibility_summary text,task_fit_summary text,result_summary_json jsonb,analysis_job_item_id uuid,analysis_version bigint,completed_at timestamptz,invalidation_reason text,invalidated_at timestamptz,task_fit_comparable_count int,task_fit_total_count int,model_output_json jsonb,adopted_plan_id uuid,recommendation_reason text,fixed_input_json jsonb,prompt_version text)");
        jdbc.execute("CREATE TABLE analysis_job_items(id uuid,company_id uuid,opportunity_id uuid,data_basis text,item_status text,request_sequence bigint,target_profile_version bigint)");
        jdbc.execute("CREATE TABLE analysis_evidence_links(analysis_id uuid,eligibility_result_id uuid,requirement_result_id uuid,evaluation_preparation_result_id uuid,company_profile_revision_evidence_id uuid)");
        jdbc.execute("CREATE TABLE eligibility_results(id uuid,analysis_id uuid,eligibility_rule_id uuid,is_not_applicable boolean,judgment_status text,reason_text text,required_value_json jsonb,company_value_json jsonb,basis_date date)");
        jdbc.execute("CREATE TABLE requirement_results(id uuid,analysis_id uuid,requirement_id uuid,relevance_status text,reason_text text)");
        jdbc.execute("CREATE TABLE evaluation_preparation_results(id uuid,analysis_id uuid,evaluation_criterion_id uuid,preparation_status text,reason_text text)");
    }
    @Test void pointerWinsOverNewerUnpublishedResultsAndFrozenVersionWinsOverLatestJob() {
        jdbc.update("INSERT INTO current_recommendations(company_id,opportunity_id,data_basis,analysis_id) VALUES(?,?,'COMPANY_SHARED',?)",company,notice,analysis);
        jdbc.update("INSERT INTO company_opportunity_analyses VALUES(?,?,?,'SUCCEEDED','PUBLISHED','COMPANY_SHARED','CURRENT','FIT_REVIEW','SATISFIED','MEDIUM','{}',?,3,now(),NULL,NULL,2,3)",analysis,UUID.randomUUID(),UUID.randomUUID(),item);
        jdbc.update("INSERT INTO company_opportunity_analyses(id,analysis_status,publication_outcome,data_basis) VALUES(?,'RUNNING','PENDING','COMPANY_SHARED')",UUID.randomUUID());
        jdbc.update("INSERT INTO analysis_job_items VALUES(?,?,?,'COMPANY_SHARED','SUCCEEDED',1,7)",item,company,notice);
        jdbc.update("INSERT INTO analysis_job_items VALUES(?,?,?,'COMPANY_SHARED','PROCESSING',2,8)",UUID.randomUUID(),company,notice);
        var result=repository.find(company,DataBasis.COMPANY_SHARED,List.of(notice)).get(notice);
        assertEquals(analysis,result.analysisId()); assertEquals(7L,result.profileVersion());
        assertEquals(3L,result.analysisVersion()); assertEquals("SUCCEEDED",result.jobStatus());
        assertNull(repository.find(company,DataBasis.PUBLIC_ONLY,List.of(notice)).get(notice).analysisId());
        assertNull(repository.find(UUID.randomUUID(),DataBasis.COMPANY_SHARED,List.of(notice)).get(notice).analysisId());
    }
    /** FE 11-10 요청 5번: 채택된 채점 결과만 점수(8.1과 같은 기준)와 추천 이유를 갖는다. */
    @Test void scoreAndRecommendationReasonComeOnlyFromAnAdoptedScoringResult() {
        jdbc.update("INSERT INTO current_recommendations(company_id,opportunity_id,data_basis,analysis_id) VALUES(?,?,'COMPANY_SHARED',?)",company,notice,analysis);
        jdbc.update("""
            INSERT INTO company_opportunity_analyses(id,analysis_status,publication_outcome,data_basis,current_validity,adopted_plan_id,recommendation_reason,model_output_json)
            VALUES(?,'SUCCEEDED','PUBLISHED','COMPANY_SHARED','CURRENT',?,'거의 같은 챗봇을 작년에 만들었습니다',?::jsonb)""",analysis,UUID.randomUUID(),
            "{\"result_kind\":\"LLM_ASSESSMENT\",\"officialScores\":[{\"status\":\"EVALUATED\",\"score\":40},{\"status\":\"EVALUATED\",\"score\":22.5}],"
            +"\"bonusScores\":[{\"status\":\"EVALUATED\",\"score\":3},{\"status\":\"NOT_EVALUABLE\",\"score\":null}]}");
        var scored=repository.find(company,DataBasis.COMPANY_SHARED,List.of(notice)).get(notice);
        assertEquals(0,new java.math.BigDecimal("62.5").compareTo(scored.officialScore()));
        assertEquals(0,new java.math.BigDecimal("3").compareTo(scored.bonusScore()));
        assertEquals("거의 같은 챗봇을 작년에 만들었습니다",scored.recommendationReason());

        // FE 11-12: 평가 불가 항목은 빼고 평가된 항목 합을 점수로 준다(8.1 목록과 같은 기준, 수·배점은 따로 표시)
        jdbc.update("UPDATE company_opportunity_analyses SET model_output_json=?::jsonb WHERE id=?",
            "{\"result_kind\":\"LLM_ASSESSMENT\",\"officialScores\":[{\"status\":\"EVALUATED\",\"score\":40},{\"status\":\"NOT_EVALUABLE\",\"score\":null}],\"bonusScores\":[]}",analysis);
        var partial=repository.find(company,DataBasis.COMPANY_SHARED,List.of(notice)).get(notice);
        assertEquals(0,new java.math.BigDecimal("40").compareTo(partial.officialScore()));
        assertEquals(0,java.math.BigDecimal.ZERO.compareTo(partial.bonusScore()));

        // 모양이 틀린 항목(평가됨인데 점수 없음)이 있거나 평가된 항목이 없으면 점수를 주지 않는다(8.1 목록에서 빠지는 조건과 같음)
        jdbc.update("UPDATE company_opportunity_analyses SET model_output_json=?::jsonb WHERE id=?",
            "{\"result_kind\":\"LLM_ASSESSMENT\",\"officialScores\":[{\"status\":\"EVALUATED\",\"score\":40},{\"status\":\"EVALUATED\",\"score\":null}],\"bonusScores\":[]}",analysis);
        var malformed=repository.find(company,DataBasis.COMPANY_SHARED,List.of(notice)).get(notice);
        assertNull(malformed.officialScore()); assertNull(malformed.bonusScore());
        jdbc.update("UPDATE company_opportunity_analyses SET model_output_json=?::jsonb WHERE id=?",
            "{\"result_kind\":\"LLM_ASSESSMENT\",\"officialScores\":[{\"status\":\"NOT_EVALUABLE\",\"score\":null}],\"bonusScores\":[]}",analysis);
        assertNull(repository.find(company,DataBasis.COMPANY_SHARED,List.of(notice)).get(notice).officialScore());

        // 자격 전용 결과는 점수가 없다
        jdbc.update("UPDATE company_opportunity_analyses SET model_output_json='{\"result_kind\":\"ELIGIBILITY_ONLY\"}',recommendation_reason=NULL WHERE id=?",analysis);
        var only=repository.find(company,DataBasis.COMPANY_SHARED,List.of(notice)).get(notice);
        assertNull(only.officialScore()); assertNull(only.bonusScore()); assertNull(only.recommendationReason());
    }
    @Test void batchIncludesNoResultAndRealProcessingState() {
        UUID other=UUID.randomUUID();
        jdbc.update("INSERT INTO analysis_job_items VALUES(?,?,?,'COMPANY_SHARED','PROCESSING',1,7)",item,company,notice);
        var rows=repository.find(company,DataBasis.COMPANY_SHARED,new LinkedHashSet<>(List.of(notice,other)));
        assertEquals(2,rows.size());assertEquals("PROCESSING",rows.get(notice).jobStatus());
        assertEquals("NOT_REQUESTED",rows.get(other).jobStatus());assertEquals("NO_RESULT",rows.get(notice).validity());
    }
    @Test void unpublishedEligibilityHoldIsNotReturnedAsPublishedAnalysis() {
        jdbc.update("""
            INSERT INTO company_opportunity_analyses(id,analysis_status,publication_outcome,data_basis,eligibility_summary)
            VALUES(?,'RUNNING','PENDING','COMPANY_SHARED','COMPANY_INFO_REQUIRED')
            """,analysis);
        jdbc.update("INSERT INTO analysis_job_items VALUES(?,?,?,'COMPANY_SHARED','PROCESSING',1,7)",item,company,notice);
        jdbc.update("INSERT INTO eligibility_results VALUES(?,?,?,false,'COMPANY_INFO_REQUIRED',NULL,NULL,NULL,NULL)",
            UUID.randomUUID(),analysis,UUID.randomUUID());
        var result=repository.find(company,DataBasis.COMPANY_SHARED,List.of(notice)).get(notice);
        assertNull(result.analysisId());
        assertNull(result.eligibility());
        assertEquals("NO_RESULT",result.validity());
        assertEquals("PROCESSING",result.jobStatus());
    }
    @Test void blockedPointerIsNotExposedAsCurrentOrInventedInvalidation() {
        jdbc.update("INSERT INTO current_recommendations VALUES(?,?,'COMPANY_SHARED',?,'BLOCKED')",company,notice,analysis);
        assertThrows(a509.sai42.common.exception.BusinessException.class,
            ()->repository.find(company,DataBasis.COMPANY_SHARED,List.of(notice)));
    }
    /** 11-14: 조건 줄과 함께 010 트리 정보를 읽는다. 규칙 행이 없으면 잎 조건으로 본다. */
    @Test void conditionsCarryRuleKindParentAndOperatorFromTheRuleTree() {
        UUID group=UUID.randomUUID(),leaf=UUID.randomUUID(),orphan=UUID.randomUUID(),bare=UUID.randomUUID(),optional=UUID.randomUUID();
        jdbc.update("INSERT INTO eligibility_rule VALUES(?,NULL,'LOGICAL','UNKNOWN',NULL)",group);
        jdbc.update("INSERT INTO eligibility_rule VALUES(?,?,'CONDITION',NULL,'{\"comparison\":{\"subject\":\"CERTIFICATION\"}}')",leaf,group);
        jdbc.update("INSERT INTO eligibility_rule VALUES(?,?,'CONDITION',NULL,'{\"ruleType\":\"PARTICIPATION_ELIGIBILITY\"}')",bare,group);
        jdbc.update("INSERT INTO eligibility_rule VALUES(?,?,'CONDITION',NULL,'{\"comparison\":{\"subject\":\"OTHER\"}}',false)",optional,group);
        for(UUID rule:List.of(group,leaf,orphan))
            jdbc.update("INSERT INTO eligibility_results VALUES(?,?,?,false,'SATISFIED',NULL,NULL,NULL,NULL)",UUID.randomUUID(),analysis,rule);
        for(UUID rule:List.of(bare,optional))
            jdbc.update("INSERT INTO eligibility_results VALUES(?,?,?,true,NULL,'NOT_APPLICABLE',NULL,NULL,NULL)",UUID.randomUUID(),analysis,rule);
        Map<UUID,AnalysisQueryRepository.Condition> byRule=new HashMap<>();
        repository.conditions(analysis).forEach(c->byRule.put(c.ruleId(),c));
        assertTrue(byRule.get(group).group()); assertEquals("UNKNOWN",byRule.get(group).logicalOperator()); assertNull(byRule.get(group).parentRuleId());
        assertFalse(byRule.get(leaf).group()); assertEquals(group,byRule.get(leaf).parentRuleId()); assertNull(byRule.get(leaf).logicalOperator());
        assertFalse(byRule.get(orphan).group());
        // 11-15: 비교 칸이 없거나 필수가 아닌 잎을 해당 없음으로 저장했으면 원문 참고 조건이고 사유를 구분한다. 그 밖의 잎·묶음·규칙 행 없는 줄은 아니다
        assertTrue(byRule.get(bare).referenceOnly()); assertEquals("COMPARISON_MISSING",byRule.get(bare).exclusionReason());
        assertTrue(byRule.get(optional).referenceOnly()); assertEquals("NOT_MANDATORY",byRule.get(optional).exclusionReason());
        assertNull(byRule.get(leaf).exclusionReason()); assertNull(byRule.get(group).exclusionReason()); assertFalse(byRule.get(orphan).referenceOnly());
    }
    /** 11-15(BE2): 공동수급 구성 조건 사유는 판정기와 같은 기준이다(ruleType이 문자열 CONSORTIUM_CONDITION, 비교 칸 없음 또는 주제 OTHER). */
    @Test void consortiumOnlyReasonFollowsTheJudgmentRule() {
        UUID bare=UUID.randomUUID(),other=UUID.randomUUID(),comparable=UUID.randomUUID(),nonString=UUID.randomUUID(),participation=UUID.randomUUID();
        jdbc.update("INSERT INTO eligibility_rule VALUES(?,NULL,'CONDITION',NULL,'{\"ruleType\":\"CONSORTIUM_CONDITION\"}')",bare);
        jdbc.update("INSERT INTO eligibility_rule VALUES(?,NULL,'CONDITION',NULL,'{\"ruleType\":\"CONSORTIUM_CONDITION\",\"comparison\":{\"subject\":\"OTHER\"}}')",other);
        jdbc.update("INSERT INTO eligibility_rule VALUES(?,NULL,'CONDITION',NULL,'{\"ruleType\":\"CONSORTIUM_CONDITION\",\"comparison\":{\"subject\":\"CERTIFICATION\"}}')",comparable);
        jdbc.update("INSERT INTO eligibility_rule VALUES(?,NULL,'CONDITION',NULL,'{\"ruleType\":[\"CONSORTIUM_CONDITION\"],\"comparison\":{\"subject\":\"OTHER\"}}')",nonString);
        jdbc.update("INSERT INTO eligibility_rule VALUES(?,NULL,'CONDITION',NULL,'{\"ruleType\":\"PARTICIPATION_ELIGIBILITY\"}')",participation);
        for(UUID rule:List.of(bare,other,participation))
            jdbc.update("INSERT INTO eligibility_results VALUES(?,?,?,true,NULL,'NOT_APPLICABLE',NULL,NULL,NULL)",UUID.randomUUID(),analysis,rule);
        for(UUID rule:List.of(comparable,nonString))
            jdbc.update("INSERT INTO eligibility_results VALUES(?,?,?,false,'SOURCE_REVIEW_REQUIRED','SOURCE_REVIEW_REQUIRED',NULL,NULL,NULL)",UUID.randomUUID(),analysis,rule);
        Map<UUID,AnalysisQueryRepository.Condition> byRule=new HashMap<>();
        repository.conditions(analysis).forEach(c->byRule.put(c.ruleId(),c));
        assertEquals("CONSORTIUM_ONLY",byRule.get(bare).exclusionReason()); assertTrue(byRule.get(bare).referenceOnly());
        assertEquals("CONSORTIUM_ONLY",byRule.get(other).exclusionReason()); assertTrue(byRule.get(other).referenceOnly());
        assertNull(byRule.get(comparable).exclusionReason()); assertFalse(byRule.get(comparable).referenceOnly());
        assertNull(byRule.get(nonString).exclusionReason());
        assertEquals("COMPARISON_MISSING",byRule.get(participation).exclusionReason());
    }
    /**
     * 11-15: 충족인 OR 묶음("중소기업자 또는 소상공인") 아래의 회사 정보 필요 줄은 채워도 자격 요약이 바뀌지 않는다. 손자 줄도 같다.
     * 필요 정보 조회에서 빠지고, 조건 줄에는 ancestorSettled로 표시된다. 확정되지 않은 묶음 아래 줄은 그대로 남는다.
     */
    @Test void companyInfoUnderASatisfiedOrGroupIsNotRequiredInformation() {
        UUID root=UUID.randomUUID(),or=UUID.randomUUID(),sme=UUID.randomUUID(),micro=UUID.randomUUID(),inner=UUID.randomUUID(),
            deep=UUID.randomUUID(),performance=UUID.randomUUID();
        jdbc.update("INSERT INTO eligibility_rule VALUES(?,NULL,'LOGICAL','AND',NULL)",root);
        jdbc.update("INSERT INTO eligibility_rule VALUES(?,?,'LOGICAL','OR',NULL)",or,root);
        jdbc.update("INSERT INTO eligibility_rule VALUES(?,?,'LOGICAL','AND',NULL)",inner,or);
        for(UUID leaf:List.of(sme,micro)) jdbc.update("INSERT INTO eligibility_rule VALUES(?,?,'CONDITION',NULL,'{\"comparison\":{}}')",leaf,or);
        jdbc.update("INSERT INTO eligibility_rule VALUES(?,?,'CONDITION',NULL,'{\"comparison\":{}}')",deep,inner);
        jdbc.update("INSERT INTO eligibility_rule VALUES(?,?,'CONDITION',NULL,'{\"comparison\":{}}')",performance,root);
        for(UUID rule:List.of(or,sme))
            jdbc.update("INSERT INTO eligibility_results VALUES(?,?,?,false,'SATISFIED','SATISFIED',NULL,NULL,NULL)",UUID.randomUUID(),analysis,rule);
        for(UUID rule:List.of(root,micro,inner,deep,performance))
            jdbc.update("INSERT INTO eligibility_results VALUES(?,?,?,false,'COMPANY_INFO_REQUIRED','COMPANY_INFO_REQUIRED',NULL,NULL,NULL)",UUID.randomUUID(),analysis,rule);
        jdbc.update("INSERT INTO current_recommendations VALUES(?,?,'COMPANY_SHARED',?,'VISIBLE')",company,notice,analysis);
        jdbc.update("""
            INSERT INTO company_opportunity_analyses(id,opportunity_revision_id,analysis_status,publication_outcome,data_basis,current_validity,eligibility_summary)
            VALUES(?,?,'SUCCEEDED','PUBLISHED','COMPANY_SHARED','CURRENT','COMPANY_INFO_REQUIRED')""",analysis,UUID.randomUUID());

        Map<UUID,AnalysisQueryRepository.Condition> byRule=new HashMap<>();
        repository.conditions(analysis).forEach(c->byRule.put(c.ruleId(),c));
        assertTrue(byRule.get(micro).ancestorSettled()); assertTrue(byRule.get(deep).ancestorSettled());
        assertFalse(byRule.get(performance).ancestorSettled()); assertFalse(byRule.get(root).ancestorSettled());
        assertFalse(byRule.get(or).ancestorSettled());

        var required=repository.requiredConditions(company,List.of()).stream().map(AnalysisQueryRepository.RequiredCondition::ruleId).toList();
        assertTrue(required.contains(performance));
        assertFalse(required.contains(micro)); assertFalse(required.contains(deep)); assertFalse(required.contains(inner));
    }
    @Test void nonApplicableNullAndEvidenceOwnershipAreReadWithoutInventingPublicProvenance() {
        UUID result=UUID.randomUUID(),ev=UUID.randomUUID();
        jdbc.update("INSERT INTO eligibility_results VALUES(?,?,?,true,NULL,'consortium only',NULL,NULL,NULL)",result,analysis,UUID.randomUUID());
        jdbc.update("INSERT INTO analysis_evidence_links VALUES(?,?,NULL,NULL,?)",analysis,result,ev);
        assertNull(repository.conditions(analysis).getFirst().status());
        assertTrue(repository.conditions(analysis).getFirst().notApplicable());
        assertEquals(Set.of(ev),repository.evidenceFor(List.of(analysis)).get(analysis).get(result));
        assertTrue(repository.evidenceFor(List.of(UUID.randomUUID())).isEmpty());
    }

    @Test void fixedAdoptionIsReadFromTheFixedInput() {
        UUID version=UUID.randomUUID(),bundle=UUID.randomUUID(),legacy=UUID.randomUUID();
        jdbc.update("INSERT INTO company_opportunity_analyses(id,analysis_status,publication_outcome,data_basis,fixed_input_json) VALUES(?,'SUCCEEDED','PUBLISHED','COMPANY_SHARED',?::jsonb)",
            analysis,"{\"schema_version\":1,\"noticeVersionId\":\""+version+"\",\"adoption\":{\"bundleId\":\""+bundle+"\",\"pointerSeq\":4,\"contentHash\":\""+"c".repeat(64)+"\"}}");
        jdbc.update("INSERT INTO company_opportunity_analyses(id,analysis_status,publication_outcome,data_basis,fixed_input_json) VALUES(?,'SUCCEEDED','PUBLISHED','COMPANY_SHARED','{}'::jsonb)",legacy);
        assertEquals(Optional.of(new AnalysisQueryRepository.FixedAdoption(version,bundle,4L,"c".repeat(64))),repository.fixedAdoption(analysis));
        assertEquals(Optional.empty(),repository.fixedAdoption(legacy));
        assertEquals(Optional.empty(),repository.fixedAdoption(UUID.randomUUID()));
    }
}

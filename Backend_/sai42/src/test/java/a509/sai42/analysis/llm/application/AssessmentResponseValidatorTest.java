package a509.sai42.analysis.llm.application;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.analysis.eligibility.JudgmentStatus;
import a509.sai42.analysis.llm.api.*;
import static a509.sai42.analysis.llm.AssessmentFixtures.*;
import static a509.sai42.analysis.llm.api.ScoringResponse.*;
import static org.junit.jupiter.api.Assertions.*;
class AssessmentResponseValidatorTest {
    ClassificationInput input=seed(); AssessmentResponseValidator validator=new AssessmentResponseValidator();
    ScoringProvider.ScoringRequest request() {
        var response=new ClassificationResponseParser().parse(classificationAnswer(new JsonMapper().valueToTree(input),judgments()));
        var verdict=new ClassificationResponseValidator().validate(input,response,judgments());
        var plan=new ScoringPlanFactory(rubrics()).create(input,verdict,manifest(),JudgmentStatus.SATISFIED,judgments());
        Map<EvidenceRef,AllowedEvidence> texts=new TreeMap<>(); input.allowedEvidence().forEach(e->texts.put(e.ref(),e));
        return new ScoringProvider.ScoringRequest(SCORING_REQUEST,plan,texts,false);
    }
    ItemScore score(ScoringProvider.ScoringRequest request,BigDecimal value,List<EvidenceRef> evidence) {
        return new ItemScore(CRIT_Q.toString(),value==null?EvaluationStatus.NOT_EVALUABLE:EvaluationStatus.EVALUATED,value,value==null?"missing input":"ok",evidence);
    }
    ScoringResponse response(ScoringProvider.ScoringRequest request,List<ItemScore> official) {
        return new ScoringResponse(request.scoringRequestId(),request.plan().planHash(),official,List.of(),List.of());
    }
    @Test void validScoresAreSummarisedSeparatelyAndNeverPublishable() {
        var request=request(); var allowed=request.plan().officialItems().getFirst().allowedEvidence();
        var result=validator.validate(request,response(request,List.of(score(request,new BigDecimal("12.5"),allowed))));
        assertEquals(new BigDecimal("12.5"),result.summary().officialScore()); assertEquals(new BigDecimal("20"),result.summary().officialMaxEvaluated());
        assertEquals(1,result.summary().officialEvaluated()); assertEquals(0,result.summary().bonusEvaluated()); assertFalse(result.summary().publishable());
    }
    @Test void notEvaluableNeedsReasonAndNullScoreAndCountsSeparately() {
        var request=request();
        var result=validator.validate(request,response(request,List.of(score(request,null,List.of()))));
        assertEquals(1,result.summary().officialNotEvaluable()); assertEquals(BigDecimal.ZERO,result.summary().officialScore());
        var noReason=new ItemScore(CRIT_Q.toString(),EvaluationStatus.NOT_EVALUABLE,null,null,List.of());
        assertThrows(AssessmentFailure.class,()->validator.validate(request,response(request,List.of(noReason))));
        var nullEvaluated=new ItemScore(CRIT_Q.toString(),EvaluationStatus.EVALUATED,null,"x",List.of());
        assertThrows(AssessmentFailure.class,()->validator.validate(request,response(request,List.of(nullEvaluated))));
    }
    @Test void rangePrecisionEvidenceAndPlanCorrespondenceAreEnforced() {
        var request=request(); var allowed=request.plan().officialItems().getFirst().allowedEvidence();
        assertThrows(AssessmentFailure.class,()->validator.validate(request,response(request,List.of(score(request,new BigDecimal("20.01"),allowed)))));
        assertThrows(AssessmentFailure.class,()->validator.validate(request,response(request,List.of(score(request,new BigDecimal("-1"),allowed)))));
        assertThrows(AssessmentFailure.class,()->validator.validate(request,response(request,List.of(score(request,new BigDecimal("1.234"),allowed)))));
        assertThrows(AssessmentFailure.class,()->validator.validate(request,response(request,List.of(score(request,new BigDecimal("5"),List.of())))));
        var foreign=AllowedEvidence.ref(EvidenceDomain.COMPANY,UUID.randomUUID(),"z","never sent");
        assertThrows(AssessmentFailure.class,()->validator.validate(request,response(request,List.of(score(request,new BigDecimal("5"),List.of(foreign))))));
        assertThrows(AssessmentFailure.class,()->validator.validate(request,response(request,List.of())));
        var outside=new ItemScore(CRIT_P.toString(),EvaluationStatus.EVALUATED,new BigDecimal("1"),"x",allowed);
        assertThrows(AssessmentFailure.class,()->validator.validate(request,response(request,List.of(score(request,new BigDecimal("5"),allowed),outside))));
        var wrongHash=new ScoringResponse(request.scoringRequestId(),"0".repeat(64),List.of(score(request,new BigDecimal("5"),allowed)),List.of(),List.of());
        assertThrows(AssessmentFailure.class,()->validator.validate(request,wrongHash));
    }

    /** scoring-response-v2(FE 11-10 요청 5번): 추천 이유는 양수 점수를 받은 항목이 인용한 기업 근거만 다시 말할 수 있다. */
    @Test void recommendationSummaryMustRestateEvidenceOfAPositivelyScoredItem() {
        var request=request(); var allowed=request.plan().officialItems().getFirst().allowedEvidence();
        var scored=List.of(score(request,new BigDecimal("12.5"),allowed));
        java.util.function.BiFunction<List<ItemScore>,RecommendationSummary,ScoringResponse> with=(items,summary)->
            new ScoringResponse(request.scoringRequestId(),request.plan().planHash(),items,List.of(),List.of(),summary);
        var cited=allowed.stream().filter(r->r.domain()==EvidenceDomain.COMPANY).limit(1).toList();
        assertFalse(cited.isEmpty());
        var ok=validator.validate(request,with.apply(scored,new RecommendationSummary("거의 같은 챗봇을 2024년에 만들었습니다",cited)));
        assertEquals("거의 같은 챗봇을 2024년에 만들었습니다",ok.response().recommendationSummary().text());
        assertNull(validator.validate(request,with.apply(scored,null)).response().recommendationSummary());

        for(String bad:List.of("적합도 83점입니다","상위 10% 수준입니다","낙찰 가능성이 높습니다","추천 순위가 높습니다","가".repeat(81),"첫 줄\n둘째 줄"," 앞뒤 공백 "))
            assertThrows(AssessmentFailure.class,()->validator.validate(request,with.apply(scored,new RecommendationSummary(bad,cited))),bad);
        assertThrows(AssessmentFailure.class,()->validator.validate(request,with.apply(scored,new RecommendationSummary("근거 없는 문장",List.of()))));
        var foreign=AllowedEvidence.ref(EvidenceDomain.COMPANY,UUID.randomUUID(),"z","never sent");
        assertThrows(AssessmentFailure.class,()->validator.validate(request,with.apply(scored,new RecommendationSummary("다른 근거",List.of(foreign)))));
        // 점수를 받은 항목이 없으면(전부 평가 불가·0점) 추천 이유를 둘 수 없다
        var notScored=List.of(score(request,null,List.of()));
        assertThrows(AssessmentFailure.class,()->validator.validate(request,with.apply(notScored,new RecommendationSummary("평가 불가인데 문장",cited))));
        var zero=List.of(score(request,BigDecimal.ZERO,allowed));
        assertThrows(AssessmentFailure.class,()->validator.validate(request,with.apply(zero,new RecommendationSummary("0점인데 문장",cited))));
    }
    @Test void parserReadsTheOptionalRecommendationSummary() {
        var parser=new AssessmentResponseParser();
        String base="{\"scoringRequestId\":\"%s\",\"planHash\":\"%s\",\"officialScores\":[],\"bonusScores\":[],\"inputLimitations\":[]%s}";
        String id=UUID.randomUUID().toString(),hash="a".repeat(64);
        assertNull(parser.parse(base.formatted(id,hash,"")).recommendationSummary());
        assertNull(parser.parse(base.formatted(id,hash,",\"recommendationSummary\":null")).recommendationSummary());
        var parsed=parser.parse(base.formatted(id,hash,",\"recommendationSummary\":{\"text\":\"같은 사업을 수행했습니다\",\"evidence\":[{\"domain\":\"COMPANY\",\"evidenceId\":\""
            +UUID.randomUUID()+"\",\"fragmentId\":\"f1\",\"textSha256\":\""+"b".repeat(64)+"\"}]}"));
        assertEquals("같은 사업을 수행했습니다",parsed.recommendationSummary().text());
        assertEquals(1,parsed.recommendationSummary().evidence().size());
        assertThrows(AssessmentFailure.class,()->parser.parse(base.formatted(id,hash,",\"recommendationSummary\":\"문자열\"")));
        assertThrows(AssessmentFailure.class,()->parser.parse(base.formatted(id,hash,",\"recommendationSummary\":{\"text\":\"\",\"evidence\":[]}")));
    }
}

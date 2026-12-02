package a509.sai42.analysis.taskfit;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import java.math.*;
import java.util.*;
import a509.sai42.analysis.rules.*;
import a509.sai42.analysis.eligibility.JudgmentStatus;
import static a509.sai42.analysis.taskfit.TaskFitCalculator.*;
import static a509.sai42.analysis.taskfit.TaskRelevance.Relevance.*;
import static org.junit.jupiter.api.Assertions.*;
class TaskFitCalculatorTest {
    AnalysisRules rules=new AnalysisRulesRegistry(new MockEnvironment()).active();
    TaskFitCalculator calculator=new TaskFitCalculator();
    TaskRelevance task(TaskRelevance.Relevance r,String weight) {
        return new TaskRelevance(UUID.randomUUID(),r!=null,r,r==null?"COMPANY_INFORMATION_INSUFFICIENT":null,
            new BigDecimal(weight),r!=null && r!=NO_EVIDENCE?Set.of(UUID.randomUUID()):Set.of());
    }
    @Test void missingMaterialIsNotZeroAndCoverageUsesCountsNotWeights() {
        var result=calculator.calculate(List.of(task(DIRECT,"1000"),task(null,"1"),task(null,"1"),task(null,"1")),rules);
        assertEquals(Grade.UNDETERMINED,result.grade()); assertNull(result.sortingScore());
        assertEquals(new BigDecimal("0.2500"),result.coverage());
    }
    @Test void thresholdIsInclusiveAndComparableWeightsAreRenormalized() {
        var result=calculator.calculate(List.of(task(DIRECT,"2"),task(NO_EVIDENCE,"1"),task(null,"10000"),task(null,"1")),rules);
        assertEquals(Grade.MEDIUM,result.grade()); assertEquals(new BigDecimal("0.6667"),result.sortingScore());
        assertEquals(new BigDecimal("0.5000"),result.coverage());
    }
    @Test void noEvidenceIsRealZeroButNoComparableDataIsNull() {
        var zero=calculator.calculate(List.of(task(NO_EVIDENCE,"1"),task(NO_EVIDENCE,"1")),rules);
        assertEquals(Grade.LOW,zero.grade()); assertEquals(new BigDecimal("0.0000"),zero.sortingScore());
        assertNull(calculator.calculate(List.of(task(null,"1")),rules).sortingScore());
    }
    @Test void gradeUsesUnroundedFractionEvenWhenStoredScoreRoundsUp() {
        var result=calculator.calculate(List.of(task(DIRECT,"0.69996"),task(NO_EVIDENCE,"0.30004")),rules);
        assertEquals(Grade.MEDIUM,result.grade()); assertEquals(new BigDecimal("0.7000"),result.sortingScore());
    }
    @Test void changedRulesDoNotUseHardcodedHalfCoverageOrThresholds() {
        var other=new AnalysisRules("test","checksum",new BigDecimal("0.6"),new BigDecimal("0.9"),new BigDecimal("0.8"),rules.relevance());
        assertEquals(Grade.UNDETERMINED,calculator.calculate(List.of(task(DIRECT,"1"),task(null,"1")),other).grade());
        var result=calculator.calculate(List.of(task(DIRECT,"0.85"),task(NO_EVIDENCE,"0.15")),other);
        assertEquals(Grade.MEDIUM,result.grade());
    }
    @Test void zeroTasksWithoutSelectionProofStillCannotBePublished() {
        var result=calculator.calculate(List.of(),rules);assertTrue(result.requiresPolicyDecision());
        assertThrows(IllegalStateException.class,()->new SortingBasisFactory().create(
            RecommendationGroupResolver.Group.ENRICHMENT_REQUIRED,result,null,null));
    }
    @Test void confirmedZeroWeightProducesUndeterminedWithoutInventingEqualWeights() {
        var tasks=List.of(task(DIRECT,"0"),task(NO_EVIDENCE,"0"));var result=calculator.calculate(tasks,rules);
        assertFalse(result.requiresPolicyDecision());assertEquals(State.ZERO_COMPARABLE_WEIGHT,result.state());
        assertEquals(Grade.UNDETERMINED,result.grade());assertNull(result.sortingScore());
        assertEquals(2,result.totalTaskCount());assertEquals(2,result.comparableTaskCount());assertEquals(new BigDecimal("1.0000"),result.coverage());
        var json=new SortingBasisFactory().create(RecommendationGroupResolver.Group.ENRICHMENT_REQUIRED,result,null,null);
        assertNull(json.get("task_fit_score"));
        var eligibility=new a509.sai42.analysis.eligibility.EligibilityComposer().compose(List.of());
        var decision=new AnalysisDecisionService().decide(eligibility,List.of(),tasks,rules);
        assertEquals(RecommendationGroupResolver.Group.ENRICHMENT_REQUIRED,decision.group());
    }
    @Test void duplicateIdsNegativeWeightsAndPositiveResultWithoutEvidenceAreRejected() {
        var one=task(DIRECT,"1"); assertThrows(IllegalArgumentException.class,()->calculator.calculate(List.of(one,one),rules));
        assertThrows(IllegalArgumentException.class,()->task(DIRECT,"-1"));
        assertThrows(IllegalArgumentException.class,()->new TaskRelevance(UUID.randomUUID(),true,DIRECT,null,BigDecimal.ONE,Set.of()));
    }
    @Test void allTwentyGroupCombinationsFollowPriorityAndDoNotCompensateEligibility() {
        var resolver=new RecommendationGroupResolver();
        for(var status:JudgmentStatus.values()) for(var grade:Grade.values()) {
            String expected=status==JudgmentStatus.PARTICIPATION_RESTRICTED?"EXCLUDED_ELIGIBILITY":grade==Grade.LOW?"EXCLUDED_TASK_FIT":
                grade==Grade.UNDETERMINED?"ENRICHMENT_REQUIRED":status==JudgmentStatus.SATISFIED?
                (grade==Grade.HIGH?"PRIORITY_REVIEW":"FIT_REVIEW"):(grade==Grade.HIGH?"CHECK_BEFORE_REVIEW":"ENRICHMENT_REQUIRED");
            assertEquals(expected,resolver.resolve(status,grade).name());
        }
    }
    @Test void sortingSchemaHasOnlyThreeKeysAndGroupsOneTwoHaveNullRatio() {
        var result=calculator.calculate(List.of(task(DIRECT,"1")),rules);
        var json=new SortingBasisFactory().create(RecommendationGroupResolver.Group.PRIORITY_REVIEW,result,BigDecimal.ONE,null);
        assertEquals(Set.of("task_fit_score","eligibility_confirmation_ratio","effective_deadline_at"),json.keySet());
        assertNull(json.get("eligibility_confirmation_ratio")); assertNull(json.get("effective_deadline_at"));
    }
    @Test void confirmedFilterExclusionOverridesSatisfiedEligibilityAndHighTaskFit() {
        var eligibility=new a509.sai42.analysis.eligibility.EligibilityComposer.Outcome(
            JudgmentStatus.SATISFIED,Map.of(),1,false,false,BigDecimal.ONE);
        var decision=new AnalysisDecisionService().decide(eligibility,
            List.of(a509.sai42.analysis.eligibility.FilterResultJudge.Status.EXCLUDED),List.of(task(DIRECT,"1")),rules);
        assertEquals(JudgmentStatus.PARTICIPATION_RESTRICTED,decision.eligibility());
        assertEquals(RecommendationGroupResolver.Group.EXCLUDED_ELIGIBILITY,decision.group());
        assertEquals(rules.checksum(),decision.rulesChecksum());
    }
    @Test void publishedFlagsFollowFinalizeOrderAfterExclusionOverride() {
        var composer=new a509.sai42.analysis.eligibility.EligibilityComposer();
        var excluded=List.of(a509.sai42.analysis.eligibility.FilterResultJudge.Status.EXCLUDED);
        // Zero applicable groups: SQL recomputes the representative flag after the 112 override.
        var zero=new AnalysisDecisionService().decide(composer.compose(List.of()),excluded,List.of(task(DIRECT,"1")),rules);
        assertFalse(zero.needsSourceReview()); assertNull(zero.confirmationRatio());
        var zeroNoFilter=new AnalysisDecisionService().decide(composer.compose(List.of()),List.of(),List.of(task(DIRECT,"1")),rules);
        assertTrue(zeroNoFilter.needsSourceReview());
        // A group-level SOURCE_REVIEW_REQUIRED flag survives the override.
        var group=new a509.sai42.analysis.eligibility.EligibilityComposer.Node(UUID.randomUUID(),true,false,null,
            JudgmentStatus.SOURCE_REVIEW_REQUIRED,List.of());
        var grouped=new AnalysisDecisionService().decide(composer.compose(List.of(group)),excluded,List.of(task(DIRECT,"1")),rules);
        assertTrue(grouped.needsSourceReview()); assertEquals(JudgmentStatus.PARTICIPATION_RESTRICTED,grouped.eligibility());
    }
}

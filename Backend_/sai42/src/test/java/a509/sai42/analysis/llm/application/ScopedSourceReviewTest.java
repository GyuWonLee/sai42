package a509.sai42.analysis.llm.application;

import java.util.*;
import org.junit.jupiter.api.Test;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.analysis.eligibility.JudgmentStatus;
import static a509.sai42.analysis.llm.AssessmentFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class ScopedSourceReviewTest {
    UUID group=UUID.randomUUID(),doc=UUID.randomUUID();
    ScopedSourceReview.Projected project(boolean groupConflict,String operator) {
        var seed=seed();var rules=List.of(
            new ClassificationInput.EligibilityRule(group,null,"LOGICAL",operator,true,"자격 조건","PARTICIPATING_COMPANY",List.of()),
            new ClassificationInput.EligibilityRule(RULE_A,group,"CONDITION",null,true,"첫 조건","PARTICIPATING_COMPANY",List.of()),
            new ClassificationInput.EligibilityRule(RULE_B,group,"CONDITION",null,true,"둘째 조건","PARTICIPATING_COMPANY",List.of()));
        var input=new ClassificationInput(seed.classificationRequestId(),seed.analysisId(),seed.inputHash(),seed.companyId(),seed.dataBasis(),seed.applicationContext(),
            seed.fixedVersions(),seed.criteriaCatalogVersion(),seed.classificationPolicyVersion(),seed.promptVersion(),seed.criteriaCatalog(),rules,seed.officialCriteria(),seed.tasks(),seed.company(),seed.allowedEvidence(),seed.evidenceSelection(),seed.inputCoverage());
        var citation=new DocumentExtractionResponse.Citation(doc,1,"자격","원문 조건");
        var review=new ExtractionReview(List.of(new ExtractionReview.Issue("conflict",ExtractionReview.Reason.SOURCE_CONFLICT,ExtractionReview.Scope.ELIGIBILITY,List.of("elig"),"조건 충돌",List.of(citation))),List.of());
        var response=new DocumentExtractionResponse(UUID.randomUUID(),"a".repeat(64),List.of(new DocumentExtractionResponse.DocumentRead(doc,DocumentExtractionResponse.ReadStatus.COMPLETE,null)),
            List.of(new DocumentExtractionResponse.Candidate("elig",null,DocumentExtractionResponse.Kind.ELIGIBILITY,"조건","원문",null,null,null,List.of(citation))),List.of(),List.of(),review);
        var judgments=Map.of(group,JudgmentStatus.SATISFIED,RULE_A,JudgmentStatus.SATISFIED,RULE_B,"AND".equals(operator)?JudgmentStatus.PARTICIPATION_RESTRICTED:JudgmentStatus.SATISFIED);
        var approved=new NoticeExtractionApproval.Approved(response.checksum(),input,Map.of("elig",groupConflict?group:RULE_A),Map.of(),judgments,JudgmentStatus.SATISFIED,null);
        var projected=ScopedSourceReview.project(input,response,approved);
        assertEquals(judgments,approved.judgments());assertEquals(seed.officialCriteria(),projected.input().officialCriteria());
        return projected;
    }
    @Test void groupLevelReviewCannotOverwriteChildrenWithoutAnExactLeafMapping() {
        var failure=assertThrows(AssessmentFailure.class,()->project(true,"AND"));
        assertEquals(AssessmentFailure.Kind.PLAN_NOT_READY,failure.kind());
    }
    @Test void andKeepsAnotherLeafParticipationRestrictionAheadOfSourceUncertainty() {
        var projected=project(false,"AND");assertEquals(JudgmentStatus.PARTICIPATION_RESTRICTED,projected.summary());
        assertEquals(JudgmentStatus.PARTICIPATION_RESTRICTED,projected.judgments().get(RULE_B));
        assertEquals(JudgmentStatus.SOURCE_REVIEW_REQUIRED,projected.judgments().get(RULE_A));
        var composed=new a509.sai42.analysis.eligibility.EligibilityComposer.Outcome(projected.summary(),projected.judgments(),1,false,false,java.math.BigDecimal.ZERO);
        assertTrue(ScopedSourceReview.preserveSourceReview(composed).needsSourceReview());
    }
    @Test void leafConflictKeepsOtherOrBranchSatisfiedAndNeverRewritesOriginalPoints() {
        var projected=project(false,"OR");assertEquals(JudgmentStatus.SATISFIED,projected.summary());
        assertEquals(JudgmentStatus.SOURCE_REVIEW_REQUIRED,projected.judgments().get(RULE_A));
        assertEquals(JudgmentStatus.SATISFIED,projected.judgments().get(RULE_B));
        assertEquals(List.of(RULE_A),ScopedSourceReview.constraints(projected.input()).rules());
        assertFalse(ScopedSourceReview.heldCriteria(projected.input()).isEmpty());
        var composed=new a509.sai42.analysis.eligibility.EligibilityComposer.Outcome(projected.summary(),projected.judgments(),1,false,false,java.math.BigDecimal.ONE);
        var flagged=ScopedSourceReview.preserveSourceReview(composed);
        assertEquals(JudgmentStatus.SATISFIED,flagged.summary());assertTrue(flagged.needsSourceReview());
    }
}

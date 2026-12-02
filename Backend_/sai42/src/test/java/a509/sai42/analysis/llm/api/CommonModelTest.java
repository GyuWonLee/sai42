package a509.sai42.analysis.llm.api;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.Test;
import a509.sai42.analysis.eligibility.JudgmentStatus;
import a509.sai42.analysis.llm.AssessmentFixtures;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.idempotency.RequestHasher;
import static a509.sai42.analysis.llm.AssessmentFixtures.*;
import static org.junit.jupiter.api.Assertions.*;
class CommonModelTest {
    @Test void evidenceRefRequiresFragmentAndMatchingTextHash() {
        UUID id=UUID.randomUUID();
        assertThrows(IllegalArgumentException.class,()->new EvidenceRef(EvidenceDomain.COMPANY,id," ",RequestHasher.sha256("x")));
        assertThrows(IllegalArgumentException.class,()->new EvidenceRef(EvidenceDomain.COMPANY,id,"f","ABC"));
        var ref=AllowedEvidence.ref(EvidenceDomain.COMPANY,id,"f","text");
        assertThrows(IllegalArgumentException.class,()->new AllowedEvidence(ref,"other text","G2B_AWARD",Map.of(),"loc"));
        assertEquals(List.of(ref),EvidenceRef.sorted(List.of(ref,ref)));
    }
    @Test void publicOnlyInputRejectsPrivateSourcesAndDuplicatesAreRejected() {
        var privateEvidence=new AllowedEvidence(AllowedEvidence.ref(EvidenceDomain.COMPANY,UUID.randomUUID(),"s","회원 입력"),"회원 입력","USER_SUPPLEMENT",Map.of(),"loc");
        assertThrows(IllegalArgumentException.class,()->seed(DataBasis.PUBLIC_ONLY,List.of(privateEvidence)));
        var first=evidence().getFirst();
        assertThrows(IllegalArgumentException.class,()->seed(DataBasis.COMPANY_SHARED,List.of(first,first)));
        assertDoesNotThrow(()->seed(DataBasis.COMPANY_SHARED,evidence()));
    }
    @Test void manifestChecksumIsDeterministicAndSensitiveToEveryStage() {
        assertEquals(manifest().checksum(),manifest().checksum());
        assertNotEquals(manifest().checksum(),manifest("other-model").checksum());
        assertThrows(IllegalArgumentException.class,()->new AssessmentExecutionManifest.EvidenceSelection(AssessmentExecutionManifest.SelectionMethod.RERANK,"v",null));
        assertThrows(IllegalArgumentException.class,()->new AssessmentExecutionManifest.EvidenceSelection(AssessmentExecutionManifest.SelectionMethod.RULES,"v","BM25"));
    }
    @Test void sealedPlanHashCoversContentAndRejectsTampering() {
        var seed=AssessmentFixtures.seed(); var eligibility=new ScoringPlan.Eligibility(JudgmentStatus.SATISFIED,judgments(),false);
        var item=new ScoringPlan.OfficialItem(CRIT_Q,new BigDecimal("20"),"QUALITATIVE","official-qualitative-v1",List.of(evidence().getFirst().ref()),true);
        var plan=new ScoringPlan(UUID.randomUUID(),"scoring-plan-v1",null,seed.analysisId(),seed.inputHash(),seed.classificationRequestId(),seed.fixedVersions(),manifest().checksum(),
            "assessment-rubric-v1",eligibility,List.of(item),List.of(),List.of(),ScoringPlan.PlanStatus.READY).sealed();
        assertEquals(plan.planHash(),plan.computeHash());
        var changed=new ScoringPlan(plan.planId(),plan.planVersion(),null,plan.analysisId(),plan.inputHash(),plan.classificationRequestId(),plan.fixedVersions(),plan.manifestChecksum(),plan.rubricVersion(),
            eligibility,List.of(new ScoringPlan.OfficialItem(CRIT_Q,new BigDecimal("25"),"QUALITATIVE","official-qualitative-v1",item.allowedEvidence(),true)),List.of(),List.of(),ScoringPlan.PlanStatus.READY);
        assertNotEquals(plan.planHash(),changed.computeHash());
        assertThrows(IllegalArgumentException.class,()->new ScoringPlan(plan.planId(),plan.planVersion(),plan.planHash(),plan.analysisId(),plan.inputHash(),plan.classificationRequestId(),plan.fixedVersions(),
            plan.manifestChecksum(),plan.rubricVersion(),eligibility,changed.officialItems(),List.of(),List.of(),ScoringPlan.PlanStatus.READY));
    }
}

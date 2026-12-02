package a509.sai42.analysis.llm.application;
import java.util.*;
import org.junit.jupiter.api.Test;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.analysis.llm.AssessmentFixtures.*;
import static a509.sai42.analysis.llm.AssessmentFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class ExecutionBoundaryTest {
    @Test void directAssessmentInsideTransactionCannotCallOrReuse() {
        org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertEquals(AssessmentFailure.Kind.VALIDATION,assertThrows(AssessmentFailure.class,()->service.run(request(seed(),manifest()))).kind());
            assertTrue(gateway.calls.isEmpty());assertTrue(plans.saved.isEmpty());assertTrue(executions.records.isEmpty());
        } finally { org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(false); }
    }
    InMemoryPlans plans=new InMemoryPlans();InMemoryExecutions executions=new InMemoryExecutions();InMemoryArtifacts artifacts=new InMemoryArtifacts();
    ScriptedGateway gateway=new ScriptedGateway(judgments());LlmAssessmentService service=service(gateway,plans,executions,artifacts);
    @Test void legacyConfigurationCannotCallOrReuse() {
        var m=manifest();service.run(request(seed(),m));gateway.calls.clear();
        var legacy=new AssessmentExecutionManifest(m.evidenceSelection(),m.classification(),m.scoring(),m.criteriaCatalogVersion(),m.classificationPolicyVersion(),m.rubricVersion(),m.budget(),m.splitPolicy());
        assertThrows(AssessmentFailure.class,()->service.run(request(seed(),legacy)));assertTrue(gateway.calls.isEmpty());
    }
    @Test void alteredRubricChecksumFailsBeforeCalling() {
        var changed=manifest().withConfiguration("f".repeat(64),manifest().options());
        assertNotEquals(manifest().checksum(),changed.checksum());
        assertThrows(AssessmentFailure.class,()->service.run(request(seed(),changed)));assertTrue(gateway.calls.isEmpty());
    }
    @Test void promptContentAndBudgetDriftAreRejectedBeforeCalling() {
        var m=manifest();var c=m.classification();
        var drift=new AssessmentExecutionManifest(m.evidenceSelection(),new AssessmentExecutionManifest.ProviderStage(c.provider(),c.modelVersion(),c.promptVersion(),"f".repeat(64),c.responseSchemaVersion()),m.scoring(),m.criteriaCatalogVersion(),m.classificationPolicyVersion(),m.rubricVersion(),m.budget(),m.splitPolicy())
            .withConfiguration(m.rubricChecksum(),m.options());
        assertThrows(AssessmentFailure.class,()->service.run(request(seed(),drift)));
        var budget=new AssessmentExecutionManifest(m.evidenceSelection(),c,m.scoring(),m.criteriaCatalogVersion(),m.classificationPolicyVersion(),m.rubricVersion(),new AssessmentExecutionManifest.Budget(120000,20,20,1),m.splitPolicy())
            .withConfiguration(m.rubricChecksum(),m.options());
        assertThrows(AssessmentFailure.class,()->service.run(request(seed(),budget)));assertTrue(gateway.calls.isEmpty());
    }
    @Test void unprocessedInputHoldsBeforePaidClassification() {
        var s=seed();var incomplete=s.withEvidence(s.allowedEvidence(),s.evidenceSelection(),List.of(new CoverageNote(CoverageNote.Kind.UNPROCESSED,"RFP","Missing required scope",1)));
        assertEquals(AssessmentFailure.Kind.PLAN_NOT_READY,assertThrows(AssessmentFailure.class,()->service.run(request(incomplete,manifest()))).kind());
        assertTrue(gateway.calls.isEmpty());assertTrue(plans.saved.isEmpty());
    }
    @Test void candidateKeepsUnevaluatedItemsSeparateAndCannotPublish() {
        var result=service.run(request(seed(),manifest()));var candidate=new AssessmentResultMapper().map(result);
        assertEquals(result.plan().planHash(),candidate.planHash());assertFalse(candidate.publishable());
        assertFalse(candidate.deferred().isEmpty());assertEquals(result.scoring().officialScores(),candidate.official());
        assertThrows(IllegalArgumentException.class,()->new AssessmentResultMapper.Candidate(candidate.analysisId(),candidate.inputHash(),candidate.manifestChecksum(),candidate.planId(),candidate.planHash(),candidate.official(),candidate.bonus(),candidate.deferred(),candidate.summary(),true));
    }
    @Test void gateDisagreementCannotBeMappedToScore() {
        var other=new LinkedHashMap<>(judgments());other.put(RULE_A,a509.sai42.analysis.eligibility.JudgmentStatus.PARTICIPATION_RESTRICTED);
        var held=service(new ScriptedGateway(other),plans,executions,artifacts).run(request(seed(),manifest()));
        assertThrows(AssessmentFailure.class,()->new AssessmentResultMapper().map(held));assertTrue(held.scoring()==null);
    }
}

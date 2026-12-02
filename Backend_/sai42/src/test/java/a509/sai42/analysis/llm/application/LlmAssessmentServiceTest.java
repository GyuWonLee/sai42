package a509.sai42.analysis.llm.application;
import java.util.*;
import org.junit.jupiter.api.Test;
import a509.sai42.analysis.llm.AssessmentFixtures.*;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.analysis.llm.persistence.AssessmentExecutionRepository.Status;
import static a509.sai42.analysis.llm.AssessmentFixtures.*;
import static a509.sai42.analysis.llm.api.AssessmentFailure.Stage;
import static org.junit.jupiter.api.Assertions.*;
class LlmAssessmentServiceTest {
    InMemoryPlans plans=new InMemoryPlans(); InMemoryExecutions executions=new InMemoryExecutions(); InMemoryArtifacts artifacts=new InMemoryArtifacts();
    ScriptedGateway gateway=new ScriptedGateway(judgments()); LlmAssessmentService service=service(gateway,plans,executions,artifacts);
    @Test void fullRunSelectsClassifiesPlansAndScoresWithArtifactsAndRecordsPerStage() {
        var result=service.run(request(seed(),manifest()));
        assertEquals(AssessmentResult.Outcome.SCORED,result.outcome()); assertFalse(result.planReused()); assertNotNull(result.classification());
        assertEquals(2,gateway.calls.size()); assertEquals(Stage.CLASSIFICATION,gateway.calls.get(0).stage()); assertEquals(Stage.SCORING,gateway.calls.get(1).stage());
        assertEquals(2,artifacts.stored.size()); assertEquals(1,plans.saved.size());
        assertEquals(List.of(Status.STARTED,Status.RECEIVED,Status.VALIDATED),executions.statuses(Stage.CLASSIFICATION));
        assertEquals(List.of(Status.VALIDATED),executions.statuses(Stage.PLAN));
        assertEquals(List.of(Status.STARTED,Status.RECEIVED,Status.VALIDATED),executions.statuses(Stage.SCORING));
        assertEquals(AssessmentExecutionManifest.SelectionMethod.RULES,result.input().evidenceSelection().method());
        assertEquals(4,result.input().allowedEvidence().size()); // 3 company fragments within budget + 1 notice fragment
        assertEquals(1,result.scoring().officialScores().size()); assertFalse(result.scoring().summary().publishable());
        assertFalse(gateway.calls.get(1).userPrompt().contains("eligibilityContext"));
    }
    /** 기준 0건: 분류·채점 호출 없이 BLOCKED 계획을 등록하고 빈 채점 결과로 돌려준다. 근거 출처(분류 생략)는 범위 메모로 남는다. */
    @Test void withoutModelRegistersABlockedPlanAndReturnsAnEmptyScoringWithoutAnyPaidCall() {
        var seed=noCriteriaSeed();
        var company=seed.allowedEvidence().stream().filter(e->e.ref().domain()==EvidenceDomain.COMPANY).map(e->e.ref().evidenceId()).toList();
        var result=service.assessWithoutModel(request(seed,manifest()),Map.of(RULE_A,List.of(company.getFirst())));
        assertEquals(AssessmentResult.Outcome.SCORED,result.outcome()); assertNull(result.classification()); assertFalse(result.planReused());
        assertTrue(gateway.calls.isEmpty()); assertTrue(artifacts.stored.isEmpty()); assertEquals(1,plans.saved.size());
        assertEquals(List.of(Status.VALIDATED),executions.statuses(Stage.PLAN));
        assertTrue(executions.statuses(Stage.CLASSIFICATION).isEmpty()); assertTrue(executions.statuses(Stage.SCORING).isEmpty());
        assertTrue(result.plan().builtWithoutModel()); assertEquals(Map.of(RULE_A,List.of(company.getFirst())),result.plan().eligibility().evidence());
        assertTrue(result.scoring().officialScores().isEmpty()); assertTrue(result.scoring().bonusScores().isEmpty()); assertFalse(result.scoring().summary().publishable());
        assertTrue(result.input().inputCoverage().stream().anyMatch(n->n.kind()==CoverageNote.Kind.OMITTED && n.subject().equals("classification")));
        // 같은 입력·구성은 계획을 재사용하고 여전히 호출이 없다
        var again=service.assessWithoutModel(request(seed,manifest()),Map.of());
        assertTrue(again.planReused()); assertNull(again.classification()); assertEquals(1,plans.saved.size()); assertTrue(gateway.calls.isEmpty());
        assertTrue(executions.statuses(Stage.PLAN).contains(Status.REUSED));
        // 기준이 있는 입력은 이 길로 올 수 없다
        assertEquals(AssessmentFailure.Kind.VALIDATION,assertThrows(AssessmentFailure.class,()->service.assessWithoutModel(request(seed(),manifest()),Map.of())).kind());
    }
    /** 자격이 충족이 아니면 run()과 같은 결과 종류로 돌려줘 호출자가 자격 전용 경로로 간다. 이때도 호출은 없다. */
    @Test void withoutModelKeepsNonSatisfiedEligibilityOutOfScoring() {
        var seed=noCriteriaSeed();
        Map<UUID,a509.sai42.analysis.eligibility.JudgmentStatus> restricted=new LinkedHashMap<>();
        restricted.put(RULE_A,a509.sai42.analysis.eligibility.JudgmentStatus.PARTICIPATION_RESTRICTED); restricted.put(RULE_B,null);
        var result=service.assessWithoutModel(new LlmAssessmentService.Request(seed,manifest(),
            a509.sai42.analysis.eligibility.JudgmentStatus.PARTICIPATION_RESTRICTED,restricted,SCORING_REQUEST),Map.of());
        assertEquals(AssessmentResult.Outcome.PLAN_BLOCKED,result.outcome()); assertNull(result.scoring()); assertTrue(result.plan().builtWithoutModel());
        assertTrue(gateway.calls.isEmpty()); assertEquals(1,plans.saved.size());
    }
    @Test void secondRunUnderSameManifestReusesStoredPlanWithoutClassifying() {
        var input=seed();
        service.run(request(input,manifest())); gateway.calls.clear();
        var result=service.run(request(input,manifest()));
        assertTrue(result.planReused()); assertNull(result.classification()); assertEquals(1,gateway.calls.size()); assertEquals(Stage.SCORING,gateway.calls.getFirst().stage());
        assertTrue(executions.statuses(Stage.PLAN).contains(Status.REUSED));
        gateway.calls.clear(); // another manifest: the stored plan is not reused, and the provider's model must match that manifest
        var drift=assertThrows(AssessmentFailure.class,()->service.run(request(input,manifest("other-model"))));
        assertEquals(AssessmentFailure.Kind.VALIDATION,drift.kind()); assertEquals(0,gateway.calls.size()); assertEquals(1,plans.saved.size());
    }
    @Test void scoringFailureIsRecordedOnceWithoutPaidRetryAndPlanStays() {
        gateway.overrides.put(Stage.SCORING,r->{ throw new AssessmentFailure(Stage.SCORING,AssessmentFailure.Kind.TIMEOUT,"timeout"); });
        var failure=assertThrows(AssessmentFailure.class,()->service.run(request(seed(),manifest())));
        assertEquals(AssessmentFailure.Kind.TIMEOUT,failure.kind()); assertEquals(2,gateway.calls.size());
        assertEquals(List.of(Status.STARTED,Status.FAILED),executions.statuses(Stage.SCORING)); assertEquals(1,plans.saved.size()); assertEquals(1,artifacts.stored.size());
    }
    @Test void truncatedOrMalformedModelOutputIsAFailureNotAZeroScore() {
        gateway.overrides.put(Stage.SCORING,r->ScriptedGateway.completion(r,"{\"officialScores\":[]}",MODEL));
        var failure=assertThrows(AssessmentFailure.class,()->service.run(request(seed(),manifest())));
        assertEquals(AssessmentFailure.Kind.MALFORMED,failure.kind()); assertEquals(List.of(Status.STARTED,Status.FAILED),executions.statuses(Stage.SCORING));
    }
    @Test void providerModelDifferentFromFixedManifestIsRejectedAfterArchiving() {
        var drifting=new ScriptedGateway(judgments(),"unexpected-model"); var drifted=service(drifting,plans,executions,artifacts);
        var failure=assertThrows(AssessmentFailure.class,()->drifted.run(request(seed(),manifest())));
        assertEquals(AssessmentFailure.Kind.VALIDATION,failure.kind()); assertEquals(1,artifacts.stored.size()); assertTrue(plans.saved.isEmpty());
    }
    @Test void missingServerJudgmentIsRejectedBeforeAnyPaidCall() {
        var partial=new LlmAssessmentService.Request(seed(),manifest(),a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED,Map.of(RULE_A,a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED),SCORING_REQUEST);
        assertEquals(AssessmentFailure.Kind.VALIDATION,assertThrows(AssessmentFailure.class,()->service.run(partial)).kind());
        assertTrue(gateway.calls.isEmpty()); assertTrue(executions.records.isEmpty());
    }
    @Test void seedVersionsMustMatchManifestAndInvalidClassificationIsRejectedAndRecorded() {
        var wrong=new AssessmentExecutionManifest(manifest().evidenceSelection(),manifest().classification(),manifest().scoring(),"criteria-catalog-v2",
            manifest().classificationPolicyVersion(),manifest().rubricVersion(),manifest().budget(),manifest().splitPolicy());
        assertEquals(AssessmentFailure.Kind.VALIDATION,assertThrows(AssessmentFailure.class,()->service.run(request(seed(),wrong))).kind());
        gateway.overrides.put(Stage.CLASSIFICATION,r->ScriptedGateway.completion(r,classificationAnswer(data(r.userPrompt()),judgments()).replace(CRIT_P.toString(),UUID.randomUUID().toString()),MODEL));
        assertEquals(AssessmentFailure.Kind.VALIDATION,assertThrows(AssessmentFailure.class,()->service.run(request(seed(),manifest()))).kind());
        assertEquals(List.of(Status.STARTED,Status.RECEIVED,Status.REJECTED),executions.statuses(Stage.CLASSIFICATION)); assertTrue(plans.saved.isEmpty());
    }
    @Test void gateMismatchStopsBeforePaidScoring() {
        var wrong=new LinkedHashMap<>(judgments());wrong.put(RULE_A,a509.sai42.analysis.eligibility.JudgmentStatus.PARTICIPATION_RESTRICTED);
        var mismatch=service(new ScriptedGateway(wrong),plans,executions,artifacts).run(request(seed(),manifest()));
        assertEquals(AssessmentResult.Outcome.REVIEW_REQUIRED,mismatch.outcome());assertNull(mismatch.scoring());
        assertTrue(executions.statuses(Stage.SCORING).isEmpty());
    }
    @Test void reusedPlanComparesJudgmentValuesNotOnlyKeys() {
        var input=seed();service.run(request(input,manifest()));gateway.calls.clear();
        var changed=new LinkedHashMap<>(judgments());changed.put(RULE_A,a509.sai42.analysis.eligibility.JudgmentStatus.SOURCE_REVIEW_REQUIRED);
        assertThrows(AssessmentFailure.class,()->service.run(new LlmAssessmentService.Request(input,manifest(),
            a509.sai42.analysis.eligibility.JudgmentStatus.SOURCE_REVIEW_REQUIRED,changed,SCORING_REQUEST)));
        assertTrue(gateway.calls.isEmpty());
    }
    /** 원장 경로 대역: 게이트웨이로 보내고, 서비스가 넘긴 검증 결과를 단계별로 모은다(실제 원장은 LedgerRecordedChatCalls). */
    static final class FakeRecorded implements RecordedChatCalls {
        final ScriptedGateway gateway; final Map<Stage,Recorded<?>> recorded=new EnumMap<>(Stage.class);
        FakeRecorded(ScriptedGateway gateway) { this.gateway=gateway; }
        @Override public <T> T complete(ChatCompletionGateway.ChatRequest request,java.util.function.Function<ChatCompletionGateway.Completion,Recorded<T>> validator) {
            var out=validator.apply(gateway.complete(request)); recorded.put(request.stage(),out); return out.value();
        }
    }
    /** 원장 경로(11-11): 분류·채점이 원장 경로로만 나가고, 원장이 대조할 결과(분류 요청 ID·입력 해시, 계획 기준 점수 JSON)를 남긴다. */
    @Test void recordedRunSendsBothStagesThroughTheLedgerPathWithTheirLedgerResults() {
        var recorded=new FakeRecorded(gateway);
        var result=service.run(new LlmAssessmentService.Request(seed(),manifest(),a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED,judgments(),SCORING_REQUEST,null,recorded));
        assertEquals(AssessmentResult.Outcome.SCORED,result.outcome());
        assertEquals(List.of(Stage.CLASSIFICATION,Stage.SCORING),gateway.calls.stream().map(ChatCompletionGateway.ChatRequest::stage).toList());
        var classification=recorded.recorded.get(Stage.CLASSIFICATION);
        assertEquals(RecordedChatCalls.Status.VALIDATED,classification.status());
        assertEquals(result.input().classificationRequestId().toString(),classification.result().path("classificationRequestId").asString());
        assertEquals(result.input().inputHash(),classification.result().path("inputHash").asString());
        var scoring=recorded.recorded.get(Stage.SCORING);
        assertEquals(RecordedChatCalls.Status.VALIDATED,scoring.status());
        var json=scoring.result();
        assertEquals(new TreeSet<>(List.of("scoringRequestId","planHash","officialScores","bonusScores","inputLimitations")),
            new TreeSet<>(json.propertyNames()));
        assertEquals(SCORING_REQUEST.toString(),json.path("scoringRequestId").asString());
        assertEquals(result.plan().planHash(),json.path("planHash").asString());
        var item=json.path("officialScores").path(0);
        assertEquals(new TreeSet<>(List.of("itemRef","status","score","reason","evidence")),new TreeSet<>(item.propertyNames()));
        assertEquals(result.scoring().officialScores().size(),json.path("officialScores").size());
        // 서비스 결과는 원장 경로가 아닐 때와 같다
        assertEquals(1,result.scoring().officialScores().size()); assertEquals(1,plans.saved.size());
    }
    /** 원장 경로의 검증 실패는 원장에 REJECTED로 남기고 같은 실패를 던진다. 다시 보내지 않는다. */
    @Test void recordedScoringRejectionStaysRejectedWithoutAnotherPaidCall() {
        gateway.overrides.put(Stage.SCORING,r->ScriptedGateway.completion(r,"{\"not\":\"a scoring answer\"}",MODEL));
        var recorded=new FakeRecorded(gateway);
        assertThrows(AssessmentFailure.class,()->service.run(new LlmAssessmentService.Request(seed(),manifest(),
            a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED,judgments(),SCORING_REQUEST,null,recorded)));
        var scoring=recorded.recorded.get(Stage.SCORING);
        assertEquals(RecordedChatCalls.Status.REJECTED,scoring.status()); assertNull(scoring.result()); assertNotNull(scoring.failureKind());
        assertEquals(2,gateway.calls.size());
    }

}

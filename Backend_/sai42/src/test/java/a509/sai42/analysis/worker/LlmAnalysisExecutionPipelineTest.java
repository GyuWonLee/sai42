package a509.sai42.analysis.worker;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.transaction.*;
import org.springframework.transaction.support.*;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.analysis.llm.application.*;
import a509.sai42.analysis.llm.AssessmentFixtures.*;
import a509.sai42.analysis.llm.config.AssessmentPromptRegistry;
import a509.sai42.analysis.input.PersonnelCountSelector;
import a509.sai42.analysis.input.NoticeFixedInputSource;
import a509.sai42.analysis.result.AnalysisFinalizationRepository;
import static a509.sai42.analysis.llm.AssessmentFixtures.*;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

class LlmAnalysisExecutionPipelineTest {
    @Test void adoptedManifestUsesAdoptedServiceAndNeverFallsBackToIndependentExtraction() {
        var prompt=new AssessmentPromptRegistry().require(NoticeMethodEnrichment.PROMPT);
        var old=request;var manifest=new ThreeStageAssessmentManifest(new AssessmentExecutionManifest.ProviderStage("GMS",MODEL,prompt.name(),prompt.checksum(),prompt.responseSchemaVersion()),old.manifest().assessment(),PersonnelCountSelector.VERSION);
        request=new ThreeStageAssessmentService.Request(old.analysisId(),old.companyId(),old.dataBasis(),old.profileRevisionId(),old.profileVersion(),old.noticeVersionId(),old.extractionRequestId(),old.scoringRequestId(),manifest,old.bundleId(),old.pointerSeq());
        when(bindings.loadFixed(claim,draft)).thenReturn(request);when(bindings.recordedExtraction(claim,draft,request)).thenReturn(extraction);
        var adopted=mock(AdoptedNoticeAssessment.class);var calls=mock(RecordedChatCalls.class);when(bindings.recordedCalls(claim,draft,request)).thenReturn(calls);
        when(adopted.run(request,calls,draft.inputHash())).thenReturn(new ThreeStageAssessmentService.Result(ThreeStageAssessmentService.Status.REVIEW_REQUIRED,"f".repeat(64),null,false,null));
        var route=new LlmAnalysisExecutionPipeline(bindings,assessment,null,adopted);
        assertThrows(RuntimeException.class,()->route.infer(claim,draft));
        verify(adopted).run(request,calls,draft.inputHash());verify(assessment,never()).run(any(),any());verify(assessment,never()).run(any(),any(),any());
    }
    final LlmAnalysisExecutionPipeline.Bindings bindings=mock(LlmAnalysisExecutionPipeline.Bindings.class);
    final ThreeStageAssessmentService assessment=mock(ThreeStageAssessmentService.class);
    final ThreeStageAssessmentService.RecordedExtraction extraction=mock(ThreeStageAssessmentService.RecordedExtraction.class);
    final AnalysisFinalizationRepository finalizer=mock(AnalysisFinalizationRepository.class);
    final LlmAnalysisExecutionPipeline pipeline=new LlmAnalysisExecutionPipeline(bindings,assessment);
    final RecordingTransactions manager=new RecordingTransactions();
    final a509.sai42.company.api.MembershipQueryService memberships =
        mock(a509.sai42.company.api.MembershipQueryService.class);
    final AnalysisExecutionService execution = new AnalysisExecutionService(pipeline, manager, finalizer, memberships);
    final ClassificationInput seed=seed();
    final AnalysisItemClaimRepository.Claim claim=new AnalysisItemClaimRepository.Claim(UUID.randomUUID(),UUID.randomUUID(),seed.companyId(),UUID.randomUUID(),seed.dataBasis(),seed.fixedVersions().profileVersion(),1L,1,1,"{}","v1");
    final AnalysisExecutionPipeline.Draft draft=new AnalysisExecutionPipeline.Draft(seed.analysisId(),seed.inputHash(),MODEL,"scoring-v1");
    ThreeStageAssessmentService.Request request;
    AssessmentResult scored;
    @BeforeEach void setup() {
        when(memberships.findAnalysisTargetCompanyIds(claim.basis())).thenReturn(List.of(claim.companyId()));
        var prompt=new AssessmentPromptRegistry().require(AssessmentPromptRegistry.THREE_STAGE_EXTRACTION);
        var manifest=new ThreeStageAssessmentManifest(new AssessmentExecutionManifest.ProviderStage("GMS",MODEL,prompt.name(),prompt.checksum(),prompt.responseSchemaVersion()),manifest(),PersonnelCountSelector.VERSION);
        request=new ThreeStageAssessmentService.Request(seed.analysisId(),seed.companyId(),seed.dataBasis(),seed.fixedVersions().profileRevisionId(),seed.fixedVersions().profileVersion(),seed.fixedVersions().noticeVersionId(),UUID.randomUUID(),SCORING_REQUEST,manifest,UUID.randomUUID(),1);
        when(bindings.prepare(claim)).thenAnswer(c->{assertTrue(TransactionSynchronizationManager.isActualTransactionActive());return draft;});
        when(bindings.loadFixed(claim,draft)).thenAnswer(c->{assertFalse(TransactionSynchronizationManager.isActualTransactionActive());return request;});
        scored=service(new ScriptedGateway(judgments()),new InMemoryPlans(),new InMemoryExecutions(),new InMemoryArtifacts()).run(request(seed,manifest()));
        when(bindings.recordedExtraction(claim,draft,request)).thenAnswer(c->{
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return extraction;
        });
        when(assessment.run(request,extraction)).thenReturn(new ThreeStageAssessmentService.Result(ThreeStageAssessmentService.Status.ASSESSED,"f".repeat(64),null,false,scored));
    }
    @Test void departedCompanyNeverReachesPaidInference() {
        when(memberships.findAnalysisTargetCompanyIds(claim.basis())).thenReturn(List.of());

        execution.execute(claim);

        verifyNoInteractions(assessment, finalizer);
        verify(bindings).failed(eq(claim), eq(AnalysisExecutionPipeline.Stage.FIX_INPUT), any());
    }

    @Test void membershipRevokedAfterInferencePreventsPublication() {
        when(memberships.findAnalysisTargetCompanyIds(claim.basis()))
            .thenReturn(List.of(claim.companyId()), List.of(claim.companyId()), List.of());
        execution.execute(claim);
        verify(bindings).persist(eq(claim), eq(draft), any());
        verify(bindings).failed(eq(claim), eq(AnalysisExecutionPipeline.Stage.FINALIZE), any());
        verifyNoInteractions(finalizer);
    }

    @Test void fourStagesKeepInferenceOutsideTxAndFinalizeAfterSavedResults() {
        doAnswer(c->{assertTrue(TransactionSynchronizationManager.isActualTransactionActive());return null;}).when(bindings).persist(eq(claim),eq(draft),any());
        execution.execute(claim);
        var order=inOrder(bindings,assessment,finalizer);
        order.verify(bindings).prepare(claim);order.verify(bindings).loadFixed(claim,draft);
        order.verify(bindings).recordedExtraction(claim,draft,request);order.verify(assessment).run(request,extraction);
        order.verify(bindings).persist(eq(claim),eq(draft),argThat(c->!c.publishable() && c.planHash().equals(scored.plan().planHash())));
        // 채점 경로도 계획의 자격 판정을 같은 결과 TX에서 저장한다(FE 11-10 요청 4번)
        order.verify(bindings).persistScoredEligibility(eq(claim),eq(draft),argThat(e->e.judgments().equals(scored.plan().eligibility().judgments())));
        order.verify(bindings).assertFinalizable(claim,draft);
        order.verify(finalizer).finalizeAnalysis(eq(draft.analysisId()),any(),any(),anyString());
        assertEquals(3,manager.commits);verify(bindings,never()).failed(any(),any(),any());
    }
    /** 기준 0건: 3단계 서비스가 추출 없는 결과를 주면 추출 바인딩을 열지 않고 채점 결과와 같은 저장·최종화 경로로 간다. */
    @Test void extractionFreeResultSkipsTheExtractionBindingAndPersistsLikeAScoringResult() {
        var withoutModel=service(new ScriptedGateway(judgments()),new InMemoryPlans(),new InMemoryExecutions(),new InMemoryArtifacts())
            .assessWithoutModel(request(noCriteriaSeed(),manifest()),Map.of());
        when(assessment.runWithoutExtraction(request,null)).thenReturn(Optional.of(new ThreeStageAssessmentService.Result(
            ThreeStageAssessmentService.Status.ASSESSED,"e".repeat(64),null,false,withoutModel)));

        execution.execute(claim);

        // 추출 바인딩은 확인만 하고 쓰지 않는다(유료 추출 없음). 추출 경로의 3단계 평가는 부르지 않는다
        verifyNoInteractions(extraction); verify(assessment,never()).run(any(),any()); verify(assessment,never()).run(any(),any(),any());
        verify(bindings).persist(eq(claim),eq(draft),argThat(c->c.official().isEmpty() && c.bonus().isEmpty() && c.planHash().equals(withoutModel.plan().planHash())));
        verify(bindings).persistScoredEligibility(eq(claim),eq(draft),argThat(e->e.judgments().equals(withoutModel.plan().eligibility().judgments())));
        verify(finalizer).finalizeAnalysis(eq(draft.analysisId()),any(),any(),anyString());
        verify(bindings,never()).failed(any(),any(),any());
    }
    @Test void approvalHoldDoesNotPersistOrFinalizeAndDelegatesRelease() {
        when(assessment.run(request,extraction)).thenReturn(new ThreeStageAssessmentService.Result(ThreeStageAssessmentService.Status.REVIEW_REQUIRED,"f".repeat(64),null,false,null));
        execution.execute(claim);
        verify(bindings).deferred(eq(claim),eq(AnalysisExecutionPipeline.Stage.INFER),any());
        verify(bindings,never()).persist(any(),any(),any());verifyNoInteractions(finalizer);
    }

    @Test void missingRecordedCallDefersWithoutFallingBackToLegacyExtraction() {
        when(bindings.recordedExtraction(claim,draft,request)).thenReturn(null);
        execution.execute(claim);
        verify(bindings).deferred(eq(claim),eq(AnalysisExecutionPipeline.Stage.INFER),any());
        verifyNoInteractions(assessment,finalizer);
    }

    @Test void missingAdoptedWeightsDeferBeforeTaskMatchAndPublication() {
        var taskMatch = mock(a509.sai42.analysis.taskfit.integration.TaskMatchClient.class);
        var staged = new LlmAnalysisExecutionPipeline(bindings, assessment,
            new a509.sai42.analysis.taskfit.TaskFitAssessmentStage(taskMatch));
        var execution = new AnalysisExecutionService(staged, manager, finalizer, memberships);
        when(assessment.run(request,extraction)).thenThrow(new AssessmentFailure(AssessmentFailure.Stage.PLAN,
            AssessmentFailure.Kind.PLAN_NOT_READY, "WEIGHTS_NOT_READY"));

        execution.execute(claim);

        verify(bindings).deferred(eq(claim),eq(AnalysisExecutionPipeline.Stage.INFER),any());
        verify(bindings, never()).persist(any(), any(), any());
        verify(bindings, never()).taskFitInput(any(), any(), any());
        verifyNoInteractions(taskMatch, finalizer);
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"quality lowered","adoption advanced","evidence withdrawn"})
    void finalizationRecheckCanHoldPublicationAfterResultsWereSaved(String reason) {
        doThrow(new AssessmentFailure(AssessmentFailure.Stage.PLAN,AssessmentFailure.Kind.PLAN_NOT_READY,reason)).when(bindings).assertFinalizable(claim,draft);
        execution.execute(claim);
        verify(bindings).persist(eq(claim),eq(draft),any());verify(bindings).deferred(eq(claim),eq(AnalysisExecutionPipeline.Stage.FINALIZE),any());
        verifyNoInteractions(finalizer);assertEquals(1,manager.rollbacks);
    }
    @Test void retryingFinalizationAfterStoredResultsDoesNotRepeatInferenceOrSaving() {
        when(finalizer.finalizeAnalysis(eq(draft.analysisId()),any(),any(),anyString()))
            .thenThrow(new IllegalStateException("publication interrupted"))
            .thenReturn(AnalysisFinalizationRepository.Outcome.PUBLISHED);
        execution.execute(claim);
        verify(bindings).failed(eq(claim),eq(AnalysisExecutionPipeline.Stage.FINALIZE),any());
        clearInvocations(bindings,assessment,finalizer);

        assertEquals(AnalysisFinalizationRepository.Outcome.PUBLISHED,execution.finalizeStored(claim,draft));
        verify(bindings).assertFinalizable(claim,draft);
        verify(bindings,never()).prepare(any());
        verify(bindings,never()).persist(any(),any(),any());
        verifyNoInteractions(assessment);
        verify(finalizer).finalizeAnalysis(eq(draft.analysisId()),any(),any(),
            eq("analysis:"+draft.analysisId()+":"+claim.requestSequence()));
    }
    @Test void saveFailurePreservesStageAndNeverFinalizes() {
        var failure=new IllegalStateException("storage unavailable");
        doThrow(failure).when(bindings).persist(any(),any(),any());execution.execute(claim);
        verify(bindings).failed(claim,AnalysisExecutionPipeline.Stage.SAVE_RESULTS,failure);verifyNoInteractions(finalizer);
    }
    @Test void inferenceCannotRunInsideCallerTransaction() {
        new TransactionTemplate(manager).executeWithoutResult(status->assertThrows(IllegalStateException.class,()->pipeline.infer(claim,draft)));
        verifyNoInteractions(assessment);
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void taskFitValidationControlsPersistenceAndPublication(boolean invalidEvidence) {
        var client=mock(a509.sai42.analysis.taskfit.integration.TaskMatchClient.class);
        UUID task=UUID.randomUUID(),evidence=UUID.randomUUID();
        when(client.match(any())).thenAnswer(c->{assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return new a509.sai42.analysis.taskfit.integration.TaskMatchClient.Response(List.of(new a509.sai42.analysis.taskfit.integration.TaskMatchClient.Match(task,true,
                a509.sai42.analysis.taskfit.TaskRelevance.Relevance.DIRECT,null,Set.of(),Set.of(invalidEvidence ? UUID.randomUUID() : evidence),Set.of())),"tm-model","tm-prompt");});
        var stage=new a509.sai42.analysis.taskfit.TaskFitAssessmentStage(client);
        var withFit=new LlmAnalysisExecutionPipeline(bindings,assessment,stage);
        var run=new AnalysisExecutionService(withFit,manager,finalizer,memberships);
        var rules=new a509.sai42.analysis.rules.AnalysisRules("v1","c".repeat(64),new java.math.BigDecimal("0.5"),new java.math.BigDecimal("0.7"),new java.math.BigDecimal("0.4"),
            Map.of("DIRECT",java.math.BigDecimal.ONE,"PARTIAL",new java.math.BigDecimal("0.6"),"INDIRECT",new java.math.BigDecimal("0.3"),"NO_EVIDENCE",java.math.BigDecimal.ZERO));
        var matchRequest=new a509.sai42.analysis.taskfit.integration.TaskMatchClient.Request(seed.companyId(),seed.dataBasis(),seed.fixedVersions().profileRevisionId(),seed.fixedVersions().profileVersion(),
            seed.fixedVersions().noticeVersionId(),List.of(new a509.sai42.analysis.taskfit.integration.TaskMatchClient.Task(task,"검색 구축",Set.of())),
            List.of(new a509.sai42.analysis.taskfit.integration.TaskMatchClient.Project(UUID.randomUUID(),"검색 구축","설명","G2B_AWARD",Set.of(evidence))),true);
        var eligibility=new a509.sai42.analysis.eligibility.EligibilityComposer.Outcome(a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED,
            Map.of(RULE_A,a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED),1,false,false,java.math.BigDecimal.ONE);
        var ready=new NoticeFixedInputSource.Area(NoticeFixedInputSource.AreaStatus.READY_DATA,null);
        var empty=new NoticeFixedInputSource.Area(NoticeFixedInputSource.AreaStatus.EMPTY_CONFIRMED,UUID.randomUUID());
        var fixed=new NoticeFixedInputSource.FixedInput(matchRequest.noticeVersionId(),1,UUID.randomUUID(),1,"bundle-hash",
            empty,List.of(),empty,List.of(),List.of(),ready,
            List.of(new NoticeFixedInputSource.CoreTask(task,"검색 구축",null,null,null)),
            List.of(new NoticeFixedInputSource.TaskWeight(task,java.math.BigDecimal.ONE,"equal-weight/v1","EQUAL")));
        when(bindings.taskFitInput(eq(claim),eq(draft),any())).thenReturn(
            a509.sai42.analysis.taskfit.TaskFitAssessmentStage.Input.fromFixed(matchRequest,fixed,eligibility,List.of(),null,rules));
        doAnswer(c->{assertTrue(TransactionSynchronizationManager.isActualTransactionActive());return null;}).when(bindings).persistTaskFit(eq(claim),eq(draft),any());
        run.execute(claim);
        if (invalidEvidence) {
            verify(bindings).failed(eq(claim), eq(AnalysisExecutionPipeline.Stage.INFER),
                argThat(error -> error instanceof AssessmentFailure failure
                    && failure.kind() == AssessmentFailure.Kind.VALIDATION));
            verify(bindings, never()).persist(any(), any(), any());
            verify(bindings, never()).persistTaskFit(any(), any(), any());
            verifyNoInteractions(finalizer);
            return;
        }
        var order=inOrder(bindings,client,finalizer);
        order.verify(bindings).loadFixed(claim,draft);order.verify(client).match(any());
        order.verify(bindings).persist(eq(claim),eq(draft),any());
        order.verify(bindings).persistTaskFit(eq(claim),eq(draft),argThat(fit->
            fit.decision().group()==a509.sai42.analysis.taskfit.RecommendationGroupResolver.Group.PRIORITY_REVIEW
            && "v1".equals(fit.rulesVersion()) && "EQUAL".equals(fit.weightBasis().weightMode())
            && "equal-weight/v1".equals(fit.weightBasis().policyVersion())));
        order.verify(finalizer).finalizeAnalysis(eq(draft.analysisId()),any(),any(),anyString());
        verify(bindings,never()).failed(any(),any(),any());
    }
    @Test void taskFitPolicyHoldDefersWithoutPersistingEitherResult() {
        var client=mock(a509.sai42.analysis.taskfit.integration.TaskMatchClient.class);
        when(client.match(any())).thenReturn(new a509.sai42.analysis.taskfit.integration.TaskMatchClient.Response(List.of(),"tm-model","tm-prompt"));
        var run=new AnalysisExecutionService(new LlmAnalysisExecutionPipeline(bindings,assessment,new a509.sai42.analysis.taskfit.TaskFitAssessmentStage(client)),manager,finalizer,memberships);
        var rules=new a509.sai42.analysis.rules.AnalysisRules("v1","c".repeat(64),new java.math.BigDecimal("0.5"),new java.math.BigDecimal("0.7"),new java.math.BigDecimal("0.4"),Map.of("DIRECT",java.math.BigDecimal.ONE));
        var empty=new a509.sai42.analysis.taskfit.integration.TaskMatchClient.Request(seed.companyId(),seed.dataBasis(),seed.fixedVersions().profileRevisionId(),seed.fixedVersions().profileVersion(),seed.fixedVersions().noticeVersionId(),List.of(),List.of(),true);
        var eligibility=new a509.sai42.analysis.eligibility.EligibilityComposer.Outcome(a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED,Map.of(),1,false,false,java.math.BigDecimal.ONE);
        when(bindings.taskFitInput(eq(claim),eq(draft),any())).thenReturn(new a509.sai42.analysis.taskfit.TaskFitAssessmentStage.Input(empty,Map.of(),eligibility,List.of(),null,rules));
        run.execute(claim);
        verify(bindings).deferred(eq(claim),eq(AnalysisExecutionPipeline.Stage.INFER),any());
        verify(bindings,never()).persist(any(),any(),any());verify(bindings,never()).persistTaskFit(any(),any(),any());verifyNoInteractions(finalizer);
    }
    // ---- §11(FE 11-10 결정): 자격 요약이 SATISFIED가 아니면 공식 채점 없이 자격 결과 + 과업 적합도로 게시한다 ----

    /** 계획의 자격 판정만 바꾼 채점 전 결과(REVIEW_REQUIRED). 계획 해시는 내용에 맞게 다시 계산한다. */
    AssessmentResult unscored(a509.sai42.analysis.eligibility.JudgmentStatus summary,boolean reviewRequired) {
        var p=scored.plan();
        var eligibility=new ScoringPlan.Eligibility(summary,Map.of(RULE_A,summary),reviewRequired);
        var draftPlan=new ScoringPlan(p.planId(),p.planVersion(),null,p.analysisId(),p.inputHash(),p.classificationRequestId(),p.fixedVersions(),
            p.manifestChecksum(),p.rubricVersion(),eligibility,p.officialItems(),p.bonusItems(),p.deferredItems(),p.status());
        var plan=new ScoringPlan(p.planId(),p.planVersion(),draftPlan.computeHash(),p.analysisId(),p.inputHash(),p.classificationRequestId(),p.fixedVersions(),
            p.manifestChecksum(),p.rubricVersion(),eligibility,p.officialItems(),p.bonusItems(),p.deferredItems(),p.status());
        return new AssessmentResult(AssessmentResult.Outcome.REVIEW_REQUIRED,scored.manifestChecksum(),scored.input(),scored.classification(),
            scored.planReused(),plan,null,scored.artifacts());
    }
    a509.sai42.analysis.taskfit.TaskFitAssessmentStage.Input fitInput(UUID task,UUID evidence,a509.sai42.analysis.eligibility.JudgmentStatus summary) {
        var rules=new a509.sai42.analysis.rules.AnalysisRules("v1","c".repeat(64),new java.math.BigDecimal("0.5"),new java.math.BigDecimal("0.7"),new java.math.BigDecimal("0.4"),
            Map.of("DIRECT",java.math.BigDecimal.ONE,"PARTIAL",new java.math.BigDecimal("0.6"),"INDIRECT",new java.math.BigDecimal("0.3"),"NO_EVIDENCE",java.math.BigDecimal.ZERO));
        var matchRequest=new a509.sai42.analysis.taskfit.integration.TaskMatchClient.Request(seed.companyId(),seed.dataBasis(),seed.fixedVersions().profileRevisionId(),seed.fixedVersions().profileVersion(),
            seed.fixedVersions().noticeVersionId(),List.of(new a509.sai42.analysis.taskfit.integration.TaskMatchClient.Task(task,"검색 구축",Set.of())),
            List.of(new a509.sai42.analysis.taskfit.integration.TaskMatchClient.Project(UUID.randomUUID(),"검색 구축","설명","G2B_AWARD",Set.of(evidence))),true);
        boolean needsInput=summary==a509.sai42.analysis.eligibility.JudgmentStatus.COMPANY_INFO_REQUIRED;
        var eligibility=new a509.sai42.analysis.eligibility.EligibilityComposer.Outcome(summary,Map.of(RULE_A,summary),1,needsInput,false,java.math.BigDecimal.ZERO);
        return new a509.sai42.analysis.taskfit.TaskFitAssessmentStage.Input(matchRequest,Map.of(task,java.math.BigDecimal.ONE),eligibility,List.of(),null,rules);
    }
    @Test void companyInfoRequiredEligibilityIsPublishedWithoutOfficialScoring() {
        var info=a509.sai42.analysis.eligibility.JudgmentStatus.COMPANY_INFO_REQUIRED;
        UUID task=UUID.randomUUID(),evidence=UUID.randomUUID();
        var client=mock(a509.sai42.analysis.taskfit.integration.TaskMatchClient.class);
        when(client.match(any())).thenReturn(new a509.sai42.analysis.taskfit.integration.TaskMatchClient.Response(List.of(
            new a509.sai42.analysis.taskfit.integration.TaskMatchClient.Match(task,true,a509.sai42.analysis.taskfit.TaskRelevance.Relevance.DIRECT,null,Set.of(),Set.of(evidence),Set.of())),"tm-model","tm-prompt"));
        var run=new AnalysisExecutionService(new LlmAnalysisExecutionPipeline(bindings,assessment,new a509.sai42.analysis.taskfit.TaskFitAssessmentStage(client)),manager,finalizer,memberships);
        var held=unscored(info,false);
        when(assessment.run(request,extraction)).thenReturn(new ThreeStageAssessmentService.Result(ThreeStageAssessmentService.Status.ASSESSED,"f".repeat(64),null,false,held));
        when(bindings.taskFitInput(eq(claim),eq(draft),any())).thenReturn(fitInput(task,evidence,info));
        doAnswer(c->{assertTrue(TransactionSynchronizationManager.isActualTransactionActive());return null;}).when(bindings).persistEligibilityOnly(eq(claim),eq(draft),any());

        run.execute(claim);

        var order=inOrder(bindings,client,finalizer);
        order.verify(client).match(any());
        order.verify(bindings).persistEligibilityOnly(eq(claim),eq(draft),argThat(only->only.summary()==info
            && only.planHash().equals(held.plan().planHash()) && only.judgments().equals(Map.of(RULE_A,info))));
        order.verify(bindings).persistTaskFit(eq(claim),eq(draft),argThat(fit->fit.decision().eligibility()==info
            && fit.decision().group()==a509.sai42.analysis.taskfit.RecommendationGroupResolver.Group.CHECK_BEFORE_REVIEW));
        order.verify(finalizer).finalizeAnalysis(eq(draft.analysisId()),any(),any(),anyString());
        verify(bindings,never()).persist(any(),any(),any());verify(bindings,never()).failed(any(),any(),any());verify(bindings,never()).deferred(any(),any(),any());
    }
    AssessmentResult scopedSourceResult(String checksum) {
        return scopedSourceResult(checksum,a509.sai42.analysis.eligibility.JudgmentStatus.SOURCE_REVIEW_REQUIRED,ExtractionReview.Scope.ELIGIBILITY);
    }
    AssessmentResult scopedSourceResult(String checksum,a509.sai42.analysis.eligibility.JudgmentStatus summary,ExtractionReview.Scope scope) {
        var held=unscored(summary,false);var input=held.input();
        var context=new TreeMap<>(input.applicationContext());
        context.put("serverScopedSourceReview",CanonicalHashing.canonicalJson(new ScopedSourceReview.Constraints(checksum,
            input.officialCriteria().stream().map(ClassificationInput.OfficialCriterion::criterionId).toList(),scope==ExtractionReview.Scope.ELIGIBILITY?List.of(RULE_A):List.of(),List.of())));
        context.put("extractionReviewSchema",ExtractionReview.SCHEMA);
        context.put("extractionReview",CanonicalHashing.canonicalJson(new ExtractionReview(List.of(new ExtractionReview.Issue("bond",ExtractionReview.Reason.SOURCE_CONFLICT,
            scope,List.of(scope==ExtractionReview.Scope.ELIGIBILITY?"elig-a":"crit-q"),"원문 기준 충돌",List.of(new DocumentExtractionResponse.Citation(UUID.randomUUID(),1,"조건","원문")))),List.of())));
        var scoped=new ClassificationInput(input.classificationRequestId(),input.analysisId(),input.inputHash(),input.companyId(),input.dataBasis(),context,input.fixedVersions(),
            input.criteriaCatalogVersion(),input.classificationPolicyVersion(),input.promptVersion(),input.criteriaCatalog(),input.eligibilityRules(),input.officialCriteria(),input.tasks(),input.company(),input.allowedEvidence(),input.evidenceSelection(),input.inputCoverage());
        var p=held.plan();var deferred=input.officialCriteria().stream().map(c->new ScoringPlan.DeferredItem(c.criterionId().toString(),ScoringPlan.DeferredKind.OFFICIAL,"SOURCE_REVIEW_REQUIRED:EXTRACTION_SCOPE")).toList();
        var plan=new ScoringPlan(p.planId(),p.planVersion(),null,p.analysisId(),p.inputHash(),p.classificationRequestId(),p.fixedVersions(),p.manifestChecksum(),p.rubricVersion(),p.eligibility(),List.of(),List.of(),deferred,ScoringPlan.PlanStatus.BLOCKED).sealed();
        return new AssessmentResult(held.outcome(),held.manifestChecksum(),scoped,held.classification(),held.planReused(),plan,null,held.artifacts());
    }
    @Test void satisfiedEligibilityIsAcceptedOnlyForExplicitScopedUnscoredEnvelope() {
        var satisfied=a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED;
        assertDoesNotThrow(()->new LlmAnalysisExecutionPipeline.EligibilityOnly(draft.analysisId(),draft.inputHash(),UUID.randomUUID(),"f".repeat(64),satisfied,Map.of(RULE_A,satisfied),Map.of(),List.of(),true));
        assertThrows(IllegalArgumentException.class,()->new LlmAnalysisExecutionPipeline.EligibilityOnly(draft.analysisId(),draft.inputHash(),UUID.randomUUID(),"f".repeat(64),satisfied,Map.of(RULE_A,satisfied),Map.of(),List.of(),false));
    }
    @Test void officialFormulaConflictWithSatisfiedEligibilityPersistsScopedUnscoredTaskResult() {
        var satisfied=a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED;
        UUID task=UUID.randomUUID(),evidence=UUID.randomUUID();var client=mock(a509.sai42.analysis.taskfit.integration.TaskMatchClient.class);
        when(client.match(any())).thenReturn(new a509.sai42.analysis.taskfit.integration.TaskMatchClient.Response(List.of(
            new a509.sai42.analysis.taskfit.integration.TaskMatchClient.Match(task,true,a509.sai42.analysis.taskfit.TaskRelevance.Relevance.DIRECT,null,Set.of(),Set.of(evidence),Set.of())),"tm-model","tm-prompt"));
        var held=scopedSourceResult("f".repeat(64),satisfied,ExtractionReview.Scope.OFFICIAL_SCORING);
        when(assessment.run(request,extraction)).thenReturn(new ThreeStageAssessmentService.Result(ThreeStageAssessmentService.Status.ASSESSED,"f".repeat(64),null,false,held));
        when(bindings.taskFitInput(eq(claim),eq(draft),any())).thenReturn(fitInput(task,evidence,satisfied));
        new AnalysisExecutionService(new LlmAnalysisExecutionPipeline(bindings,assessment,new a509.sai42.analysis.taskfit.TaskFitAssessmentStage(client)),manager,finalizer,memberships).execute(claim);
        verify(bindings).persistEligibilityOnly(eq(claim),eq(draft),argThat(e->e.summary()==satisfied&&e.scopedSourceReview()));
        verify(bindings).persistTaskFit(eq(claim),eq(draft),any());verify(finalizer).finalizeAnalysis(eq(draft.analysisId()),any(),any(),anyString());
        verify(bindings,never()).failed(any(),any(),any());verify(bindings,never()).deferred(any(),any(),any());
    }
    @Test void scopedEligibilityReviewContinuesTaskComparisonAndSavesUnscoredResult() {
        var source=a509.sai42.analysis.eligibility.JudgmentStatus.SOURCE_REVIEW_REQUIRED;
        UUID task=UUID.randomUUID(),evidence=UUID.randomUUID();var client=mock(a509.sai42.analysis.taskfit.integration.TaskMatchClient.class);
        when(client.match(any())).thenReturn(new a509.sai42.analysis.taskfit.integration.TaskMatchClient.Response(List.of(
            new a509.sai42.analysis.taskfit.integration.TaskMatchClient.Match(task,true,a509.sai42.analysis.taskfit.TaskRelevance.Relevance.DIRECT,null,Set.of(),Set.of(evidence),Set.of())),"tm-model","tm-prompt"));
        var held=scopedSourceResult("f".repeat(64));
        when(assessment.run(request,extraction)).thenReturn(new ThreeStageAssessmentService.Result(ThreeStageAssessmentService.Status.ASSESSED,"f".repeat(64),null,false,held));
        when(bindings.taskFitInput(eq(claim),eq(draft),any())).thenReturn(fitInput(task,evidence,source));
        new AnalysisExecutionService(new LlmAnalysisExecutionPipeline(bindings,assessment,new a509.sai42.analysis.taskfit.TaskFitAssessmentStage(client)),manager,finalizer,memberships).execute(claim);
        verify(client).match(any());verify(bindings).persistEligibilityOnly(eq(claim),eq(draft),argThat(e->e.summary()==source));
        verify(bindings).persistTaskFit(eq(claim),eq(draft),any());verify(finalizer).finalizeAnalysis(eq(draft.analysisId()),any(),any(),anyString());
        verify(bindings,never()).failed(any(),any(),any());
    }
    @Test void scopedResultFromAnotherExtractionCannotOpenTaskComparison() {
        var client=mock(a509.sai42.analysis.taskfit.integration.TaskMatchClient.class);
        when(assessment.run(request,extraction)).thenReturn(new ThreeStageAssessmentService.Result(ThreeStageAssessmentService.Status.ASSESSED,"f".repeat(64),null,false,scopedSourceResult("a".repeat(64))));
        new AnalysisExecutionService(new LlmAnalysisExecutionPipeline(bindings,assessment,new a509.sai42.analysis.taskfit.TaskFitAssessmentStage(client)),manager,finalizer,memberships).execute(claim);
        verify(bindings).deferred(eq(claim),eq(AnalysisExecutionPipeline.Stage.INFER),any());verifyNoInteractions(client,finalizer);
    }
    @Test void sourceReviewOrMissingTaskFitStageStillHoldsInsteadOfPublishingEligibilityOnly() {
        var client=mock(a509.sai42.analysis.taskfit.integration.TaskMatchClient.class);
        var staged=new AnalysisExecutionService(new LlmAnalysisExecutionPipeline(bindings,assessment,new a509.sai42.analysis.taskfit.TaskFitAssessmentStage(client)),manager,finalizer,memberships);
        // 원문 확인 필요(요약 또는 reviewRequired)는 보류
        for(var result:List.of(unscored(a509.sai42.analysis.eligibility.JudgmentStatus.SOURCE_REVIEW_REQUIRED,false),
                               unscored(a509.sai42.analysis.eligibility.JudgmentStatus.COMPANY_INFO_REQUIRED,true))) {
            when(assessment.run(request,extraction)).thenReturn(new ThreeStageAssessmentService.Result(ThreeStageAssessmentService.Status.ASSESSED,"f".repeat(64),null,false,result));
            staged.execute(claim);
        }
        // 과업 적합도 단계가 없는 파이프라인은 지금처럼 보류
        when(assessment.run(request,extraction)).thenReturn(new ThreeStageAssessmentService.Result(ThreeStageAssessmentService.Status.ASSESSED,"f".repeat(64),null,false,
            unscored(a509.sai42.analysis.eligibility.JudgmentStatus.COMPANY_INFO_REQUIRED,false)));
        execution.execute(claim);

        verify(bindings,times(3)).deferred(eq(claim),eq(AnalysisExecutionPipeline.Stage.INFER),any());
        verify(bindings,never()).persistEligibilityOnly(any(),any(),any());verify(bindings,never()).persistTaskFit(any(),any(),any());
        verify(bindings,never()).taskFitInput(any(),any(),any());verifyNoInteractions(client,finalizer);
    }
    @Test void structuredExclusionCanOverrideThePlanSummaryWithoutCallingTaskMatch() {
        var info=a509.sai42.analysis.eligibility.JudgmentStatus.COMPANY_INFO_REQUIRED;
        var restricted=a509.sai42.analysis.eligibility.JudgmentStatus.PARTICIPATION_RESTRICTED;
        UUID task=UUID.randomUUID(),evidence=UUID.randomUUID();
        var client=mock(a509.sai42.analysis.taskfit.integration.TaskMatchClient.class);
        var run=new AnalysisExecutionService(new LlmAnalysisExecutionPipeline(bindings,assessment,new a509.sai42.analysis.taskfit.TaskFitAssessmentStage(client)),manager,finalizer,memberships);
        when(assessment.run(request,extraction)).thenReturn(new ThreeStageAssessmentService.Result(ThreeStageAssessmentService.Status.ASSESSED,"f".repeat(64),null,false,unscored(info,false)));
        var input=fitInput(task,evidence,info);
        when(bindings.taskFitInput(eq(claim),eq(draft),any())).thenReturn(new a509.sai42.analysis.taskfit.TaskFitAssessmentStage.Input(
            input.request(),input.weights(),input.eligibility(),List.of(a509.sai42.analysis.eligibility.FilterResultJudge.Status.EXCLUDED),input.deadline(),input.rules()));
        run.execute(claim);
        verify(bindings).persistEligibilityOnly(eq(claim),eq(draft),argThat(only->only.summary()==info && only.summaryAfterFilters()==restricted));
        verify(bindings).persistTaskFit(eq(claim),eq(draft),argThat(fit->fit.decision().eligibility()==restricted));
        verify(finalizer).finalizeAnalysis(eq(draft.analysisId()),any(),any(),anyString());
        verify(bindings,never()).failed(any(),any(),any());verifyNoInteractions(client);
    }
    @Test void eligibilityOnlyResultMustAgreeWithTheTaskFitEligibility() {
        UUID task=UUID.randomUUID(),evidence=UUID.randomUUID();
        var client=mock(a509.sai42.analysis.taskfit.integration.TaskMatchClient.class);
        var run=new AnalysisExecutionService(new LlmAnalysisExecutionPipeline(bindings,assessment,new a509.sai42.analysis.taskfit.TaskFitAssessmentStage(client)),manager,finalizer,memberships);
        when(assessment.run(request,extraction)).thenReturn(new ThreeStageAssessmentService.Result(ThreeStageAssessmentService.Status.ASSESSED,"f".repeat(64),null,false,
            unscored(a509.sai42.analysis.eligibility.JudgmentStatus.COMPANY_INFO_REQUIRED,false)));
        when(bindings.taskFitInput(eq(claim),eq(draft),any())).thenReturn(fitInput(task,evidence,a509.sai42.analysis.eligibility.JudgmentStatus.ACTION_REQUIRED));
        run.execute(claim);
        verify(bindings).failed(eq(claim),eq(AnalysisExecutionPipeline.Stage.INFER),argThat(e->e instanceof AssessmentFailure f && f.kind()==AssessmentFailure.Kind.VALIDATION));
        verifyNoInteractions(client,finalizer);
    }

    @Test void sourceReviewExceptionRequiresTheProvenEmptyPathAndCompleteInput() {
        var source=a509.sai42.analysis.eligibility.JudgmentStatus.SOURCE_REVIEW_REQUIRED;
        var empty=service(new ScriptedGateway(judgments()),new InMemoryPlans(),new InMemoryExecutions(),new InMemoryArtifacts())
            .assessWithoutModel(request(noCriteriaSeed(),manifest()),Map.of());
        var p=empty.plan();
        var plan=new ScoringPlan(p.planId(),p.planVersion(),null,p.analysisId(),p.inputHash(),p.classificationRequestId(),p.fixedVersions(),
            p.manifestChecksum(),p.rubricVersion(),new ScoringPlan.Eligibility(source,Map.of(RULE_A,source),true),
            p.officialItems(),p.bonusItems(),p.deferredItems(),p.status()).sealed();
        var candidate=new AssessmentResult(AssessmentResult.Outcome.REVIEW_REQUIRED,empty.manifestChecksum(),empty.input(),null,false,plan,null,List.of());
        var client=mock(a509.sai42.analysis.taskfit.integration.TaskMatchClient.class);
        var staged=new AnalysisExecutionService(new LlmAnalysisExecutionPipeline(bindings,assessment,new a509.sai42.analysis.taskfit.TaskFitAssessmentStage(client)),manager,finalizer,memberships);
        // 항목만 비어 있을 뿐 추출 없는 승인 경로를 거치지 않은 결과는 보류한다.
        when(assessment.run(request,extraction)).thenReturn(new ThreeStageAssessmentService.Result(ThreeStageAssessmentService.Status.ASSESSED,"f".repeat(64),null,false,candidate));
        staged.execute(claim);
        // 추출 없는 경로라고 해도 실제 공식 항목이 남아 있으면 허용하지 않는다.
        when(assessment.runWithoutExtraction(eq(request),any())).thenReturn(Optional.of(new ThreeStageAssessmentService.Result(
            ThreeStageAssessmentService.Status.ASSESSED,"f".repeat(64),null,false,unscored(source,true))));
        staged.execute(claim);
        // 미처리 입력은 빈 기준·원문확인 예외로 우회하지 않는다.
        var incomplete=empty.input().withEvidence(empty.input().allowedEvidence(),empty.input().evidenceSelection(),
            List.of(new CoverageNote(CoverageNote.Kind.UNPROCESSED,"document","PARSING_FAILED",1)));
        var held=new AssessmentResult(AssessmentResult.Outcome.REVIEW_REQUIRED,empty.manifestChecksum(),incomplete,null,false,plan,null,List.of());
        when(assessment.runWithoutExtraction(eq(request),any())).thenReturn(Optional.of(new ThreeStageAssessmentService.Result(
            ThreeStageAssessmentService.Status.ASSESSED,"f".repeat(64),null,false,held)));
        staged.execute(claim);
        verify(bindings,times(3)).deferred(eq(claim),eq(AnalysisExecutionPipeline.Stage.INFER),any());
        verify(bindings,never()).persistEligibilityOnly(any(),any(),any());
        verify(bindings,never()).taskFitInput(any(),any(),any());
        verifyNoInteractions(client,finalizer);
    }
    static final class RecordingTransactions extends AbstractPlatformTransactionManager {
        int commits,rollbacks;
        @Override protected Object doGetTransaction() { return new Object(); }
        @Override protected void doBegin(Object tx,TransactionDefinition definition) {}
        @Override protected void doCommit(DefaultTransactionStatus status) { commits++; }
        @Override protected void doRollback(DefaultTransactionStatus status) { rollbacks++; }
    }

    /** FE 11-10 요청 4번: 자격 전용 결과는 충족 판정의 기업 근거(056 ID)만 싣는다. 다른 판정에 근거를 붙이면 거절한다. */
    @Test void eligibilityOnlyCarriesEvidenceOnlyForSatisfiedJudgments() {
        var satisfied=a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED;
        var info=a509.sai42.analysis.eligibility.JudgmentStatus.COMPANY_INFO_REQUIRED;
        UUID ruleA=UUID.randomUUID(),ruleB=UUID.randomUUID(),e1=UUID.randomUUID(),e2=UUID.randomUUID();
        Map<UUID,a509.sai42.analysis.eligibility.JudgmentStatus> judgments=new java.util.HashMap<>();
        judgments.put(ruleA,satisfied); judgments.put(ruleB,info);
        var only=new LlmAnalysisExecutionPipeline.EligibilityOnly(UUID.randomUUID(),"a".repeat(64),UUID.randomUUID(),"b".repeat(64),info,judgments,
            Map.of(ruleA,Set.of(e1,e2)));
        assertEquals(Set.of(e1,e2),only.supportingEvidence().get(ruleA));
        // 직렬화해 저장 TX로 넘겨도 근거가 그대로다
        var json=new tools.jackson.databind.json.JsonMapper();
        var copy=json.readValue(json.writeValueAsString(only),LlmAnalysisExecutionPipeline.EligibilityOnly.class);
        assertEquals(only,copy);
        assertTrue(new LlmAnalysisExecutionPipeline.EligibilityOnly(only.analysisId(),only.inputHash(),only.planId(),only.planHash(),info,judgments)
            .supportingEvidence().isEmpty());
        assertThrows(IllegalArgumentException.class,()->new LlmAnalysisExecutionPipeline.EligibilityOnly(only.analysisId(),only.inputHash(),
            only.planId(),only.planHash(),info,judgments,Map.of(ruleB,Set.of(e1))));
    }
    /** A안(11-10): 계획을 재사용한 실행(분류 응답 없음)도 계획에 봉인된 충족 근거를 쓴다. 봉인이 없으면 분류 응답에서 읽고, 재사용이면 비어 있다. */
    @Test void planReuseReadsSatisfiedEvidenceSealedInThePlan() {
        var satisfied=a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED;
        var p=scored.plan(); UUID e1=UUID.randomUUID(),e2=UUID.randomUUID();
        var eligibility=new ScoringPlan.Eligibility(satisfied,Map.of(RULE_A,satisfied),false,Map.of(RULE_A,List.of(e2,e1)));
        var plan=new ScoringPlan(p.planId(),p.planVersion(),null,p.analysisId(),p.inputHash(),p.classificationRequestId(),p.fixedVersions(),
            p.manifestChecksum(),p.rubricVersion(),eligibility,p.officialItems(),p.bonusItems(),p.deferredItems(),p.status()).sealed();
        var reused=new AssessmentResult(scored.outcome(),scored.manifestChecksum(),scored.input(),null,true,plan,scored.scoring(),scored.artifacts());
        assertEquals(Map.of(RULE_A,Set.of(e1,e2)),LlmAnalysisExecutionPipeline.classifiedEvidence(reused));
        var legacy=new ScoringPlan(p.planId(),p.planVersion(),null,p.analysisId(),p.inputHash(),p.classificationRequestId(),p.fixedVersions(),
            p.manifestChecksum(),p.rubricVersion(),new ScoringPlan.Eligibility(satisfied,Map.of(RULE_A,satisfied),false),p.officialItems(),p.bonusItems(),p.deferredItems(),p.status()).sealed();
        assertTrue(LlmAnalysisExecutionPipeline.classifiedEvidence(new AssessmentResult(scored.outcome(),scored.manifestChecksum(),scored.input(),null,true,
            legacy,scored.scoring(),scored.artifacts())).isEmpty());
    }

}

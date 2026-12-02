package a509.sai42.analysis.llm.application;

import java.net.URI;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import a509.sai42.analysis.input.*;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.analysis.llm.config.AssessmentPromptRegistry;
import a509.sai42.analysis.llm.persistence.*;
import a509.sai42.company.api.*;
import a509.sai42.common.idempotency.RequestHasher;
import static a509.sai42.analysis.llm.AssessmentFixtures.*;
import static a509.sai42.analysis.llm.api.DocumentExtractionResponse.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ThreeStageAssessmentServiceTest {
    static final UUID BUNDLE=UUID.randomUUID();
    @Test void adoptedFactsReachClassificationAndScoringWithoutCallingExtractionOrCandidateMatching() {
        var source=seed.fixedVersions();
        var versions=new ClassificationInput.FixedVersions(source.profileRevisionId(),source.profileVersion(),source.profileHash(),source.noticeVersionId(),source.noticeVersionNo(),"1",source.noticeInputHash(),source.structureVersion(),source.canonicalHash());
        var official=List.of(seed.officialCriteria().getFirst(),new ClassificationInput.OfficialCriterion(CRIT_P,null,"입찰 가격",new BigDecimal("80"),"점","PRICE",List.of()));
        var fixed=new ClassificationInput(seed.classificationRequestId(),seed.analysisId(),seed.inputHash(),seed.companyId(),seed.dataBasis(),seed.applicationContext(),versions,
            seed.criteriaCatalogVersion(),seed.classificationPolicyVersion(),seed.promptVersion(),seed.criteriaCatalog(),seed.eligibilityRules(),official,seed.tasks(),seed.company(),seed.allowedEvidence(),seed.evidenceSelection(),seed.inputCoverage());
        var policy=new OfficialScoringPolicy(Map.of(CRIT_Q,new OfficialScoringPolicy.Criterion(OfficialScoringPolicy.Kind.QUALITATIVE,new BigDecimal("8")),CRIT_P,new OfficialScoringPolicy.Criterion(OfficialScoringPolicy.Kind.QUANTITATIVE,null)));
        var accepted=new NoticeExtractionApproval.Approved("d".repeat(64),fixed,Map.of(),Map.of(CRIT_Q,"QUALITATIVE",CRIT_P,"PRICE"),judgments(),a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED,policy);
        var prompt=new AssessmentPromptRegistry().require(NoticeMethodEnrichment.PROMPT);
        var manifest=new ThreeStageAssessmentManifest(new AssessmentExecutionManifest.ProviderStage("GMS",MODEL,prompt.name(),prompt.checksum(),prompt.responseSchemaVersion()),config.assessment(),PersonnelCountSelector.VERSION);
        var original=request();var adoptedRequest=new ThreeStageAssessmentService.Request(original.analysisId(),original.companyId(),original.dataBasis(),original.profileRevisionId(),original.profileVersion(),original.noticeVersionId(),original.extractionRequestId(),original.scoringRequestId(),manifest,BUNDLE,1);
        var result=service.runAdopted(adoptedRequest,accepted,null);
        assertEquals(ThreeStageAssessmentService.Status.ASSESSED,result.status());assertEquals(AssessmentResult.Outcome.SCORED,result.assessment().outcome());
        assertEquals(fixed.officialCriteria(),result.assessment().input().officialCriteria());assertEquals(fixed.tasks(),result.assessment().input().tasks());
        verify(provider,never()).extract(any());verifyNoInteractions(approval);verify(docs,never()).findFixedDocuments(any(),any(),anyLong());
        assertEquals(AssessmentFailure.Stage.CLASSIFICATION,gateway.calls.getFirst().stage());
        assertTrue(gateway.calls.stream().noneMatch(c->c.stage()==AssessmentFailure.Stage.EXTRACTION));
        // This fixture has no scorable selected evidence after profile projection; preserve the existing no-call scoring result.
        assertNotNull(result.assessment().scoringPolicy());
    }
    @Test void directThreeStageInsideTransactionStopsBeforeInputOrClaim() {
        org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThrows(AssessmentFailure.class,()->service.run(request()));
            verify(company,never()).assemble(any(),any(),any(),anyLong());
            verify(repository,never()).claim(any(),any(),any());verify(provider,never()).extract(any());
            assertTrue(gateway.calls.isEmpty());
        } finally { org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(false); }
    }
    final ClassificationInput seed=seed();final UUID extractionId=UUID.randomUUID(),docId=UUID.randomUUID();
    CompanyAnalysisInputAssembler company=mock(CompanyAnalysisInputAssembler.class);
    NoticeAssessmentDocumentSource docs=mock(NoticeAssessmentDocumentSource.class);
    DocumentExtractionProvider provider=mock(DocumentExtractionProvider.class);
    DocumentExtractionRepository repository=mock(DocumentExtractionRepository.class);
    NoticeExtractionApproval approval=mock(NoticeExtractionApproval.class);
    final InMemoryPlans plans=new InMemoryPlans();final InMemoryExecutions executions=new InMemoryExecutions();final InMemoryArtifacts artifacts=new InMemoryArtifacts();
    final ScriptedGateway gateway=new ScriptedGateway(judgments());
    final Instant at=Instant.parse("2026-11-03T00:00:00Z");
    ThreeStageAssessmentService service;CompanyAnalysisInputAssembler.Input frozen;DocumentExtractionResponse extraction;
    ThreeStageAssessmentManifest config;
    /** Stage-1 candidate IDs → the BE2-approved fixed IDs the seed already knows (rules) or that stage 2 must use (criteria, task). */
    static final Map<String,UUID> CANDIDATE_IDS=Map.of("elig-a",RULE_A,"elig-b",RULE_B,"crit-q",CRIT_Q,"crit-p",CRIT_P,"task-1",TASK);
    ThreeStageAssessmentServiceTest() {
        var versions=seed.fixedVersions();var profile=new CompanyProfileSnapshot(COMPANY,seed.dataBasis(),versions.profileRevisionId(),versions.profileVersion(),versions.profileHash(),at,List.of(),List.of());
        Set<UUID> evidence=new HashSet<>();seed.allowedEvidence().stream().filter(e->e.ref().domain()==EvidenceDomain.COMPANY).forEach(e->evidence.add(e.ref().evidenceId()));
        frozen=new CompanyAnalysisInputAssembler.Input(profile,new PerformanceSnapshot(COMPANY,seed.dataBasis(),versions.profileRevisionId(),versions.profileVersion(),at,List.of(),List.of()),evidence);
        when(company.usableEvidence(COMPANY,seed.dataBasis(),versions.profileRevisionId(),evidence)).thenReturn(evidence);
        when(company.assemble(COMPANY,seed.dataBasis(),versions.profileRevisionId(),versions.profileVersion())).thenReturn(frozen);
        var document=new AssessmentDocument(docId,versions.noticeVersionId(),"RFP","a".repeat(64),10,"application/pdf",URI.create("https://bucket.test/file"),at.plusSeconds(300));
        when(docs.findFixedDocuments(versions.noticeVersionId(),BUNDLE,1)).thenReturn(List.of(document));
        var prompt=new AssessmentPromptRegistry().require("extraction-v4");
        var stage=new AssessmentExecutionManifest.ProviderStage("GMS",MODEL,prompt.name(),prompt.checksum(),prompt.responseSchemaVersion());
        config=new ThreeStageAssessmentManifest(stage,manifest(),PersonnelCountSelector.VERSION);
        when(provider.configuration()).thenReturn(stage);when(repository.findValidated(any(),any())).thenReturn(Optional.empty());when(repository.claim(any(),any(),any())).thenReturn(true);
        when(provider.extract(any())).thenAnswer(call->{
            DocumentExtractionInput in=call.getArgument(0);
            extraction=new DocumentExtractionResponse(in.requestId(),in.documentManifestHash(),List.of(new DocumentRead(docId,ReadStatus.COMPLETE,null)),
                List.of(candidate("elig-a",Kind.ELIGIBILITY,"유사 실적",null,"최근 3년 유사 실적 1건 이상"),
                    candidate("elig-b",Kind.ELIGIBILITY,"지역 제한",null,"지역 제한 없음"),
                    candidate("crit-q",Kind.OFFICIAL_QUALITATIVE,"유사 사업 수행 실적",new BigDecimal("20"),"최근 3년 이내 유사 사업 수행 실적 3억원 이상"),
                    candidate("crit-p",Kind.OFFICIAL_QUANTITATIVE,"입찰 가격",new BigDecimal("80"),"가격 점수 = 최저가/입찰가 × 80"),
                    candidate("task-1",Kind.TASK,"검색 과업",null,"검색 구축")),
                List.of("p1-9 읽음"),List.of());
            return new DocumentExtractionProvider.Outcome(extraction,"exact request",RequestHasher.sha256("exact request"),"provider envelope","content","provider-request",MODEL,"extraction-v4");
        });
        when(approval.findApproved(any(),any())).thenAnswer(call->Optional.of(approved(call.getArgument(1),a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED)));
        service=new ThreeStageAssessmentService(company,docs,provider,new DocumentExtractionResponseValidator(),repository,artifacts,approval,
            service(gateway,plans,executions,artifacts));
    }
    Candidate candidate(String id,Kind kind,String title,BigDecimal points,String quote) {
        String method=kind==Kind.OFFICIAL_QUANTITATIVE?"최저가 비율":kind==Kind.OFFICIAL_QUALITATIVE?"정성 평가":null;
        return new Candidate(id,null,kind,title,title+" 상세",points,points==null?null:"점",method,List.of(new Citation(docId,1,"table 1",quote)));
    }
    NoticeExtractionApproval.Approved approved(DocumentExtractionResponse response,a509.sai42.analysis.eligibility.JudgmentStatus summary) {
        var policy=new OfficialScoringPolicy(Map.of(
            CRIT_Q,new OfficialScoringPolicy.Criterion(OfficialScoringPolicy.Kind.QUALITATIVE,new BigDecimal("8")),
            CRIT_P,new OfficialScoringPolicy.Criterion(OfficialScoringPolicy.Kind.QUANTITATIVE,null)));
        return new NoticeExtractionApproval.Approved(response.checksum(),seed,CANDIDATE_IDS,Map.of(CRIT_P,"PRICE"),judgments(),summary,policy);
    }
    ThreeStageAssessmentService.Request request() { return new ThreeStageAssessmentService.Request(ANALYSIS,COMPANY,seed.dataBasis(),seed.fixedVersions().profileRevisionId(),seed.fixedVersions().profileVersion(),seed.fixedVersions().noticeVersionId(),extractionId,SCORING_REQUEST,config,BUNDLE,1); }
    void scopedIssues(boolean eligibility,boolean task) {
        var in=new DocumentExtractionInput(extractionId,ANALYSIS,COMPANY,seed.dataBasis(),seed.fixedVersions().profileRevisionId(),seed.fixedVersions().noticeVersionId(),docs.findFixedDocuments(seed.fixedVersions().noticeVersionId(),BUNDLE,1));
        var original=provider.extract(in);var issues=new ArrayList<ExtractionReview.Issue>();
        issues.add(new ExtractionReview.Issue("average",ExtractionReview.Reason.SOURCE_CONFLICT,task?ExtractionReview.Scope.TASK_FIT:ExtractionReview.Scope.OFFICIAL_SCORING,
            List.of(task?"task-1":"crit-q"),"공고 문서 간 평균 방식 충돌",extraction.candidates().get(task?4:2).citations()));
        if(eligibility)issues.add(new ExtractionReview.Issue("bond",ExtractionReview.Reason.SOURCE_CONFLICT,ExtractionReview.Scope.ELIGIBILITY,List.of("elig-a"),"보증금 기준 불명",extraction.candidates().getFirst().citations()));
        var scoped=new DocumentExtractionResponse(extraction.requestId(),extraction.documentManifestHash(),extraction.documents(),extraction.candidates(),extraction.extractionCoverage(),List.of(),new ExtractionReview(issues,List.of()));
        var prompt=new AssessmentPromptRegistry().require("extraction-v6");var stage=new AssessmentExecutionManifest.ProviderStage("GMS",MODEL,prompt.name(),prompt.checksum(),prompt.responseSchemaVersion());
        config=new ThreeStageAssessmentManifest(stage,manifest(),PersonnelCountSelector.VERSION);when(provider.configuration()).thenReturn(stage);
        doReturn(new DocumentExtractionProvider.Outcome(scoped,original.exactRequest(),original.requestSha256(),original.providerEnvelope(),original.content(),original.providerRequestId(),original.modelVersion(),prompt.name())).when(provider).extract(any());
    }
    @Test void scoringConflictDefersOfficialCalculationWithoutApplyingQualitativeFloorOrCallingScorer() {
        scopedIssues(false,false);
        var result=service.run(request());assertEquals(ThreeStageAssessmentService.Status.ASSESSED,result.status());
        assertEquals(AssessmentResult.Outcome.SCORED,result.assessment().outcome());
        assertTrue(result.assessment().scoring().officialScores().values().stream().allMatch(s->s.score()==null&&s.status()==ScoringResponse.EvaluationStatus.NOT_EVALUABLE));
        assertEquals(2,result.assessment().plan().deferredItems().stream().filter(d->d.kind()==ScoringPlan.DeferredKind.OFFICIAL).count());
        assertEquals(1,gateway.calls.size());assertEquals(AssessmentFailure.Stage.CLASSIFICATION,gateway.calls.getFirst().stage());
        assertEquals(a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED,result.assessment().plan().eligibility().summary());
    }
    @Test void eligibilityConflictPreservesOnlyAffectedRuleAndAllowsIndependentTaskResultAfterApproval() {
        scopedIssues(true,false);var judgments=new LinkedHashMap<>(judgments());judgments.put(RULE_A,a509.sai42.analysis.eligibility.JudgmentStatus.SOURCE_REVIEW_REQUIRED);
        gateway.overrides.put(AssessmentFailure.Stage.CLASSIFICATION,call->ScriptedGateway.completion(call,classificationAnswer(data(call.userPrompt()),judgments),MODEL));
        var result=service.run(request());assertEquals(ThreeStageAssessmentService.Status.ASSESSED,result.status());
        assertEquals(AssessmentResult.Outcome.REVIEW_REQUIRED,result.assessment().outcome());
        assertEquals(judgments,result.assessment().plan().eligibility().judgments());
        assertTrue(ScopedSourceReview.permitsPartialTaskResult(result.assessment().input()));
        assertFalse(result.assessment().plan().eligibility().reviewRequired());assertEquals(1,gateway.calls.size());
        assertEquals(1,result.assessment().input().tasks().size());
    }
    @Test void scopedReviewDoesNotBypassMissingAdoptionOrTaskSourceConflict() {
        scopedIssues(false,true);assertEquals(ThreeStageAssessmentService.Status.REVIEW_REQUIRED,service.run(request()).status());assertTrue(gateway.calls.isEmpty());
        doReturn(Optional.empty()).when(approval).findApproved(any(),any());
        assertEquals(ThreeStageAssessmentService.Status.REVIEW_REQUIRED,service.run(request()).status());assertTrue(gateway.calls.isEmpty());
    }
    @Test void normalExtractionNotesContinueThroughApprovedAssessmentAndRemainInInput() {
        var original=provider.extract(new DocumentExtractionInput(extractionId,ANALYSIS,COMPANY,seed.dataBasis(),seed.fixedVersions().profileRevisionId(),seed.fixedVersions().noticeVersionId(),docs.findFixedDocuments(seed.fixedVersions().noticeVersionId(),BUNDLE,1)));
        var note=new ExtractionReview.ProcessingNote(ExtractionReview.NoteCode.EXAMPLE_NOT_A_CRITERION,"예시는 별도 평가 항목으로 만들지 않음",extraction.candidates().getFirst().citations());
        var scoped=new DocumentExtractionResponse(extraction.requestId(),extraction.documentManifestHash(),extraction.documents(),extraction.candidates(),extraction.extractionCoverage(),List.of(),new ExtractionReview(List.of(),List.of(note)));
        var prompt=new AssessmentPromptRegistry().require("extraction-v6");
        var stage=new AssessmentExecutionManifest.ProviderStage("GMS",MODEL,prompt.name(),prompt.checksum(),prompt.responseSchemaVersion());
        config=new ThreeStageAssessmentManifest(stage,manifest(),PersonnelCountSelector.VERSION);when(provider.configuration()).thenReturn(stage);
        doReturn(new DocumentExtractionProvider.Outcome(scoped,original.exactRequest(),original.requestSha256(),original.providerEnvelope(),original.content(),original.providerRequestId(),original.modelVersion(),prompt.name())).when(provider).extract(any());
        var result=service.run(request());
        assertEquals(ThreeStageAssessmentService.Status.ASSESSED,result.status());
        assertTrue(result.assessment().input().applicationContext().get("extractionReview").contains("EXAMPLE_NOT_A_CRITERION"));
        verify(approval).findApproved(any(),eq(scoped));
    }
    @Test void reusesPlanForIdenticalApprovalButReclassifiesAfterCitationMappingChanges() {
        var original = service.run(request()).assessment();
        assertFalse(original.planReused());
        assertTrue(service.run(request()).assessment().planReused());
        gateway.calls.clear();

        var span = new NoticeExtractionCandidateMappingSource.CitationSpan(docId,1,"table 1",UUID.randomUUID(),0);
        doAnswer(call -> {
            var base = approved(call.getArgument(1),a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED);
            return Optional.of(new NoticeExtractionApproval.Approved(base.extractionChecksum(),base.fixedInput(),
                base.candidateIds(),base.methods(),base.judgments(),base.eligibilitySummary(),base.scoringPolicy(),
                Map.of("task-1",List.of(span))));
        }).when(approval).findApproved(any(),any());

        var changed = service.run(request()).assessment();
        assertFalse(changed.planReused());
        assertEquals(original.input().inputHash(),changed.input().inputHash());
        assertNotEquals(original.plan().manifestChecksum(),changed.plan().manifestChecksum());
        assertEquals(AssessmentFailure.Stage.CLASSIFICATION,gateway.calls.getFirst().stage());
    }
    @Test void newAdoptionGenerationRefusesTheStoredPlanEvenWithTheSameInputHash() {
        var original = service.run(request()).assessment();
        assertTrue(service.run(request()).assessment().planReused());
        gateway.calls.clear();

        // 같은 공고 버전·같은 입력 해시라도 채택 세대가 바뀌면 후속 manifest가 달라져 이전 계획을 재사용하지 않는다
        var v = seed.fixedVersions();
        var regenerated = new ClassificationInput(seed.classificationRequestId(),seed.analysisId(),seed.inputHash(),seed.companyId(),
            seed.dataBasis(),seed.applicationContext(),new ClassificationInput.FixedVersions(v.profileRevisionId(),v.profileVersion(),
                v.profileHash(),v.noticeVersionId(),v.noticeVersionNo(),v.adoptionGeneration()+"-next",v.noticeInputHash(),
                v.structureVersion(),v.canonicalHash()),
            seed.criteriaCatalogVersion(),seed.classificationPolicyVersion(),seed.promptVersion(),seed.criteriaCatalog(),
            seed.eligibilityRules(),seed.officialCriteria(),seed.tasks(),seed.company(),seed.allowedEvidence(),seed.evidenceSelection(),
            seed.inputCoverage());
        doAnswer(call -> {
            var base = approved(call.getArgument(1),a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED);
            return Optional.of(new NoticeExtractionApproval.Approved(base.extractionChecksum(),regenerated,base.candidateIds(),
                base.methods(),base.judgments(),base.eligibilitySummary(),base.scoringPolicy()));
        }).when(approval).findApproved(any(),any());

        var changed = service.run(request()).assessment();
        assertFalse(changed.planReused());
        assertEquals(original.input().inputHash(),changed.input().inputHash());
        assertNotEquals(original.plan().manifestChecksum(),changed.plan().manifestChecksum());
        assertEquals(AssessmentFailure.Stage.CLASSIFICATION,gateway.calls.getFirst().stage());
    }
    @Test void companyEvidenceThatBecameUnavailableStopsBeforeAnyPaidStageAndPlanReuse() {
        var versions = seed.fixedVersions();
        var evidence = frozen.usableEvidenceIds();
        assertFalse(evidence.isEmpty());
        assertFalse(service.run(request()).assessment().planReused());
        gateway.calls.clear();

        // 고정 프로필은 같아도 지금 사용할 수 없게 된 근거가 있으면 계획 재사용·분류·채점을 모두 열지 않는다
        when(company.usableEvidence(COMPANY,seed.dataBasis(),versions.profileRevisionId(),evidence)).thenReturn(Set.of());
        var held = service.run(request());
        assertNull(held.assessment());
        assertTrue(gateway.calls.isEmpty());

        when(company.usableEvidence(COMPANY,seed.dataBasis(),versions.profileRevisionId(),evidence)).thenReturn(evidence);
        assertTrue(service.run(request()).assessment().planReused());
    }
    @Test void recordedExtractionUsesFixedInputAndStillRequiresApproval() {
        doReturn(Optional.empty()).when(approval).findApproved(any(),any());
        var result = service.run(request(), (input, manifest) -> {
            assertEquals(extractionId,input.requestId());
            assertEquals(config,manifest);
            var response = new DocumentExtractionResponse(input.requestId(),input.documentManifestHash(),
                List.of(new DocumentRead(docId,ReadStatus.COMPLETE,null)),
                List.of(candidate("task-1",Kind.TASK,"검색 과업",null,"검색 구축")),List.of(),List.of());
            return new LedgerCallAdapter.Extraction(response,true);
        });
        assertTrue(result.extractionReused());
        assertEquals(ThreeStageAssessmentService.Status.REVIEW_REQUIRED,result.status());
        verify(approval).findApproved(any(),any());
        verifyNoInteractions(repository);
        verify(provider,never()).extract(any());
        assertTrue(artifacts.stored.isEmpty());
        assertTrue(gateway.calls.isEmpty());
    }
    @Test void evidenceBlockedAfterExtractionHoldsBeforeClassification() {
        when(company.usableEvidence(COMPANY, seed.dataBasis(), seed.fixedVersions().profileRevisionId(),
            frozen.usableEvidenceIds())).thenReturn(Set.of());
        assertEquals(ThreeStageAssessmentService.Status.REVIEW_REQUIRED, service.run(request()).status());
        assertTrue(gateway.calls.isEmpty());
    }

    @Test void appliesApprovedQualitativeMinimumWithoutSendingItForModelScoring() {
        var result=service.run(request());assertEquals(ThreeStageAssessmentService.Status.ASSESSED,result.status());
        assertFalse(result.personnel().usable());
        assertEquals(AssessmentFailure.Stage.CLASSIFICATION,gateway.calls.getFirst().stage());
        assertTrue(gateway.calls.stream().filter(call->call.stage()==AssessmentFailure.Stage.SCORING)
            .noneMatch(call->call.userPrompt().contains(CRIT_Q.toString())));
        assertEquals(0,new BigDecimal("8").compareTo(result.assessment().scoring().summary().officialScore()));
        assertEquals(1,result.assessment().scoring().summary().officialNotEvaluable());
        assertEquals(result.assessment().scoring().summary(),new AssessmentResultMapper().map(result.assessment()).summary());
        assertFalse(result.assessment().scoring().summary().publishable());verify(provider).extract(any());
    }
    @Test void stageTwoReceivesTheExtractedCriteriaAndTheFrozenCompanyNotTheSeedCriteria() {
        service.run(request());
        var data=data(gateway.calls.getFirst().userPrompt());
        // official criteria and tasks come from the stage-1 extraction under the approved IDs, with the source points and quotes
        assertEquals(Set.of(CRIT_Q.toString(),CRIT_P.toString()),ids(data.path("officialCriteria"),"criterionId"));
        var price=item(data.path("officialCriteria"),"criterionId",CRIT_P.toString());
        assertEquals(80,price.path("maxScore").asInt());assertEquals("PRICE",price.path("method").asString());
        assertTrue(price.path("detail").asString().contains("최저가"));
        assertEquals(Set.of(TASK.toString()),ids(data.path("taskCandidates").isMissingNode()?data.path("tasks"):data.path("taskCandidates"),"taskId"));
        assertEquals("검색 과업",item(data.path("tasks"),"taskId",TASK.toString()).path("purpose").asString());
        // the extracted quotes are the notice evidence the model may cite; the seed's unextracted notice evidence is gone
        var noticeTexts=new HashSet<String>();
        for(var e:data.path("allowedEvidence")) if("NOTICE".equals(e.path("ref").path("domain").asString())) noticeTexts.add(e.path("text").asString());
        assertTrue(noticeTexts.contains("가격 점수 = 최저가/입찰가 × 80"));assertTrue(noticeTexts.contains("최근 3년 유사 실적 1건 이상"));
        assertEquals(Set.of(RULE_A.toString(),RULE_B.toString()),ids(data.path("eligibilityRules"),"ruleId"));
        // the frozen company projection is the only company input, and it never reached the extraction call
        assertEquals(1,data.path("company").size());assertEquals("assessmentCompany",data.path("company").path(0).path("field").asString());
        var captured=org.mockito.ArgumentCaptor.forClass(DocumentExtractionInput.class);verify(provider).extract(captured.capture());
        assertFalse(captured.getValue().toString().contains("personnelAssessment"));
    }
    @Test void citationSpansReplaceTheDocumentIdWithThe009SpanIdAndUnmappedCitationsAreRecordedAsOmitted() {
        UUID spanA=UUID.randomUUID(),spanB=UUID.randomUUID();
        doAnswer(call->{
            var base=approved(call.getArgument(1),a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED);
            var spans=Map.of(
                "crit-p",List.of(new a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource.CitationSpan(docId,1,"table 1",spanA,0),
                                 new a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource.CitationSpan(docId,1,"table 1",spanB,1)),
                "task-1",List.of(new a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource.CitationSpan(docId,9,"elsewhere",UUID.randomUUID(),0)));
            return Optional.of(new NoticeExtractionApproval.Approved(base.extractionChecksum(),seed,base.candidateIds(),base.methods(),base.judgments(),
                base.eligibilitySummary(),base.scoringPolicy(),spans));
        }).when(approval).findApproved(any(),any());
        service.run(request());
        var data=data(gateway.calls.getFirst().userPrompt());
        Set<String> priceEvidence=new HashSet<>();
        for(var ref:item(data.path("officialCriteria"),"criterionId",CRIT_P.toString()).path("noticeEvidence")) priceEvidence.add(ref.path("evidenceId").asString());
        assertEquals(Set.of(spanA.toString(),spanB.toString()),priceEvidence);          // both overlapping spans, document id gone
        assertTrue(item(data.path("tasks"),"taskId",TASK.toString()).path("noticeEvidence").isEmpty()); // no matching span → omitted
        boolean omittedNoted=false;
        for(var note:data.path("inputCoverage")) if("NO_009_SPAN_MAPPING".equals(note.path("reason").asString()) && note.path("count").asInt()==1) omittedNoted=true;
        assertTrue(omittedNoted);
        for(var ref:item(data.path("officialCriteria"),"criterionId",CRIT_Q.toString()).path("noticeEvidence"))
            assertEquals(docId.toString(),ref.path("evidenceId").asString());                   // unmapped candidate keeps the document id
    }
    @Test void citationSpanWithoutPageMatchesByLocationOnly() {
        UUID span=UUID.randomUUID();
        doAnswer(call->{
            var base=approved(call.getArgument(1),a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED);
            var spans=Map.of("crit-p",List.of(new a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource.CitationSpan(docId,null,"table 1",span,0)));
            return Optional.of(new NoticeExtractionApproval.Approved(base.extractionChecksum(),seed,base.candidateIds(),base.methods(),base.judgments(),
                base.eligibilitySummary(),base.scoringPolicy(),spans));
        }).when(approval).findApproved(any(),any());
        service.run(request());
        var data=data(gateway.calls.getFirst().userPrompt());
        Set<String> priceEvidence=new HashSet<>();
        for(var ref:item(data.path("officialCriteria"),"criterionId",CRIT_P.toString()).path("noticeEvidence")) priceEvidence.add(ref.path("evidenceId").asString());
        assertEquals(Set.of(span.toString()),priceEvidence);
    }
    @Test void approvalMustMapEveryOfficialCriterionAndExtractedRuleOrClassificationIsNotCalled() {
        doAnswer(call->{
            var base=approved(call.getArgument(1),a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED);
            Map<String,UUID> partial=new HashMap<>(CANDIDATE_IDS);partial.remove("crit-p");
            return Optional.of(new NoticeExtractionApproval.Approved(base.extractionChecksum(),seed,partial,base.methods(),base.judgments(),base.eligibilitySummary(),base.scoringPolicy()));
        }).when(approval).findApproved(any(),any());
        assertThrows(AssessmentFailure.class,()->service.run(request()));assertTrue(gateway.calls.isEmpty());
        doAnswer(call->{
            var base=approved(call.getArgument(1),a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED);
            Map<String,UUID> foreign=new HashMap<>(CANDIDATE_IDS);foreign.put("elig-b",UUID.randomUUID());
            return Optional.of(new NoticeExtractionApproval.Approved(base.extractionChecksum(),seed,foreign,base.methods(),base.judgments(),base.eligibilitySummary(),base.scoringPolicy()));
        }).when(approval).findApproved(any(),any());
        assertThrows(AssessmentFailure.class,()->service.run(request()));assertTrue(gateway.calls.isEmpty());
    }
    /** 기준 0건: 승인이 추출 없는 값을 주면 문서도 읽지 않고 추출·분류·채점도 부르지 않은 채 빈 채점 결과(ASSESSED)를 돌려준다. */
    @Test void extractionFreeApprovalSkipsEveryPaidStageAndReturnsAnEmptyScoring() {
        var companyEvidence=seed.allowedEvidence().stream().filter(e->e.ref().domain()==EvidenceDomain.COMPANY).map(e->e.ref().evidenceId()).toList();
        var approved=new NoticeExtractionApproval.Approved(RequestHasher.sha256("none"),seed,Map.of(),Map.of(),judgments(),
            a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED,null,Map.of(),Map.of(RULE_A,Set.of(companyEvidence.getFirst())));
        when(approval.findApprovedWithoutExtraction(any())).thenReturn(Optional.of(approved));
        var result=service.runWithoutExtraction(request(),null).orElseThrow();
        assertEquals(ThreeStageAssessmentService.Status.ASSESSED,result.status()); assertFalse(result.extractionReused()); assertTrue(result.extractionTaskCitations().isEmpty());
        var assessed=result.assessment();
        assertEquals(AssessmentResult.Outcome.SCORED,assessed.outcome()); assertTrue(assessed.plan().builtWithoutModel());
        assertTrue(assessed.input().officialCriteria().isEmpty()); assertTrue(assessed.input().tasks().isEmpty());
        assertEquals(Map.of(RULE_A,List.of(companyEvidence.getFirst())),assessed.plan().eligibility().evidence());
        verify(provider,never()).extract(any()); verify(docs,never()).findFixedDocuments(any(),any(),anyLong()); verify(repository,never()).claim(any(),any(),any());
        assertTrue(gateway.calls.isEmpty()); assertEquals(1,plans.saved.size()); assertTrue(artifacts.stored.isEmpty());
        // 승인이 비면(기준이 있는 공고·미준비·묶음 변경) 이 길이 아니다: 호출자가 지금처럼 추출 경로로 간다
        when(approval.findApprovedWithoutExtraction(any())).thenReturn(Optional.empty());
        assertTrue(service.runWithoutExtraction(request(),null).isEmpty()); verify(provider,never()).extract(any());
    }
    @Test void missingBe2ApprovalStopsBeforeClassificationAndScoring() {
        doReturn(Optional.empty()).when(approval).findApproved(any(),any());
        assertEquals(ThreeStageAssessmentService.Status.REVIEW_REQUIRED,service.run(request()).status());assertTrue(gateway.calls.isEmpty());assertTrue(plans.saved.isEmpty());
    }
    @Test void restrictedEligibilityStopsBeforeScoring() {
        doAnswer(call->Optional.of(approved(call.getArgument(1),a509.sai42.analysis.eligibility.JudgmentStatus.PARTICIPATION_RESTRICTED))).when(approval).findApproved(any(),any());
        assertEquals(AssessmentResult.Outcome.PLAN_BLOCKED,service.run(request()).assessment().outcome());
        assertEquals(List.of(AssessmentFailure.Stage.CLASSIFICATION),gateway.calls.stream().map(ChatCompletionGateway.ChatRequest::stage).toList());
    }
    @Test void claimDenialAndProviderFailureNeverRetryOrFallBack() {
        when(repository.claim(any(),any(),any())).thenReturn(false);assertThrows(AssessmentFailure.class,()->service.run(request()));verify(provider,never()).extract(any());
        when(repository.claim(any(),any(),any())).thenReturn(true);doThrow(new AssessmentFailure(AssessmentFailure.Stage.EXTRACTION,AssessmentFailure.Kind.TIMEOUT,"timeout")).when(provider).extract(any());
        assertThrows(AssessmentFailure.class,()->service.run(request()));verify(repository).transition(extractionId,DocumentExtractionRepository.State.UNKNOWN,null);assertTrue(gateway.calls.isEmpty());
    }
    @Test void validatedExtractionIsReusedButApprovalStillRechecked() {
        service.run(request());var inCaptor=org.mockito.ArgumentCaptor.forClass(DocumentExtractionInput.class);verify(provider).extract(inCaptor.capture());var in=inCaptor.getValue();
        when(repository.findValidated(any(),any())).thenReturn(Optional.of(new DocumentExtractionRepository.Saved(extraction,in.checksum(),config.checksum())));
        doReturn(Optional.empty()).when(approval).findApproved(any(),any());
        var result=service.run(request());assertTrue(result.extractionReused());assertEquals(ThreeStageAssessmentService.Status.REVIEW_REQUIRED,result.status());verify(provider,times(1)).extract(any());
    }
    @Test void configurationMismatchStopsBeforeDtoOrPaidCall() {
        when(provider.configuration()).thenReturn(new AssessmentExecutionManifest.ProviderStage("other",MODEL,"extraction-v4","a".repeat(64),"extraction-response-v2"));
        assertThrows(AssessmentFailure.class,()->service.run(request()));verifyNoInteractions(company);verify(provider,never()).extract(any());
    }
    @Test void previousPersonnelPolicyCannotReuseExtractionOrReachAPaidCall() {
        var old=new ThreeStageAssessmentManifest(config.extraction(),config.assessment(),"personnel-count-v1");
        assertNotEquals(old.checksum(),config.checksum());
        var request=request();
        var stale=new ThreeStageAssessmentService.Request(request.analysisId(),request.companyId(),request.dataBasis(),
            request.profileRevisionId(),request.profileVersion(),request.noticeVersionId(),request.extractionRequestId(),request.scoringRequestId(),old,BUNDLE,1);
        assertThrows(AssessmentFailure.class,()->service.run(stale));
        verifyNoInteractions(company,repository);verify(provider,never()).extract(any());
    }
    @Test void memberRepresentativeAndTrustMetadataReachClassificationButNeverTheExtractionRequest() {
        var profile=frozen.profile();var evidence=frozen.usableEvidenceIds().iterator().next();
        var item=new ProfileItem(UUID.randomUUID(),"employeeCount",Map.of(),Map.of("count",65,"basis","SELF_REPORTED"),
            "USER_SUPPLEMENT",LocalDate.parse("2026-11-02"),"UNVERIFIED",List.of(evidence));
        var v6=new CompanyProfileSnapshot(profile.companyId(),profile.dataBasis(),profile.revisionId(),profile.profileVersion(),profile.profileHash(),
            profile.basisAt(),List.of(item),profile.missingInformation(),"2026-11-05.v6",List.of());
        when(company.assemble(COMPANY,seed.dataBasis(),profile.revisionId(),profile.profileVersion()))
            .thenReturn(new CompanyAnalysisInputAssembler.Input(v6,frozen.performance(),frozen.usableEvidenceIds()));
        var result=service.run(request());
        assertEquals(65L,result.personnel().count());assertEquals("UNVERIFIED",result.personnel().verificationStatus());
        String classification=gateway.calls.getFirst().userPrompt();
        assertTrue(classification.contains("SELF_REPORTED"));assertTrue(classification.contains("UNVERIFIED"));assertTrue(classification.contains("2026-11-05.v6"));
        var captured=org.mockito.ArgumentCaptor.forClass(DocumentExtractionInput.class);verify(provider).extract(captured.capture());
        assertEquals(List.of(docId),captured.getValue().documents().stream().map(AssessmentDocument::documentId).toList());
    }
    @Test void freshForeignRequestIdIsRejectedBeforeApproval() {
        doAnswer(call->{
            DocumentExtractionInput in=call.getArgument(0);
            var foreign=new DocumentExtractionResponse(UUID.randomUUID(),in.documentManifestHash(),List.of(),List.of(),List.of(),List.of());
            return new DocumentExtractionProvider.Outcome(foreign,"request",RequestHasher.sha256("request"),"envelope","content",null,MODEL,"extraction-v4");
        }).when(provider).extract(any());
        assertThrows(AssessmentFailure.class,()->service.run(request()));verifyNoInteractions(approval);assertTrue(gateway.calls.isEmpty());
    }
    private static Set<String> ids(tools.jackson.databind.JsonNode array,String field) { Set<String> ids=new HashSet<>(); for(var n:array) ids.add(n.path(field).asString()); return ids; }
    private static tools.jackson.databind.JsonNode item(tools.jackson.databind.JsonNode array,String field,String value) {
        for(var n:array) if(value.equals(n.path(field).asString())) return n; throw new AssertionError("missing "+value);
    }
}

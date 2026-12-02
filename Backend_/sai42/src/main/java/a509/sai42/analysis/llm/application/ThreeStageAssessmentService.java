package a509.sai42.analysis.llm.application;

import java.util.*;
import a509.sai42.analysis.input.*;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.analysis.llm.persistence.*;
import a509.sai42.common.domain.DataBasis;
import static a509.sai42.analysis.llm.api.AssessmentFailure.*;
import static a509.sai42.analysis.llm.persistence.DocumentExtractionRepository.State;

/** prepare input → external extraction → BE2 approval → existing classify/plan/score. No long transaction. */
public final class ThreeStageAssessmentService {
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(ThreeStageAssessmentService.class);
    /** @param bundleId·pointerSeq 고정 입력의 채택 묶음(11-11). 문서는 이 묶음의 S1 필수 입력으로만 읽는다 */
    public record Request(UUID analysisId,UUID companyId,DataBasis dataBasis,UUID profileRevisionId,long profileVersion,
                          UUID noticeVersionId,UUID extractionRequestId,UUID scoringRequestId,ThreeStageAssessmentManifest manifest,
                          UUID bundleId,long pointerSeq) {
        public Request { Objects.requireNonNull(analysisId);Objects.requireNonNull(companyId);Objects.requireNonNull(dataBasis);
            Objects.requireNonNull(profileRevisionId);Objects.requireNonNull(noticeVersionId);Objects.requireNonNull(extractionRequestId);
            Objects.requireNonNull(scoringRequestId);Objects.requireNonNull(manifest);if(profileVersion<=0)throw new IllegalArgumentException("profileVersion"); }
    }
    public enum Status { REVIEW_REQUIRED, ASSESSED }
    /**
     * @param extractionTaskCitations 승인된 1단계 추출에서 과업 후보가 대응된 고정 과업 ID → 그 후보 인용의 승인 009 span ID
     *        (BE2 candidateIds·citationSpans). 9.6 근거 대체(BE2 {@code ADOPTION_HAS_NO_013})에서만 쓴다. 승인 전이면 빈 지도
     */
    public record Result(Status status,String extractionChecksum,PersonnelCountSelector.Selection personnel,
                         boolean extractionReused,AssessmentResult assessment,Map<UUID,Set<UUID>> extractionTaskCitations) {
        public Result {
            var copy=new LinkedHashMap<UUID,Set<UUID>>();
            if(extractionTaskCitations!=null) extractionTaskCitations.forEach((task,spans)->copy.put(task,Collections.unmodifiableSet(new LinkedHashSet<>(spans))));
            extractionTaskCitations=Collections.unmodifiableMap(copy);
        }
        public Result(Status status,String extractionChecksum,PersonnelCountSelector.Selection personnel,boolean extractionReused,AssessmentResult assessment) {
            this(status,extractionChecksum,personnel,extractionReused,assessment,Map.of());
        }
    }

    /** 승인 대응(candidateId → 고정 ID, candidateId → 009 span)을 고정 ID별 승인 span 집합으로 모은다(BE2가 준 순서 유지). */
    static Map<UUID,Set<UUID>> citationsByFixedId(NoticeExtractionApproval.Approved accepted) {
        Map<UUID,Set<UUID>> result=new LinkedHashMap<>();
        accepted.candidateIds().forEach((candidate,fixedId)->{
            var spans=accepted.citationSpans().getOrDefault(candidate,List.of()).stream()
                .map(NoticeExtractionCandidateMappingSource.CitationSpan::spanId).toList();
            if(!spans.isEmpty()) result.computeIfAbsent(fixedId,k->new LinkedHashSet<>()).addAll(spans);
        });
        return result;
    }
    @FunctionalInterface
    public interface RecordedExtraction {
        LedgerCallAdapter.Extraction extract(DocumentExtractionInput input, ThreeStageAssessmentManifest manifest);
    }
    private final CompanyAnalysisInputAssembler company;private final NoticeAssessmentDocumentSource documents;
    private final DocumentExtractionProvider provider;private final DocumentExtractionResponseValidator validator;
    private final DocumentExtractionRepository repository;private final AssessmentArtifactStore artifacts;
    private final NoticeExtractionApproval approval;private final LlmAssessmentService assessment;
    private final ExtractedCriteriaAssembler criteria=new ExtractedCriteriaAssembler();
    public ThreeStageAssessmentService(CompanyAnalysisInputAssembler company,NoticeAssessmentDocumentSource documents,
        DocumentExtractionProvider provider,DocumentExtractionResponseValidator validator,DocumentExtractionRepository repository,
        AssessmentArtifactStore artifacts,NoticeExtractionApproval approval,LlmAssessmentService assessment) {
        this.company=Objects.requireNonNull(company);this.documents=Objects.requireNonNull(documents);this.provider=Objects.requireNonNull(provider);
        this.validator=Objects.requireNonNull(validator);this.repository=Objects.requireNonNull(repository);this.artifacts=Objects.requireNonNull(artifacts);
        this.approval=Objects.requireNonNull(approval);this.assessment=Objects.requireNonNull(assessment);
    }
    public Result run(Request request) {
        return run(request, null);
    }
    public Result run(Request request, RecordedExtraction recorded) {
        return run(request, recorded, null);
    }
    /** @param recordedCalls 분류·채점 원장 경로(11-11). 있으면 두 호출은 원장 CALL로만 나간다. null이면 이전 경로 */
    public Result run(Request request, RecordedExtraction recorded, RecordedChatCalls recordedCalls) {
        AssessmentTransactionGuard.requireOutside(Stage.EXTRACTION);
        assessment.validateConfiguration(request.manifest().assessment());
        if(!request.manifest().extraction().equals(provider.configuration())) throw fail("Extraction provider configuration differs before paid call");
        if(!PersonnelCountSelector.VERSION.equals(request.manifest().personnelPolicyVersion())) throw fail("Personnel policy differs from implementation");
        var input=company.assemble(request.companyId(),request.dataBasis(),request.profileRevisionId(),request.profileVersion());
        var projected=new AssessmentCompanyProjector().project(input);
        // 같은 바이트 첨부(표준 공고서=규격서 등)는 한 번만 전송한다. 제외 ID는 식별자만 남긴다.
        if(request.bundleId()==null || request.pointerSeq()<=0) throw new AssessmentFailure(Stage.PLAN,AssessmentFailure.Kind.PLAN_NOT_READY,"Fixed adoption is required before reading notice documents");
        var fixedDocuments=AssessmentDocument.distinctBySha256(documents.findFixedDocuments(request.noticeVersionId(),request.bundleId(),request.pointerSeq()));
        if(!fixedDocuments.omittedByKept().isEmpty())
            log.info("assessment_documents_deduplicated analysisId={} noticeVersionId={} omittedByKept={}",request.analysisId(),request.noticeVersionId(),fixedDocuments.omittedByKept());
        // 1단계에는 공고 문서만 첨부한다(계약 4.1). 기업 투영은 2단계 입력으로만 들어간다.
        var extraction=new DocumentExtractionInput(request.extractionRequestId(),request.analysisId(),request.companyId(),request.dataBasis(),request.profileRevisionId(),
            request.noticeVersionId(),fixedDocuments.documents());
        var saved=recorded == null ? repository.findValidated(extraction.checksum(),request.manifest().checksum())
            : Optional.<DocumentExtractionRepository.Saved>empty();
        boolean reused=saved.isPresent();DocumentExtractionResponse response;
        if(recorded != null) {
            var result = recorded.extract(extraction, request.manifest());
            reused = result.reused();
            response = result.response();
        } else if(reused) {
            var stored=saved.orElseThrow();
            if(!extraction.checksum().equals(stored.inputChecksum()) || !request.manifest().checksum().equals(stored.configurationChecksum())) throw fail("Stored extraction identity mismatch");
            // Request identity belongs to the original physical call; validate against that identity, not a new retry UUID.
            response=stored.response();
        } else {
            if(!repository.claim(request.extractionRequestId(),extraction.checksum(),request.manifest().checksum())) throw fail("Extraction is already claimed or outcome is unknown");
            DocumentExtractionProvider.Outcome outcome;
            try { outcome=provider.extract(extraction); }
            catch(RuntimeException ex) { repository.transition(request.extractionRequestId(),State.UNKNOWN,null);throw ex; }
            try {
                artifacts.store(new AssessmentArtifactStore.Artifact(request.analysisId(),Stage.EXTRACTION,request.extractionRequestId(),outcome.requestSha256(),
                    outcome.exactRequest(),outcome.providerEnvelope(),outcome.modelVersion(),outcome.promptVersion(),outcome.content()));
                repository.transition(request.extractionRequestId(),State.RECEIVED,outcome.response());
                var expected=request.manifest().extraction();
                if(!expected.modelVersion().equals(outcome.modelVersion()) || !expected.promptVersion().equals(outcome.promptVersion())) throw fail("Extraction configuration mismatch");
                response=outcome.response();
            } catch(RuntimeException ex) { repository.transition(request.extractionRequestId(),State.UNKNOWN,null);throw ex; }
        }
        boolean writeLegacyState = recorded == null && !reused;
        var validationInput=recorded == null && reused?new DocumentExtractionInput(response.requestId(),extraction.analysisId(),extraction.companyId(),extraction.dataBasis(),extraction.profileRevisionId(),
            extraction.noticeVersionId(),extraction.documents()):extraction;
        DocumentExtractionResponseValidator.Verdict verdict;
        try { verdict=validator.validate(validationInput,response); }
        catch(RuntimeException ex) { if(writeLegacyState)repository.transition(request.extractionRequestId(),State.REJECTED,response);throw ex; }
        if(verdict==DocumentExtractionResponseValidator.Verdict.REVIEW_REQUIRED) {
            if(writeLegacyState)repository.transition(request.extractionRequestId(),State.REVIEW_REQUIRED,response);
            return new Result(Status.REVIEW_REQUIRED,response.checksum(),projected.personnel(),reused,null);
        }
        // Structurally validated is reusable, but never sufficient for adoption/publication.
        if(writeLegacyState)repository.transition(request.extractionRequestId(),State.VALIDATED,response);
        var approved=approval.findApproved(validationInput,response);
        if(approved.isEmpty()) return new Result(Status.REVIEW_REQUIRED,response.checksum(),projected.personnel(),reused,null);
        var accepted=approved.orElseThrow();var seed=accepted.fixedInput();
        if(!response.checksum().equals(accepted.extractionChecksum())
            || !request.analysisId().equals(seed.analysisId()) || !request.companyId().equals(seed.companyId()) || request.dataBasis()!=seed.dataBasis()
            || !request.profileRevisionId().equals(seed.fixedVersions().profileRevisionId()) || request.profileVersion()!=seed.fixedVersions().profileVersion()
            || !input.profile().profileHash().equals(seed.fixedVersions().profileHash()) || !request.noticeVersionId().equals(seed.fixedVersions().noticeVersionId()))
            throw fail("BE2 approved input is not linked to this extraction/company revision");
        for(var evidence:seed.allowedEvidence()) if(evidence.ref().domain()==EvidenceDomain.COMPANY && !input.usableEvidenceIds().contains(evidence.ref().evidenceId()))
            throw fail("Approved input contains unavailable company evidence");
        // Facts cannot reintroduce raw/unselected employee counts through an independently assembled seed.
        var refs=seed.allowedEvidence().stream().map(AllowedEvidence::ref).filter(ref->ref.domain()==EvidenceDomain.COMPANY).toList();
        var fact=new ClassificationInput.CompanyFact("fixed-company-json","PROFILE_PROJECTION","assessmentCompany",Map.of(),projected.json(),
            "BE1_FROZEN_PROFILE","MIXED_SEE_ITEM_STATUS",refs);
        // 2·3단계의 채점 기준(공식 항목·과업·공고 인용 근거)은 승인된 1단계 추출 결과에서 조립한다(계약 4.2 → 5.2).
        var fixed=criteria.assemble(seed,response,accepted,fact);
        var judgments=accepted.judgments();var eligibilitySummary=accepted.eligibilitySummary();
        if(verdict==DocumentExtractionResponseValidator.Verdict.SCOPED_REVIEW) {
            if(!new ExtractionReviewPolicy().assess(response).allows(ExtractionReview.Scope.TASK_FIT))
                return new Result(Status.REVIEW_REQUIRED,response.checksum(),projected.personnel(),reused,null);
            var projectedReview=ScopedSourceReview.project(fixed,response,accepted);
            fixed=projectedReview.input();judgments=projectedReview.judgments();eligibilitySummary=projectedReview.summary();
        }
        if (accepted.scoringPolicy() == null) return new Result(Status.REVIEW_REQUIRED,response.checksum(),projected.personnel(),reused,null);
        accepted.scoringPolicy().validate(fixed.officialCriteria());
        // A corrected approval can keep the same extracted bytes and fixed version while changing the allowed evidence.
        String upstream=CanonicalHashing.sha256(Map.of("input",extraction.checksum(),"response",response.checksum(),"configuration",request.manifest().checksum(),
            "fixedVersions",seed.fixedVersions(),"scoringPolicy",accepted.scoringPolicy(),
            "candidateIds",accepted.candidateIds(),"citationSpans",accepted.citationSpans(),"methods",accepted.methods()));
        var downstream=request.manifest().assessment().withUpstream(upstream);
        var usedCompanyEvidence = input.usableEvidenceIds();
        if (!usedCompanyEvidence.isEmpty() && !company.usableEvidence(request.companyId(), request.dataBasis(),
            request.profileRevisionId(), usedCompanyEvidence).containsAll(usedCompanyEvidence)) {
            return new Result(Status.REVIEW_REQUIRED,response.checksum(),projected.personnel(),reused,null);
        }
        var result=assessment.run(new LlmAssessmentService.Request(fixed,downstream,eligibilitySummary,judgments,request.scoringRequestId(),accepted.scoringPolicy(),recordedCalls));
        return new Result(Status.ASSESSED,response.checksum(),projected.personnel(),reused,result,citationsByFixedId(accepted));
    }
    /**
     * 추출·분류 없는 평가: BE2 고정 입력의 평가 영역이 EMPTY_CONFIRMED(자동검토 증명)이고 고정 012가 0건이면 유료 호출 없이
     * 서버 자격 판정으로 BLOCKED 계획을 등록하고 빈 채점 결과를 돌려준다(저장 단계가 NOT_SCORED로 닫는다). 그 밖의 공고는 empty이며
     * 호출자는 {@link #run}으로 간다. 문서를 읽지 않으므로 1단계 추출 결과·추출 인용(9.6 근거 대체)도 없다.
     */
    public Optional<Result> runWithoutExtraction(Request request,RecordedChatCalls recordedCalls) {
        AssessmentTransactionGuard.requireOutside(Stage.PLAN);
        if(request.bundleId()==null || request.pointerSeq()<=0) return Optional.empty();
        var approved=approval.findApprovedWithoutExtraction(new NoticeExtractionApproval.FixedScope(request.analysisId(),request.companyId(),
            request.dataBasis(),request.profileRevisionId(),request.noticeVersionId(),request.bundleId(),request.pointerSeq()));
        if(approved==null || approved.isEmpty()) return Optional.empty();
        assessment.validateConfiguration(request.manifest().assessment());
        if(!PersonnelCountSelector.VERSION.equals(request.manifest().personnelPolicyVersion())) throw plan("Personnel policy differs from implementation");
        var accepted=approved.orElseThrow(); var seed=accepted.fixedInput();
        if(accepted.scoringPolicy()!=null || !accepted.candidateIds().isEmpty() || !accepted.methods().isEmpty() || !accepted.citationSpans().isEmpty())
            throw plan("Extraction-free approval must not carry extraction values");
        var input=company.assemble(request.companyId(),request.dataBasis(),request.profileRevisionId(),request.profileVersion());
        var projected=new AssessmentCompanyProjector().project(input);
        if(!request.analysisId().equals(seed.analysisId()) || !request.companyId().equals(seed.companyId()) || request.dataBasis()!=seed.dataBasis()
            || !request.profileRevisionId().equals(seed.fixedVersions().profileRevisionId()) || request.profileVersion()!=seed.fixedVersions().profileVersion()
            || !input.profile().profileHash().equals(seed.fixedVersions().profileHash()) || !request.noticeVersionId().equals(seed.fixedVersions().noticeVersionId()))
            throw plan("Approved input is not linked to this analysis/company revision");
        for(var evidence:seed.allowedEvidence()) if(evidence.ref().domain()==EvidenceDomain.COMPANY && !input.usableEvidenceIds().contains(evidence.ref().evidenceId()))
            throw plan("Approved input contains unavailable company evidence");
        var refs=seed.allowedEvidence().stream().map(AllowedEvidence::ref).filter(ref->ref.domain()==EvidenceDomain.COMPANY).toList();
        var fact=new ClassificationInput.CompanyFact("fixed-company-json","PROFILE_PROJECTION","assessmentCompany",Map.of(),projected.json(),
            "BE1_FROZEN_PROFILE","MIXED_SEE_ITEM_STATUS",refs);
        // 추출 결과 없음: 공식 항목·과업은 비고 자격 규칙은 010 자체 근거만 남는다(허용 공고 근거가 없어 결국 회사 근거만 전달된다)
        var none=new DocumentExtractionResponse(request.extractionRequestId(),CanonicalHashing.sha256(List.of()),List.of(),List.of(),List.of());
        var fixed=criteria.assemble(seed,none,accepted,fact);
        if(!fixed.officialCriteria().isEmpty() || !fixed.tasks().isEmpty()) throw plan("Extraction-free input cannot carry extracted items");
        String upstream=CanonicalHashing.sha256(Map.of("input","NONE","response","NONE","configuration",request.manifest().checksum(),
            "fixedVersions",seed.fixedVersions(),"scoringPolicy","NONE","candidateIds",Map.of(),"citationSpans",Map.of(),"methods",Map.of(),
            "path","NO_OFFICIAL_CRITERIA_V1"));
        var downstream=request.manifest().assessment().withUpstream(upstream);
        var usedCompanyEvidence=input.usableEvidenceIds();
        if(!usedCompanyEvidence.isEmpty() && !company.usableEvidence(request.companyId(),request.dataBasis(),request.profileRevisionId(),usedCompanyEvidence)
            .containsAll(usedCompanyEvidence)) {
            return Optional.of(new Result(Status.REVIEW_REQUIRED,accepted.extractionChecksum(),projected.personnel(),false,null));
        }
        var result=assessment.assessWithoutModel(new LlmAssessmentService.Request(fixed,downstream,accepted.eligibilitySummary(),accepted.judgments(),
            request.scoringRequestId(),null,recordedCalls),accepted.judgmentEvidence());
        return Optional.of(new Result(Status.ASSESSED,accepted.extractionChecksum(),projected.personnel(),false,result,Map.of()));
    }
    /** Server-owned adopted facts bypass extraction and candidate matching; only the method response is model-owned. */
    public Result runAdopted(Request request,NoticeExtractionApproval.Approved accepted,RecordedChatCalls calls) {
        return runAdopted(request,accepted,calls,null);
    }
    /**
     * v2: a recorded adopted-entity review may only reduce certainty. Eligibility issues hold their leaf rules (recomposed by
     * {@link a509.sai42.analysis.eligibility.EligibilityComposer}); any issue defers every official criterion. No issue → the v1 path.
     */
    public Result runAdopted(Request request,NoticeExtractionApproval.Approved accepted,RecordedChatCalls calls,ExtractionReview review) {
        AssessmentTransactionGuard.requireOutside(Stage.PLAN);
        String prompt=request.manifest().extraction().promptVersion();
        // 원문 추출 모드(11-17): 공고 추출 입력도 서버가 고정한 항목이다(분석별 1단계 호출 없음, 원문 검토 이슈 없음)
        boolean source=a509.sai42.analysis.notice.GmsNoticeExtractionClient.PROMPT.equals(prompt)
            &&a509.sai42.analysis.notice.NoticeExtractionResponseReader.RESPONSE_SCHEMA.equals(request.manifest().extraction().responseSchemaVersion())
            &&review==null;
        if(!source&&(!NoticeMethodEnrichment.adopted(prompt)||!NoticeMethodEnrichment.schema(prompt).equals(request.manifest().extraction().responseSchemaVersion())
            ||NoticeMethodEnrichment.scoped(prompt)!=(review!=null))
            ||!accepted.candidateIds().isEmpty()||!accepted.citationSpans().isEmpty())throw plan("Adopted input requires a distinct execution manifest");
        assessment.validateConfiguration(request.manifest().assessment());
        if(!PersonnelCountSelector.VERSION.equals(request.manifest().personnelPolicyVersion()))throw plan("Personnel policy differs from implementation");
        var input=company.assemble(request.companyId(),request.dataBasis(),request.profileRevisionId(),request.profileVersion());
        var projected=new AssessmentCompanyProjector().project(input);var seed=accepted.fixedInput();
        if(!request.analysisId().equals(seed.analysisId())||!request.companyId().equals(seed.companyId())||request.dataBasis()!=seed.dataBasis()
            ||!request.profileRevisionId().equals(seed.fixedVersions().profileRevisionId())||request.profileVersion()!=seed.fixedVersions().profileVersion()
            ||!input.profile().profileHash().equals(seed.fixedVersions().profileHash())||!request.noticeVersionId().equals(seed.fixedVersions().noticeVersionId())
            ||!String.valueOf(request.pointerSeq()).equals(seed.fixedVersions().adoptionGeneration()))throw plan("Adopted input belongs to another fixed scope");
        for(var evidence:seed.allowedEvidence())if(evidence.ref().domain()==EvidenceDomain.COMPANY&&!input.usableEvidenceIds().contains(evidence.ref().evidenceId()))throw plan("Adopted input contains unavailable company evidence");
        var refs=seed.allowedEvidence().stream().map(AllowedEvidence::ref).filter(ref->ref.domain()==EvidenceDomain.COMPANY).toList();
        var fact=new ClassificationInput.CompanyFact("fixed-company-json","PROFILE_PROJECTION","assessmentCompany",Map.of(),projected.json(),"BE1_FROZEN_PROFILE","MIXED_SEE_ITEM_STATUS",refs);
        var context=new TreeMap<String,String>(seed.applicationContext());
        context.put("serverEligibilityJudgments",CanonicalHashing.canonicalJson(accepted.judgments()));
        var fixed=new ClassificationInput(seed.classificationRequestId(),seed.analysisId(),seed.inputHash(),seed.companyId(),seed.dataBasis(),context,seed.fixedVersions(),
            seed.criteriaCatalogVersion(),seed.classificationPolicyVersion(),seed.promptVersion(),seed.criteriaCatalog(),seed.eligibilityRules(),seed.officialCriteria(),seed.tasks(),
            List.of(fact),seed.allowedEvidence(),seed.evidenceSelection(),seed.inputCoverage());
        var judgments=accepted.judgments();var eligibilitySummary=accepted.eligibilitySummary();
        if(review!=null&&!review.issues().isEmpty()){
            var projectedReview=ScopedSourceReview.projectAdopted(fixed,accepted,review);
            fixed=projectedReview.input();judgments=projectedReview.judgments();eligibilitySummary=projectedReview.summary();
        }
        if(accepted.scoringPolicy()==null)throw plan("Adopted scoring policy is missing");accepted.scoringPolicy().validate(fixed.officialCriteria());
        String upstream=CanonicalHashing.sha256(Map.of("source",AdoptedNoticePreparation.VERSION,"adoptedInput",accepted.extractionChecksum(),
            "configuration",request.manifest().checksum(),"fixedInput",fixed,"scoringPolicy",accepted.scoringPolicy()));
        var used=input.usableEvidenceIds();
        if(!used.isEmpty()&&!company.usableEvidence(request.companyId(),request.dataBasis(),request.profileRevisionId(),used).containsAll(used))
            return new Result(Status.REVIEW_REQUIRED,accepted.extractionChecksum(),projected.personnel(),false,null);
        var result=assessment.run(new LlmAssessmentService.Request(fixed,request.manifest().assessment().withUpstream(upstream),eligibilitySummary,
            judgments,request.scoringRequestId(),accepted.scoringPolicy(),calls));
        return new Result(Status.ASSESSED,accepted.extractionChecksum(),projected.personnel(),false,result,Map.of());
    }
    private static AssessmentFailure plan(String message) { return new AssessmentFailure(Stage.PLAN,Kind.VALIDATION,message); }
    private static AssessmentFailure fail(String message) { return new AssessmentFailure(Stage.EXTRACTION,Kind.VALIDATION,message); }
}

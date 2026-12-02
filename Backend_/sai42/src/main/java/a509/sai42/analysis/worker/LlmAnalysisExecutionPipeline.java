package a509.sai42.analysis.worker;
import java.util.Objects;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.analysis.worker.AnalysisItemClaimRepository.Claim;
import a509.sai42.analysis.llm.application.*;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.analysis.taskfit.TaskFitAssessmentStage;

/** No component annotation: production owner/approval/storage bindings must be provided explicitly. */
public final class LlmAnalysisExecutionPipeline implements AnalysisExecutionPipeline {
    public interface Bindings {
        /** Owner APIs, durable stores, approval, SQL/grants and admission policies must all be ready. */
        void assertReady();
        /** 입력 고정 전, 트랜잭션 밖 준비(원문 추출 모드의 공고 단위 1단계, 11-17). 기본은 아무것도 하지 않는다. */
        default void beforePrepare(Claim claim) {}
        Draft prepare(Claim claim);
        /** Loads the persisted fixed request, never a new global/latest configuration. Must verify claim ownership. */
        ThreeStageAssessmentService.Request loadFixed(Claim claim,Draft draft);
        /** Binds the fixed extraction CALL and worker owner. An absent binding defers before any paid call. */
        ThreeStageAssessmentService.RecordedExtraction recordedExtraction(Claim claim,Draft draft,
            ThreeStageAssessmentService.Request request);
        /** 분류·채점 원장 경로(11-11). null이면 이전 경로(운영 Bindings는 반드시 준다). */
        default RecordedChatCalls recordedCalls(Claim claim,Draft draft,ThreeStageAssessmentService.Request request) { return null; }
        /**
         * Fixed task-fit inputs for the same analysis (S3 tasks + S4 weights from BE2, frozen performance records from BE1,
         * BE3 eligibility outcome and 112 filters). Called outside the transaction after the three-stage result.
         */
        /**
         * 이 분석 시도의 과업 적합도 단계(11-11). 9.6 클라이언트는 분석 시도마다 원장 CALL에 묶이므로 운영 Bindings가 시도마다 만든다.
         * null이면 파이프라인 생성 때 받은 단계를 쓴다.
         */
        default TaskFitAssessmentStage taskFitStage(Claim claim,Draft draft) { return null; }
        /** 과업 적합도 단계를 시도마다 주는지(true면 생성 때 단계가 없어도 과업 적합도를 돌린다). */
        default boolean providesTaskFitStage() { return false; }
        default TaskFitAssessmentStage.Input taskFitInput(Claim claim,Draft draft,ThreeStageAssessmentService.Result result) {
            throw new IllegalStateException("Task-fit inputs are not bound");
        }
        /** Saves candidates separately; existing task/eligibility results must come from their own validated paths. */
        void persist(Claim claim,Draft draft,AssessmentResultMapper.Candidate candidate);
        /** Same result transaction as persist: 103 rows, 101 eligibility/task-fit/group columns and result summary. */
        default void persistTaskFit(Claim claim,Draft draft,TaskFitAssessmentStage.Assessment assessment) {
            throw new IllegalStateException("Task-fit persistence is not bound");
        }
        /**
         * 자격 요약이 SATISFIED가 아니어서 공식 채점을 하지 않은 분석의 자격 결과 저장(§11, FE 11-10 결정). 같은 결과 TX에서
         * 조건별 판정(102)과 평가 항목의 미평가 결과(110)를 남긴다. 채점 후보는 없다. 과업 적합도는 {@link #persistTaskFit}이 이어서 저장한다.
         */
        default void persistEligibilityOnly(Claim claim,Draft draft,EligibilityOnly eligibility) {
            throw new IllegalStateException("Eligibility-only persistence is not bound");
        }
        /**
         * 공식 채점을 한 분석의 조건별 판정(102)과 충족 판정 근거(FE 11-10 요청 4번). {@link #persist}와 같은 결과 TX에서 부른다.
         */
        default void persistScoredEligibility(Claim claim,Draft draft,ScoredEligibility eligibility) {
            throw new IllegalStateException("Scored eligibility persistence is not bound");
        }
        /** Same finalization TX: ownership, current quality, adoption and evidence; candidates alone never qualify. */
        void assertFinalizable(Claim claim,Draft draft);
        /** Release ownership and retain review inputs using approved existing workflow, no implicit paid retry. */
        void deferred(Claim claim,Stage stage);
        /** 보류 사유(사유 코드)를 항목 오류에 남길 수 있게 원인과 함께 받는다(11-11). 기본은 이전 메서드. */
        default void deferred(Claim claim,Stage stage,RuntimeException cause) { deferred(claim,stage); }
        void failed(Claim claim,Stage stage,RuntimeException failure);
    }
    /**
     * 공식 채점 없이 게시할 자격 결과(계획 시점 BE3 판정). 최종화가 102로 다시 조합해 대조한다.
     * 원문 확인 필요는 증명된 기준 0건 경로에만 허용한다. infer에서 경로를 검사하고 판정은 그대로 보존한다.
     */
    public record EligibilityOnly(java.util.UUID analysisId,String inputHash,java.util.UUID planId,String planHash,
                                  a509.sai42.analysis.eligibility.JudgmentStatus summary,
                                  java.util.Map<java.util.UUID,a509.sai42.analysis.eligibility.JudgmentStatus> judgments,
                                  java.util.Map<java.util.UUID,java.util.Set<java.util.UUID>> supportingEvidence,
                                  java.util.List<a509.sai42.analysis.eligibility.FilterResultJudge.Status> filters,
                                  @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
                                  Boolean scopedSourceReview) {
        public EligibilityOnly(java.util.UUID analysisId,String inputHash,java.util.UUID planId,String planHash,
            a509.sai42.analysis.eligibility.JudgmentStatus summary,
            java.util.Map<java.util.UUID,a509.sai42.analysis.eligibility.JudgmentStatus> judgments,
            java.util.Map<java.util.UUID,java.util.Set<java.util.UUID>> supportingEvidence,
            java.util.List<a509.sai42.analysis.eligibility.FilterResultJudge.Status> filters) {
            this(analysisId,inputHash,planId,planHash,summary,judgments,supportingEvidence,filters,false);
        }
        public EligibilityOnly(java.util.UUID analysisId,String inputHash,java.util.UUID planId,String planHash,
                               a509.sai42.analysis.eligibility.JudgmentStatus summary,
                               java.util.Map<java.util.UUID,a509.sai42.analysis.eligibility.JudgmentStatus> judgments,
                               java.util.Map<java.util.UUID,java.util.Set<java.util.UUID>> supportingEvidence) {
            this(analysisId,inputHash,planId,planHash,summary,judgments,supportingEvidence,java.util.List.of());
        }
        /** 010 계획 요약과 112 정형 제한을 적용한 최종 요약은 서로 다른 값일 수 있다. */
        public a509.sai42.analysis.eligibility.JudgmentStatus summaryAfterFilters() {
            return filters.contains(a509.sai42.analysis.eligibility.FilterResultJudge.Status.EXCLUDED)
                ? a509.sai42.analysis.eligibility.JudgmentStatus.PARTICIPATION_RESTRICTED : summary;
        }
        /** 근거 없이 만든 값(계획 재사용 실행 등). 충족 판정이 있으면 저장 단계가 근거를 따로 찾거나 보류한다. */
        public EligibilityOnly(java.util.UUID analysisId,String inputHash,java.util.UUID planId,String planHash,
                               a509.sai42.analysis.eligibility.JudgmentStatus summary,
                               java.util.Map<java.util.UUID,a509.sai42.analysis.eligibility.JudgmentStatus> judgments) {
            this(analysisId,inputHash,planId,planHash,summary,judgments,java.util.Map.of());
        }
        public EligibilityOnly {
            scopedSourceReview=Boolean.TRUE.equals(scopedSourceReview);
            Objects.requireNonNull(analysisId); Objects.requireNonNull(planId); Objects.requireNonNull(summary);
            if(!CanonicalHashing.isSha256Hex(inputHash) || !CanonicalHashing.isSha256Hex(planHash)) throw new IllegalArgumentException("Eligibility-only identity");
            if(!PUBLISHABLE_WITHOUT_SCORING.contains(summary)
                && summary!=a509.sai42.analysis.eligibility.JudgmentStatus.SOURCE_REVIEW_REQUIRED
                && !(scopedSourceReview&&summary==a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED))
                throw new IllegalArgumentException("Eligibility summary is not publishable without scoring");
            judgments=java.util.Collections.unmodifiableMap(new java.util.TreeMap<>(judgments));
            filters=java.util.List.copyOf(filters);
            // 충족(SATISFIED) 판정을 뒷받침한 기업 근거(056 ID). 2단계 분류가 조건마다 인용한 기업 근거에서 온다(FE 11-10 요청 4번).
            supportingEvidence=satisfiedOnly(judgments,supportingEvidence);
        }
    }
    /** 공식 채점을 한 분석의 계획 시점 자격 판정과 충족 판정 근거(056 ID). 근거는 충족 판정에만 붙는다. */
    public record ScoredEligibility(java.util.Map<java.util.UUID,a509.sai42.analysis.eligibility.JudgmentStatus> judgments,
                                    java.util.Map<java.util.UUID,java.util.Set<java.util.UUID>> supportingEvidence) {
        public ScoredEligibility {
            judgments=java.util.Collections.unmodifiableMap(new java.util.TreeMap<>(judgments));
            supportingEvidence=satisfiedOnly(judgments,supportingEvidence);
        }
    }
    static java.util.Map<java.util.UUID,java.util.Set<java.util.UUID>> satisfiedOnly(
        java.util.Map<java.util.UUID,a509.sai42.analysis.eligibility.JudgmentStatus> judgments,
        java.util.Map<java.util.UUID,java.util.Set<java.util.UUID>> supportingEvidence) {
        var evidence=new java.util.TreeMap<java.util.UUID,java.util.Set<java.util.UUID>>();
        if(supportingEvidence!=null) for(var entry:supportingEvidence.entrySet()) {
            var rule=entry.getKey(); var ids=entry.getValue();
            if(rule==null || ids==null || ids.stream().anyMatch(Objects::isNull)) throw new IllegalArgumentException("Eligibility evidence identity");
            if(judgments.get(rule)!=a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED)
                throw new IllegalArgumentException("Supporting evidence is only for satisfied judgments");
            if(!ids.isEmpty()) evidence.put(rule,java.util.Collections.unmodifiableSet(new java.util.TreeSet<>(ids)));
        }
        return java.util.Collections.unmodifiableMap(evidence);
    }
    /**
     * 충족 조건마다의 기업 근거(056 ID). 계획에 봉인된 값을 쓴다(A안 11-10): 계획을 재사용한 실행도 분류를 다시 부르지 않고 근거를 얻는다.
     * 근거 칸 이전 형식의 계획이면 이번 실행의 분류 응답에서 읽는다(재사용이면 비어 있어 저장 단계가 보류한다).
     */
    static java.util.Map<java.util.UUID,java.util.Set<java.util.UUID>> classifiedEvidence(AssessmentResult assessed) {
        java.util.Map<java.util.UUID,java.util.Set<java.util.UUID>> evidence=new java.util.TreeMap<>();
        var sealed=assessed.plan().eligibility().evidence();
        if(!sealed.isEmpty()) {
            sealed.forEach((rule,ids)->evidence.put(rule,new java.util.TreeSet<>(ids)));
            return evidence;
        }
        var judgments=assessed.plan().eligibility().judgments();
        if(assessed.classification()!=null) assessed.classification().gates().forEach((rule,gate)->{
            if(judgments.get(rule)!=a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED) return;
            var ids=new java.util.TreeSet<java.util.UUID>();
            for(var ref:gate.evidence()) if(ref.domain()==a509.sai42.analysis.llm.api.EvidenceDomain.COMPANY) ids.add(ref.evidenceId());
            if(!ids.isEmpty()) evidence.put(rule,ids);
        });
        return evidence;
    }
    static final java.util.Set<a509.sai42.analysis.eligibility.JudgmentStatus> PUBLISHABLE_WITHOUT_SCORING=java.util.Set.of(
        a509.sai42.analysis.eligibility.JudgmentStatus.COMPANY_INFO_REQUIRED,a509.sai42.analysis.eligibility.JudgmentStatus.ACTION_REQUIRED,
        a509.sai42.analysis.eligibility.JudgmentStatus.PARTICIPATION_RESTRICTED);
    /**
     * What one inference run produced; all parts are candidates until the finalization transaction.
     * 채점 결과({@code candidate})와 자격 전용 결과({@code eligibilityOnly}) 중 정확히 하나만 있다.
     */
    public record Envelope(AssessmentResultMapper.Candidate candidate,TaskFitAssessmentStage.Assessment taskFit,EligibilityOnly eligibilityOnly,
                           ScoredEligibility scoredEligibility) {
        public Envelope {
            if((candidate==null)==(eligibilityOnly==null)) throw new IllegalArgumentException("Exactly one of scoring candidate and eligibility-only result");
            if(eligibilityOnly!=null && taskFit==null) throw new IllegalArgumentException("Eligibility-only result requires the task-fit decision");
            if(eligibilityOnly!=null && scoredEligibility!=null) throw new IllegalArgumentException("Scored eligibility belongs to the scoring result");
        }
        public Envelope(AssessmentResultMapper.Candidate candidate,TaskFitAssessmentStage.Assessment taskFit) { this(candidate,taskFit,null,null); }
        public Envelope(AssessmentResultMapper.Candidate candidate,TaskFitAssessmentStage.Assessment taskFit,EligibilityOnly eligibilityOnly) {
            this(candidate,taskFit,eligibilityOnly,null);
        }
    }
    private final Bindings bindings;private final ThreeStageAssessmentService assessment;private final TaskFitAssessmentStage taskFit;
    private final AdoptedNoticeAssessment adopted;
    private final AssessmentResultMapper mapper=new AssessmentResultMapper();
    private final JsonMapper json=new JsonMapper();
    public LlmAnalysisExecutionPipeline(Bindings bindings,ThreeStageAssessmentService assessment) { this(bindings,assessment,null); }
    /** @param taskFit null keeps the scoring-only pipeline; with a stage the task-fit step runs after the three-stage result. */
    public LlmAnalysisExecutionPipeline(Bindings bindings,ThreeStageAssessmentService assessment,TaskFitAssessmentStage taskFit) {
        this(bindings,assessment,taskFit,null);
    }
    public LlmAnalysisExecutionPipeline(Bindings bindings,ThreeStageAssessmentService assessment,TaskFitAssessmentStage taskFit,AdoptedNoticeAssessment adopted) {
        this.bindings=Objects.requireNonNull(bindings);this.assessment=Objects.requireNonNull(assessment);this.taskFit=taskFit;
        this.adopted=adopted;
    }
    @Override public void assertReady() { bindings.assertReady(); }
    private boolean taskFitEnabled() { return taskFit!=null || bindings.providesTaskFitStage(); }
    private TaskFitAssessmentStage stage(Claim claim,Draft draft) {
        var bound=bindings.providesTaskFitStage()?bindings.taskFitStage(claim,draft):null;
        return bound!=null?bound:taskFit;
    }
    /**
     * 채택 경로로 갈 실행 구성인지: BE2 채택 입력(notice-methods-*) 또는 원문 추출 모드의 공고 추출 입력(notice-extraction-v1, 11-17).
     * 두 입력 모두 서버가 고정한 항목을 쓰고 모델은 분류·채점만 한다.
     */
    static boolean adoptedInput(String extractionPrompt) {
        return a509.sai42.analysis.llm.api.NoticeMethodEnrichment.adopted(extractionPrompt)
            || a509.sai42.analysis.notice.GmsNoticeExtractionClient.PROMPT.equals(extractionPrompt);
    }
    /** 원문 추출 모드(11-17): 입력 고정 전, 트랜잭션 밖에서 공고 단위 1단계를 마친다. */
    @Override public void beforePrepare(Claim claim) { requireTx(false); bindings.beforePrepare(claim); }
    @Override public Draft prepare(Claim claim) { requireTx(true); return bindings.prepare(claim); }
    @Override public Inference infer(Claim claim,Draft draft) {
        requireTx(false);
        var request=bindings.loadFixed(claim,draft);
        if(!draft.analysisId().equals(request.analysisId()) || !claim.companyId().equals(request.companyId())
            || claim.profileVersion()!=null && claim.profileVersion()!=request.profileVersion()
            || claim.basis()!=request.dataBasis() || !draft.modelVersion().equals(request.manifest().assessment().scoring().modelVersion())
            || !draft.promptVersion().equals(request.manifest().assessment().scoring().promptVersion())) throw invalid();
        // 원장 경로 바인딩이 없으면 어떤 평가도 열지 않는다(이전 경로로 되돌아가지 않음). 바인딩은 쓰기 전까지 유료 호출을 내지 않는다
        var extraction = bindings.recordedExtraction(claim, draft, request);
        if (extraction == null) throw new Deferred();
        var calls=bindings.recordedCalls(claim, draft, request);
        // 기준 0건: 평가 영역이 증명된 빈 영역이면 추출·분류·채점 호출 없이 서버 판정만으로 간다. 아니면 지금처럼 추출 경로
        var withoutExtraction=assessment.runWithoutExtraction(request, calls);
        ThreeStageAssessmentService.Result result;
        if(withoutExtraction!=null && withoutExtraction.isPresent())result=withoutExtraction.get();
        else if(adoptedInput(request.manifest().extraction().promptVersion())){
            if(adopted==null)throw new Deferred();
            result=adopted.run(request,calls,draft.inputHash());
        }else result=calls==null?assessment.run(request,extraction):assessment.run(request,extraction,calls);
        if(result.status()!=ThreeStageAssessmentService.Status.ASSESSED || result.assessment()==null) throw new Deferred();
        if(result.assessment().outcome()!=AssessmentResult.Outcome.SCORED)
            return eligibilityOnly(claim,draft,result,withoutExtraction!=null && withoutExtraction.isPresent(),
                adoptedInput(request.manifest().extraction().promptVersion()));
        var candidate=mapper.map(result.assessment());
        if(!draft.inputHash().equals(candidate.inputHash())) throw invalid();
        TaskFitAssessmentStage.Assessment fit=null;
        var stage=stage(claim,draft);
        if(stage!=null) {
            var input=bindings.taskFitInput(claim,draft,result);
            if(!input.rules().version().equals(claim.rulesVersion())) throw invalid();
            fit=stage.assess(input);
        }
        var eligibility=new ScoredEligibility(result.assessment().plan().eligibility().judgments(),classifiedEvidence(result.assessment()));
        return new Inference(draft.modelVersion(),draft.promptVersion(),json.writeValueAsString(new Envelope(candidate,fit,null,eligibility)));
    }
    /**
     * 자격 미충족 분석(§11, FE 11-10): 공식 채점 없이 자격 결과와 과업 적합도만으로 게시 후보를 만든다.
     * 증명된 기준 0건 경로만 원문 확인 필요를 보존해 게시한다. 일반 채점 경로의 원문 확인과 미처리 입력은 보류한다.
     */
    private Inference eligibilityOnly(Claim claim,Draft draft,ThreeStageAssessmentService.Result result,boolean withoutExtraction,boolean adoptedInput) {
        var assessed=result.assessment(); var eligibility=assessed.plan().eligibility();
        boolean unprocessed=assessed.input().inputCoverage().stream().anyMatch(n->n.kind()==CoverageNote.Kind.UNPROCESSED && n.count()>0);
        var stage=stage(claim,draft);
        // runWithoutExtraction이 검증한 EMPTY_CONFIRMED/proof 경로에만 적용한다. 빈 항목만으로 증명을 대신하지 않는다.
        boolean emptyCriteriaSourceReview=withoutExtraction && assessed.input().officialCriteria().isEmpty()
            && assessed.plan().builtWithoutModel()
            && eligibility.summary()==a509.sai42.analysis.eligibility.JudgmentStatus.SOURCE_REVIEW_REQUIRED;
        // Source uncertainty is a reportable result, not a model gate disagreement. Keep uncertainty and official scores unassessed.
        boolean adoptedSourceReview=adoptedInput&&!eligibility.reviewRequired()
            && eligibility.summary()==a509.sai42.analysis.eligibility.JudgmentStatus.SOURCE_REVIEW_REQUIRED
            && assessed.plan().deferredItems().stream().noneMatch(d->d.kind()==a509.sai42.analysis.llm.api.ScoringPlan.DeferredKind.GATE_REVIEW);
        boolean scopedSourceReview=ScopedSourceReview.permitsPartialTaskResult(assessed.input(),result.extractionChecksum())&&!eligibility.reviewRequired()
            && assessed.plan().deferredItems().stream().noneMatch(d->d.kind()==a509.sai42.analysis.llm.api.ScoringPlan.DeferredKind.GATE_REVIEW);
        if(stage==null || unprocessed || !emptyCriteriaSourceReview
            && !adoptedSourceReview && !scopedSourceReview && (eligibility.reviewRequired() || !PUBLISHABLE_WITHOUT_SCORING.contains(eligibility.summary()))) throw new Deferred();
        if(!draft.analysisId().equals(assessed.plan().analysisId()) || !draft.inputHash().equals(assessed.plan().inputHash())) throw invalid();
        // 충족 판정의 근거: 이번 실행의 분류 응답이 조건마다 인용한 기업 근거(056 ID). 계획을 재사용한 실행은 분류 응답이 없다.
        var evidence=classifiedEvidence(assessed);
        var input=bindings.taskFitInput(claim,draft,result);
        if(!input.rules().version().equals(claim.rulesVersion())) throw invalid();
        // 과업 적합도 입력의 자격 판정은 계획의 판정과 같아야 한다(다르면 최종화 재조합에서 어차피 거절된다)
        if(input.eligibility().summary()!=eligibility.summary()) throw invalid();
        var only=new EligibilityOnly(draft.analysisId(),draft.inputHash(),assessed.plan().planId(),assessed.plan().planHash(),
            eligibility.summary(),eligibility.judgments(),evidence,input.filters(),scopedSourceReview);
        var fit=stage.assess(input);
        return new Inference(draft.modelVersion(),draft.promptVersion(),json.writeValueAsString(new Envelope(null,fit,only)));
    }
    @Override public void persist(Claim claim,Draft draft,Inference inference) {
        requireTx(true);
        Envelope envelope;
        try { envelope=json.readValue(inference.rawResponse(),Envelope.class); }
        catch(RuntimeException ex) { throw invalid(); }
        if(!draft.modelVersion().equals(inference.modelVersion()) || !draft.promptVersion().equals(inference.promptVersion())) throw invalid();
        if(envelope.eligibilityOnly()!=null) {
            var only=envelope.eligibilityOnly();
            if(!taskFitEnabled() || !draft.analysisId().equals(only.analysisId()) || !draft.inputHash().equals(only.inputHash())
                || !envelope.taskFit().rulesVersion().equals(claim.rulesVersion())
                || envelope.taskFit().decision().eligibility()!=only.summaryAfterFilters()) throw invalid();
            bindings.persistEligibilityOnly(claim,draft,only);
            bindings.persistTaskFit(claim,draft,envelope.taskFit());
            return;
        }
        var candidate=envelope.candidate();
        if(!draft.analysisId().equals(candidate.analysisId()) || !draft.inputHash().equals(candidate.inputHash())) throw invalid();
        if(taskFitEnabled()!=(envelope.taskFit()!=null)) throw invalid();
        if(envelope.taskFit()!=null && !envelope.taskFit().rulesVersion().equals(claim.rulesVersion())) throw invalid();
        bindings.persist(claim,draft,candidate);
        if(envelope.scoredEligibility()!=null) bindings.persistScoredEligibility(claim,draft,envelope.scoredEligibility());
        if(envelope.taskFit()!=null) {
            bindings.persistTaskFit(claim,draft,envelope.taskFit());
        }
    }
    @Override public void assertFinalizable(Claim claim,Draft draft) { requireTx(true);bindings.assertFinalizable(claim,draft); }
    @Override public void failed(Claim claim,Stage stage,RuntimeException failure) {
        if(failure instanceof Deferred || failure instanceof AssessmentFailure f && f.kind()==AssessmentFailure.Kind.PLAN_NOT_READY)
            bindings.deferred(claim,stage,failure);
        else bindings.failed(claim,stage,failure);
    }
    private static final class Deferred extends RuntimeException {
        Deferred() { super("Assessment requires review; publication and paid continuation are held"); }
    }
    private static AssessmentFailure invalid() {
        return new AssessmentFailure(AssessmentFailure.Stage.PLAN,AssessmentFailure.Kind.VALIDATION,"Pipeline fixed input/result identity mismatch");
    }
    private static void requireTx(boolean expected) {
        if(TransactionSynchronizationManager.isActualTransactionActive()!=expected) throw new IllegalStateException("Invalid analysis execution transaction boundary");
    }
}

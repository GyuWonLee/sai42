package a509.sai42.analysis.llm.application;
import java.time.Clock;
import java.util.*;
import a509.sai42.analysis.eligibility.JudgmentStatus;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.analysis.llm.config.AssessmentRubricRegistry;
import a509.sai42.analysis.llm.persistence.*;
import static a509.sai42.analysis.llm.api.AssessmentFailure.Stage;
import static a509.sai42.analysis.llm.persistence.AssessmentExecutionRepository.*;
/**
 * Orchestrates select → classify → validate → plan → validate → score → validate (리랭커 미사용 구조 4~5).
 * Runs outside any database transaction; callers persist results through the existing 4-stage execution.
 * No paid retry, no silent provider substitution, and a stored plan is reused only under the same manifest.
 */
public final class LlmAssessmentService {
    /** @param serverJudgments BE3's own judgment per rule (null value = not applicable); the model never overrides it. */
    /**
     * @param recorded 분석 시도 하나의 원장 경로(11-11). 있으면 분류·채점은 원장 CALL로만 나가고 검증 결과가 원장에 남는다.
     *                 null이면 이전처럼 게이트웨이를 직접 부른다(시험·이전 경로).
     */
    public record Request(ClassificationInput seed,AssessmentExecutionManifest manifest,JudgmentStatus eligibilitySummary,Map<UUID,JudgmentStatus> serverJudgments,UUID scoringRequestId,OfficialScoringPolicy scoringPolicy,
                          RecordedChatCalls recorded) {
        public Request(ClassificationInput seed,AssessmentExecutionManifest manifest,JudgmentStatus eligibilitySummary,Map<UUID,JudgmentStatus> serverJudgments,UUID scoringRequestId) {
            this(seed,manifest,eligibilitySummary,serverJudgments,scoringRequestId,null,null);
        }
        public Request(ClassificationInput seed,AssessmentExecutionManifest manifest,JudgmentStatus eligibilitySummary,Map<UUID,JudgmentStatus> serverJudgments,UUID scoringRequestId,OfficialScoringPolicy scoringPolicy) {
            this(seed,manifest,eligibilitySummary,serverJudgments,scoringRequestId,scoringPolicy,null);
        }
        public Request { Objects.requireNonNull(seed); Objects.requireNonNull(manifest); Objects.requireNonNull(eligibilitySummary); Objects.requireNonNull(scoringRequestId);
            serverJudgments=Collections.unmodifiableMap(new LinkedHashMap<>(serverJudgments)); }
    }
    private final EvidenceCandidateSelector selector; private final ClassificationProvider classifier; private final ClassificationResponseValidator classificationValidator;
    private final ScoringPlanFactory planFactory; private final ScoringPlanValidator planValidator; private final ScoringProvider scorer; private final AssessmentResponseValidator scoringValidator;
    private final AssessmentRubricRegistry rubrics; private final ScoringPlanRepository plans; private final AssessmentExecutionRepository executions;
    private final AssessmentArtifactStore artifacts; private final Clock clock;
    private final AssessmentExecutionManifestValidator configurationValidator;
    /** 정성 비율 채점 공급자(scoring-qualitative-ratio-v1, 11-12). null이면 비율 분기를 쓰지 않는다(이전 구성·시험). */
    private final ScoringProvider ratioScorer;
    public LlmAssessmentService(EvidenceCandidateSelector selector,ClassificationProvider classifier,ClassificationResponseValidator classificationValidator,
                                ScoringPlanFactory planFactory,ScoringPlanValidator planValidator,ScoringProvider scorer,AssessmentResponseValidator scoringValidator,
                                AssessmentRubricRegistry rubrics,ScoringPlanRepository plans,AssessmentExecutionRepository executions,AssessmentArtifactStore artifacts,Clock clock) {
        this(selector,classifier,classificationValidator,planFactory,planValidator,scorer,null,scoringValidator,rubrics,plans,executions,artifacts,clock);
    }
    public LlmAssessmentService(EvidenceCandidateSelector selector,ClassificationProvider classifier,ClassificationResponseValidator classificationValidator,
                                ScoringPlanFactory planFactory,ScoringPlanValidator planValidator,ScoringProvider scorer,ScoringProvider ratioScorer,
                                AssessmentResponseValidator scoringValidator,AssessmentRubricRegistry rubrics,ScoringPlanRepository plans,
                                AssessmentExecutionRepository executions,AssessmentArtifactStore artifacts,Clock clock) {
        this.ratioScorer=ratioScorer;
        this.selector=Objects.requireNonNull(selector); this.classifier=Objects.requireNonNull(classifier); this.classificationValidator=Objects.requireNonNull(classificationValidator);
        this.planFactory=Objects.requireNonNull(planFactory); this.planValidator=Objects.requireNonNull(planValidator); this.scorer=Objects.requireNonNull(scorer);
        this.scoringValidator=Objects.requireNonNull(scoringValidator); this.rubrics=Objects.requireNonNull(rubrics); this.plans=Objects.requireNonNull(plans);
        this.executions=Objects.requireNonNull(executions); this.artifacts=Objects.requireNonNull(artifacts); this.clock=Objects.requireNonNull(clock);
        this.configurationValidator=new AssessmentExecutionManifestValidator(new a509.sai42.analysis.llm.config.AssessmentPromptRegistry(),rubrics);
    }
    public AssessmentResult run(Request request) {
        AssessmentTransactionGuard.requireOutside(Stage.CLASSIFICATION);
        var manifest=request.manifest(); String checksum=manifest.checksum(); var seed=request.seed();
        validateConfiguration(manifest);
        if(!seed.criteriaCatalogVersion().equals(manifest.criteriaCatalogVersion()) || !seed.classificationPolicyVersion().equals(manifest.classificationPolicyVersion())
            || !seed.promptVersion().equals(manifest.classification().promptVersion()))
            throw new AssessmentFailure(Stage.CLASSIFICATION,AssessmentFailure.Kind.VALIDATION,"Seed input versions differ from the execution manifest");
        // BE3's own judgment must exist for every rule before any paid call; the validator rejects the same gap after the call.
        if(!request.serverJudgments().keySet().equals(seed.ruleIds()))
            throw new AssessmentFailure(Stage.CLASSIFICATION,AssessmentFailure.Kind.VALIDATION,"Server judgments must cover every requested rule");
        if(seed.inputCoverage().stream().anyMatch(n->n.kind()==CoverageNote.Kind.UNPROCESSED && n.count()>0))
            throw new AssessmentFailure(Stage.PLAN,AssessmentFailure.Kind.PLAN_NOT_READY,"Required input is unprocessed; paid continuation held");
        ClassificationInput input=selectEvidence(seed,manifest,checksum);
        List<AssessmentArtifactStore.ArtifactRef> refs=new ArrayList<>();
        ScoringPlan plan; ClassificationResponseValidator.Verdict verdict=null; boolean reused=false;
        var stored=plans.findReusable(seed.analysisId(),seed.inputHash(),manifest);
        if(stored.isPresent()) {
            plan=stored.get(); planValidator.validate(plan,input,manifest);
            if(!plan.eligibility().judgments().equals(request.serverJudgments()) || plan.eligibility().summary()!=request.eligibilitySummary())
                throw new AssessmentFailure(Stage.PLAN,AssessmentFailure.Kind.VALIDATION,"Stored plan server judgment values differ");
            reused=true;
            record(seed.analysisId(),Stage.PLAN,plan.planId(),checksum,null,Status.REUSED,null,null);
        } else {
            record(seed.analysisId(),Stage.CLASSIFICATION,input.classificationRequestId(),checksum,null,Status.STARTED,null,null);
            ClassificationProvider.ClassificationOutcome outcome;
            ClassificationResponseValidator.Verdict recordedVerdict=null;
            try {
                if(request.recorded()==null) outcome=classifier.classify(input);
                else {
                    var classified=classifyRecorded(request,input,manifest);
                    outcome=classified.outcome(); recordedVerdict=classified.verdict();
                }
            }
            catch(AssessmentFailure failure) { record(seed.analysisId(),Stage.CLASSIFICATION,input.classificationRequestId(),checksum,null,Status.FAILED,failure.kind(),null); throw failure; }
            var ref=artifacts.store(new AssessmentArtifactStore.Artifact(seed.analysisId(),Stage.CLASSIFICATION,input.classificationRequestId(),outcome.requestSha256(),
                outcome.wire()==null?null:outcome.wire().exactRequest(),outcome.wire()==null?null:outcome.wire().providerEnvelope(),outcome.modelVersion(),outcome.promptVersion(),outcome.rawResponse()));
            refs.add(ref);
            requireStage(manifest.classification(),outcome.modelVersion(),outcome.promptVersion(),Stage.CLASSIFICATION);
            record(seed.analysisId(),Stage.CLASSIFICATION,input.classificationRequestId(),checksum,outcome.requestSha256(),Status.RECEIVED,null,ref.value());
            try { verdict=recordedVerdict!=null?recordedVerdict:classificationValidator.validate(input,outcome.response(),request.serverJudgments()); }
            catch(AssessmentFailure failure) { record(seed.analysisId(),Stage.CLASSIFICATION,input.classificationRequestId(),checksum,outcome.requestSha256(),Status.REJECTED,failure.kind(),ref.value()); throw failure; }
            record(seed.analysisId(),Stage.CLASSIFICATION,input.classificationRequestId(),checksum,outcome.requestSha256(),
                verdict.status()==ClassificationResponseValidator.Status.VALIDATED?Status.VALIDATED:Status.REVIEW_REQUIRED,null,ref.value());
            plan=planFactory.create(input,verdict,manifest,request.eligibilitySummary(),request.serverJudgments());
            try { planValidator.validate(plan,input,manifest); }
            catch(AssessmentFailure failure) { record(seed.analysisId(),Stage.PLAN,plan.planId(),checksum,null,Status.REJECTED,failure.kind(),null); throw failure; }
            plans.save(plan,manifest);
            record(seed.analysisId(),Stage.PLAN,plan.planId(),checksum,null,Status.VALIDATED,null,null);
        }
        if(plan.eligibility().reviewRequired() || input.inputCoverage().stream().anyMatch(n->n.kind()==CoverageNote.Kind.UNPROCESSED && n.count()>0))
            return new AssessmentResult(AssessmentResult.Outcome.REVIEW_REQUIRED,checksum,input,verdict,reused,plan,null,refs);
        // 11-17 자격 정보 필요 채점: 서버 자격 요약이 "정보 필요"(회사 정보가 없어 판정 불가)이면 탈락이 아니므로 제출 전 추정(scoring-v6)으로
        // 채점은 한다. 자격 요약은 그대로 남아 추천 그룹(확인 후 검토·보완 필요)과 화면의 "자격 확인 필요"로 드러난다.
        // 참가 제한·원문 검토 필요·조치 필요는 지금처럼 채점하지 않는다.
        boolean infoRequiredEstimate=scoresWithInfoRequired(request,plan,manifest);
        if(request.scoringPolicy()!=null && plan.eligibility().summary()!=JudgmentStatus.SATISFIED && !infoRequiredEstimate)
            return new AssessmentResult(plan.eligibility().summary()==JudgmentStatus.PARTICIPATION_RESTRICTED
                ? AssessmentResult.Outcome.PLAN_BLOCKED : AssessmentResult.Outcome.REVIEW_REQUIRED,checksum,input,verdict,reused,plan,null,refs);
        if(request.scoringPolicy()==null && (plan.status()==ScoringPlan.PlanStatus.BLOCKED || !plan.hasScorableItems()))
            return new AssessmentResult(AssessmentResult.Outcome.PLAN_BLOCKED,checksum,input,verdict,reused,plan,null,refs);
        Map<EvidenceRef,AllowedEvidence> texts=new TreeMap<>(); input.allowedEvidence().forEach(e->texts.put(e.ref(),e));
        // Eligibility context goes to the scoring prompt only when the rubric policy asks for it; the plan carries it for finalization anyway
        // 정성 추정(scoring-v6, 11-16): 정성 항목도 모델이 배점의 65~90% 범위로 채점하고, 보내지 않은 정성 항목은 서버가 최저점을 준다.
        // 추정을 쓰면 정성 비율 경로는 고르지 않는다(두 방식을 섞지 않음)
        boolean estimate=request.scoringPolicy()!=null && QualitativeEstimateBand.applies(manifest.scoring().promptVersion());
        boolean ratio=!estimate && qualitativeRatio(request,manifest,plan,input);
        var scoringRequest=new ScoringProvider.ScoringRequest(request.scoringRequestId(),plan,texts,rubrics.require(plan.rubricVersion()).includeEligibilityContext(),input.officialCriteria(),request.scoringPolicy(),ratio,estimate,
            input.applicationContext().get(AssessmentPromptFactory.NOTICE_DATES_CONTEXT_KEY),
            estimate?EvidenceRecordIndex.from(input):Map.of(),
            // scoring-v6(11-16): 공고 핵심 과업과 고정 프로필의 기업 규모를 참고 문맥으로 함께 보낸다
            estimate?input.tasks():List.of(),
            estimate?input.applicationContext().get(AssessmentPromptFactory.COMPANY_SCALE_CONTEXT_KEY):null,
            // 11-17: 공고 금액(추정가격·배정예산·부가세)을 "해당 사업 규모" 같은 비율 기준의 참고 문맥으로 함께 보낸다
            estimate?input.applicationContext().get(AssessmentPromptFactory.NOTICE_SCALE_CONTEXT_KEY):null);
        if(scoringRequest.modelOfficialItems().isEmpty() && plan.bonusItems().isEmpty() && infoRequiredEstimate)
            // 자격 정보 필요인데 채점할 항목도 없으면 미평가(NOT_SCORED, 자격 충족 전용)가 아니라 지금처럼 자격 결과로 닫는다
            return new AssessmentResult(AssessmentResult.Outcome.REVIEW_REQUIRED,checksum,input,verdict,reused,plan,null,refs);
        if(scoringRequest.modelOfficialItems().isEmpty() && plan.bonusItems().isEmpty()) {
            // 모델에 보낼 항목이 없으면(정성 대상 0개 포함) 부르지 않는다. 결과는 평가 불가뿐이고 저장 단계가 미평가(NOT_SCORED)로 닫는다.
            // 정성 추정(scoring-v6)이어도 서버 최저점을 주지 않는다: 점수는 검증된 채점 호출이 있어야 게시된다(fn_be3_adopted_output)
            var empty=new ScoringResponse(request.scoringRequestId(),plan.planHash(),List.of(),List.of(),List.of());
            var unestimated=!estimate?scoringRequest:new ScoringProvider.ScoringRequest(request.scoringRequestId(),plan,texts,
                rubrics.require(plan.rubricVersion()).includeEligibilityContext(),input.officialCriteria(),request.scoringPolicy(),ratio,false,
                input.applicationContext().get(AssessmentPromptFactory.NOTICE_DATES_CONTEXT_KEY),Map.of(),List.of(),null);
            return new AssessmentResult(AssessmentResult.Outcome.SCORED,checksum,input,verdict,reused,plan,scoringValidator.validate(unestimated,empty),refs,request.scoringPolicy(),ratio,false);
        }
        var provider=ratio?ratioScorer:scorer;
        var stage=ratio?manifest.qualitativeRatio().scoring():manifest.scoring();
        record(seed.analysisId(),Stage.SCORING,request.scoringRequestId(),checksum,null,Status.STARTED,null,null);
        ScoringProvider.ScoringOutcome outcome;
        AssessmentResponseValidator.ValidatedScoring recordedScoring=null;
        try {
            if(request.recorded()==null) outcome=provider.score(scoringRequest);
            else {
                var scored=scoreRecorded(request,scoringRequest,manifest,provider,stage);
                outcome=scored.outcome(); recordedScoring=scored.scoring();
            }
        }
        catch(AssessmentFailure failure) { record(seed.analysisId(),Stage.SCORING,request.scoringRequestId(),checksum,null,Status.FAILED,failure.kind(),null); throw failure; }
        var ref=artifacts.store(new AssessmentArtifactStore.Artifact(seed.analysisId(),Stage.SCORING,request.scoringRequestId(),outcome.requestSha256(),
            outcome.wire()==null?null:outcome.wire().exactRequest(),outcome.wire()==null?null:outcome.wire().providerEnvelope(),outcome.modelVersion(),outcome.promptVersion(),outcome.rawResponse()));
        refs.add(ref);
        requireStage(stage,outcome.modelVersion(),outcome.promptVersion(),Stage.SCORING);
        record(seed.analysisId(),Stage.SCORING,request.scoringRequestId(),checksum,outcome.requestSha256(),Status.RECEIVED,null,ref.value());
        AssessmentResponseValidator.ValidatedScoring scoring;
        try { scoring=recordedScoring!=null?recordedScoring:scoringValidator.validate(scoringRequest,outcome.response()); }
        catch(AssessmentFailure failure) { record(seed.analysisId(),Stage.SCORING,request.scoringRequestId(),checksum,outcome.requestSha256(),Status.REJECTED,failure.kind(),ref.value()); throw failure; }
        record(seed.analysisId(),Stage.SCORING,request.scoringRequestId(),checksum,outcome.requestSha256(),Status.VALIDATED,null,ref.value());
        return new AssessmentResult(AssessmentResult.Outcome.SCORED,checksum,input,verdict,reused,plan,scoring,refs,request.scoringPolicy(),ratio,estimate);
    }

    /**
     * 정성 비율 채점 분기(AI 계약 scoring-qualitative-ratio-v1, 11-12)를 고를지. BE3가 정한다.
     * <ul>
     *   <li>공식 채점 정책이 있는 운영 경로이고, 실행 구성이 비율 단계를 고정했으며, 비율 공급자가 있어야 한다.</li>
     *   <li>봉인된 공식 기준의 전체 잎(정책 검증을 통과한 고정 기준)에 PRICE 외 정량 잎이 없어야 한다. 모델 요청 항목으로 판단하지 않는다.</li>
     *   <li>가산 항목이 있으면 고르지 않는다(v1 계약은 가산 항목 미승인, 빈 배열만).</li>
     * </ul>
     * 정량 잎이 있는 혼합 공고는 기존 점수 방식(정량만 모델, 정성은 평가 불가) 그대로이며 두 방식을 섞지 않는다.
     */
    /**
     * 모델 없이 끝내는 평가(기준 0건): 분류·채점 호출 없이 서버 판정만으로 BLOCKED 계획을 등록하고 빈 채점 결과(SCORED)를
     * 돌려준다. 저장 단계가 미평가(NOT_SCORED)로 닫는다. 자격 요약이 충족이 아니면 {@link #run}과 같은 결과 종류(PLAN_BLOCKED·REVIEW_REQUIRED)로
     * 돌려줘 호출자가 자격 전용 경로로 간다. 같은 입력·구성의 계획이 있으면 재사용한다. 근거가 분류 gate가 아니라 서버 판정에서 왔다는 점은
     * 입력 범위 메모(OMITTED classification)로 남긴다.
     * @param judgmentEvidence 충족 서버 판정 → 판정기가 실제로 센 회사 근거(056 ID)
     */
    public AssessmentResult assessWithoutModel(Request request,Map<UUID,? extends Collection<UUID>> judgmentEvidence) {
        AssessmentTransactionGuard.requireOutside(Stage.PLAN);
        var manifest=request.manifest(); String checksum=manifest.checksum(); var seed=request.seed();
        validateConfiguration(manifest);
        if(!seed.criteriaCatalogVersion().equals(manifest.criteriaCatalogVersion()) || !seed.classificationPolicyVersion().equals(manifest.classificationPolicyVersion())
            || !seed.promptVersion().equals(manifest.classification().promptVersion()))
            throw new AssessmentFailure(Stage.PLAN,AssessmentFailure.Kind.VALIDATION,"Seed input versions differ from the execution manifest");
        if(!seed.officialCriteria().isEmpty() || request.scoringPolicy()!=null)
            throw new AssessmentFailure(Stage.PLAN,AssessmentFailure.Kind.VALIDATION,"The model-free assessment is only for a notice without official criteria");
        if(!request.serverJudgments().keySet().equals(seed.ruleIds()))
            throw new AssessmentFailure(Stage.PLAN,AssessmentFailure.Kind.VALIDATION,"Server judgments must cover every requested rule");
        if(seed.inputCoverage().stream().anyMatch(n->n.kind()==CoverageNote.Kind.UNPROCESSED && n.count()>0))
            throw new AssessmentFailure(Stage.PLAN,AssessmentFailure.Kind.PLAN_NOT_READY,"Required input is unprocessed; publication held");
        // 모델을 부르지 않으므로 전송 예산 선택(selectEvidence)이 없다: 허용 회사 근거를 그대로 둬야 서버 판정 근거가 계획에 봉인된다.
        // 분류를 생략해 자격 근거가 분류 gate가 아니라 서버 판정에서 왔다는 점은 범위 메모로 남긴다
        List<CoverageNote> coverage=new ArrayList<>(seed.inputCoverage());
        coverage.add(new CoverageNote(CoverageNote.Kind.OMITTED,"classification","NO_OFFICIAL_CRITERIA_MODEL_NOT_CALLED",1));
        ClassificationInput input=seed.withEvidence(seed.allowedEvidence(),seed.evidenceSelection(),coverage);
        ScoringPlan plan; boolean reused=false;
        var stored=plans.findReusable(seed.analysisId(),seed.inputHash(),manifest);
        if(stored.isPresent()) {
            plan=stored.get(); planValidator.validate(plan,input,manifest);
            if(!plan.builtWithoutModel() || !plan.eligibility().judgments().equals(request.serverJudgments()) || plan.eligibility().summary()!=request.eligibilitySummary())
                throw new AssessmentFailure(Stage.PLAN,AssessmentFailure.Kind.VALIDATION,"Stored plan differs from the model-free server judgment");
            reused=true;
            record(seed.analysisId(),Stage.PLAN,plan.planId(),checksum,null,Status.REUSED,null,null);
        } else {
            plan=planFactory.createWithoutModel(input,manifest,request.eligibilitySummary(),request.serverJudgments(),judgmentEvidence);
            try { planValidator.validate(plan,input,manifest); }
            catch(AssessmentFailure failure) { record(seed.analysisId(),Stage.PLAN,plan.planId(),checksum,null,Status.REJECTED,failure.kind(),null); throw failure; }
            plans.save(plan,manifest);
            record(seed.analysisId(),Stage.PLAN,plan.planId(),checksum,null,Status.VALIDATED,null,null);
        }
        if(plan.eligibility().summary()!=JudgmentStatus.SATISFIED)
            return new AssessmentResult(plan.eligibility().summary()==JudgmentStatus.PARTICIPATION_RESTRICTED
                ? AssessmentResult.Outcome.PLAN_BLOCKED : AssessmentResult.Outcome.REVIEW_REQUIRED,checksum,input,null,reused,plan,null,List.of());
        Map<EvidenceRef,AllowedEvidence> texts=new TreeMap<>(); input.allowedEvidence().forEach(e->texts.put(e.ref(),e));
        var scoringRequest=new ScoringProvider.ScoringRequest(request.scoringRequestId(),plan,texts,false,List.of(),null);
        var empty=new ScoringResponse(request.scoringRequestId(),plan.planHash(),List.of(),List.of(),List.of());
        return new AssessmentResult(AssessmentResult.Outcome.SCORED,checksum,input,null,reused,plan,scoringValidator.validate(scoringRequest,empty),List.of(),null,false);
    }
    /**
     * 자격 정보 필요 채점(11-17): 공식 채점 정책이 있고 제출 전 추정(scoring-v6)을 쓰는 실행에서, 서버 자격 요약이 정보 필요
     * (COMPANY_INFO_REQUIRED)이면 채점한다. 판정 불가는 탈락이 아니라 회사 정보 보완 대상이기 때문이다.
     */
    static boolean scoresWithInfoRequired(Request request,ScoringPlan plan,AssessmentExecutionManifest manifest) {
        return request.scoringPolicy()!=null && plan.eligibility().summary()==JudgmentStatus.COMPANY_INFO_REQUIRED
            && QualitativeEstimateBand.applies(manifest.scoring().promptVersion());
    }
    private boolean qualitativeRatio(Request request,AssessmentExecutionManifest manifest,ScoringPlan plan,ClassificationInput input) {
        return ratioScorer!=null && manifest.qualitativeRatio()!=null && request.scoringPolicy()!=null && plan.bonusItems().isEmpty()
            && request.scoringPolicy().noNonPriceQuantitativeLeaves(input.officialCriteria());
    }
    private record Classified(ClassificationProvider.ClassificationOutcome outcome,ClassificationResponseValidator.Verdict verdict,AssessmentFailure failure) {}
    private record Scored(ScoringProvider.ScoringOutcome outcome,AssessmentResponseValidator.ValidatedScoring scoring,AssessmentFailure failure) {}
    private static final tools.jackson.databind.json.JsonMapper RESULT_JSON=new tools.jackson.databind.json.JsonMapper();

    /**
     * 원장 경로 분류(11-11): 원장에 응답이 보관된 뒤 같은 점유 안에서 해석·검증한다. 검증에 실패하면 원장에 REJECTED로 남기고
     * 같은 실패를 그대로 던진다(재송신 없음). 원장 결과는 요청 ID·입력 해시(원장 함수가 대조)와 판정 상태다.
     */
    private Classified classifyRecorded(Request request,ClassificationInput input,AssessmentExecutionManifest manifest) {
        var prepared=classifier.prepare(input);
        var scope=new RecordedChatCalls.CallScope(input.analysisId(),CanonicalHashing.sha256(input),manifest,
            input.allowedEvidence().stream().map(AllowedEvidence::ref).toList(),null);
        var classified=request.recorded().complete(prepared.request(),scope,completion->{
            ClassificationProvider.ClassificationOutcome outcome=null;
            try {
                outcome=classifier.outcome(prepared,completion);
                requireStage(manifest.classification(),outcome.modelVersion(),outcome.promptVersion(),Stage.CLASSIFICATION);
                var verdict=classificationValidator.validate(input,outcome.response(),request.serverJudgments());
                var result=RESULT_JSON.createObjectNode();
                result.put("classificationRequestId",input.classificationRequestId().toString());
                result.put("inputHash",input.inputHash());
                result.put("status",verdict.status().name());
                var status=verdict.status()==ClassificationResponseValidator.Status.VALIDATED?RecordedChatCalls.Status.VALIDATED:RecordedChatCalls.Status.REVIEW_REQUIRED;
                return new RecordedChatCalls.Recorded<>(new Classified(outcome,verdict,null),status,result,outcome.rawResponse(),null);
            } catch(AssessmentFailure failure) {
                return new RecordedChatCalls.Recorded<>(new Classified(outcome,null,failure),RecordedChatCalls.Status.REJECTED,null,
                    outcome==null?completion.text():outcome.rawResponse(),failure.kind().name());
            }
        });
        if(classified.failure()!=null) throw classified.failure();
        return classified;
    }

    /**
     * 원장 경로 채점(11-11): 검증한 채점 응답을 원장 결과로 남긴다. 원장 함수가 고정 계획과 대조하고(점수 상한·허용 근거·항목 수),
     * 최종화는 이 결과를 101 모델 출력으로 옮긴다. 검증 실패는 REJECTED로 남기고 같은 실패를 던진다.
     */
    private Scored scoreRecorded(Request request,ScoringProvider.ScoringRequest scoringRequest,AssessmentExecutionManifest manifest,
                                 ScoringProvider scorer,AssessmentExecutionManifest.ProviderStage stage) {
        var prepared=scorer.prepare(scoringRequest);
        var plan=scoringRequest.plan();
        var refs=new java.util.TreeSet<EvidenceRef>(scoringRequest.evidenceTexts().keySet());
        for(var item:plan.officialItems()) refs.addAll(item.allowedEvidence());
        for(var item:plan.bonusItems()) refs.addAll(item.allowedEvidence());
        // 채점 입력 체크섬: 고정 계획 해시와 실은 근거 참조(같은 계획·근거면 같은 값)
        var scope=new RecordedChatCalls.CallScope(plan.analysisId(),CanonicalHashing.sha256(java.util.Map.of("planHash",plan.planHash(),"evidence",refs)),
            manifest,refs,plan.planId());
        var scored=request.recorded().complete(prepared.request(),scope,completion->{
            ScoringProvider.ScoringOutcome outcome=null;
            try {
                outcome=scorer.outcome(prepared,completion);
                requireStage(stage,outcome.modelVersion(),outcome.promptVersion(),Stage.SCORING);
                var scoring=scoringValidator.validate(scoringRequest,outcome.response());
                return new RecordedChatCalls.Recorded<>(new Scored(outcome,scoring,null),RecordedChatCalls.Status.VALIDATED,
                    scoringResult(scoring,plan),outcome.rawResponse(),null);
            } catch(AssessmentFailure failure) {
                return new RecordedChatCalls.Recorded<>(new Scored(outcome,null,failure),RecordedChatCalls.Status.REJECTED,null,
                    outcome==null?completion.text():outcome.rawResponse(),failure.kind().name());
            }
        });
        if(scored.failure()!=null) throw scored.failure();
        return scored;
    }

    /** 원장에 남기는 채점 결과 JSON(fn_be3_llm_scoring_valid가 계획과 대조하는 모양). 추천 이유가 없으면 칸을 남기지 않는다. */
    static tools.jackson.databind.JsonNode scoringResult(ScoringResponse response) {
        var node=(tools.jackson.databind.node.ObjectNode)RESULT_JSON.valueToTree(response);
        if(response.recommendationSummary()==null) node.remove("recommendationSummary");
        return node;
    }

    /**
     * 공식 채점 정책이 있는 실행의 원장 결과(종단 시험 11-12에서 발견). 정책은 정량 항목만 모델에 보내고, 계획의 나머지 평가 가능 항목
     * (정성·최저점 없음)은 검증기가 평가 불가로 채운다. fn_be3_llm_scoring_valid는 계획의 평가 가능 공식 항목마다 점수 하나를 요구하므로
     * 모델 응답만 남기면 늘 거절된다. 계획 순서대로 검증된 점수(모델 점수 + 서버 평가 불가)를 남긴다. 계획 밖 정책 항목(보류된 가격 등)은 넣지 않는다.
     * 정성 비율 분기(11-12)도 같은 모양이다: 점수는 BE3가 배점 × 비율로 계산한 값이고, 비율·사유 코드는 원장에 보관된 원문 응답에 남는다
     * (원장 함수의 항목 칸이 닫혀 있어 비율 칸을 더하지 않는다).
     */
    static tools.jackson.databind.JsonNode scoringResult(AssessmentResponseValidator.ValidatedScoring scoring,ScoringPlan plan) {
        var node=(tools.jackson.databind.node.ObjectNode)scoringResult(scoring.response());
        var official=node.putArray("officialScores");
        for(var item:plan.scorableOfficialItems()) {
            var score=scoring.officialScores().get(item.criterionId().toString());
            if(score!=null) official.add(RESULT_JSON.valueToTree(score));
        }
        return node;
    }

    private ClassificationInput selectEvidence(ClassificationInput seed,AssessmentExecutionManifest manifest,String checksum) {
        List<EvidenceCandidateSelector.Query> queries=new ArrayList<>();
        for(var task:seed.tasks()) queries.add(new EvidenceCandidateSelector.Query("task:"+task.taskId(),String.join(" ",nonNull(task.purpose()),nonNull(task.technology()),nonNull(task.deliverables()),nonNull(task.scope()))));
        for(var criterion:seed.officialCriteria()) queries.add(new EvidenceCandidateSelector.Query("criterion:"+criterion.criterionId(),criterion.title()+" "+criterion.method()));
        List<AllowedEvidence> companyEvidence=seed.allowedEvidence().stream().filter(e->e.ref().domain()==EvidenceDomain.COMPANY).toList();
        EvidenceCandidateSelector.Selection selection;
        try { selection=selector.select(new EvidenceCandidateSelector.SelectionRequest(queries,companyEvidence,manifest.budget().maxCandidatesPerQuery(),manifest.budget().maxQueries())); }
        catch(AssessmentFailure failure) { record(seed.analysisId(),Stage.EVIDENCE_SELECTION,seed.classificationRequestId(),checksum,null,Status.FAILED,failure.kind(),null); throw failure; }
        if(selection.method()!=manifest.evidenceSelection().method() || !selection.selectorVersion().equals(manifest.evidenceSelection().selectorVersion()))
            throw new AssessmentFailure(Stage.EVIDENCE_SELECTION,AssessmentFailure.Kind.VALIDATION,"Selector does not match the fixed execution manifest");
        Set<EvidenceRef> selected=selection.selected();
        var expectedQueries=queries.stream().map(EvidenceCandidateSelector.Query::queryId).collect(java.util.stream.Collectors.toSet());
        var candidates=companyEvidence.stream().map(AllowedEvidence::ref).collect(java.util.stream.Collectors.toSet());
        if(!selection.selectedByQuery().keySet().equals(expectedQueries) || !candidates.containsAll(selected)
            || selection.selectedByQuery().values().stream().anyMatch(refs->refs.size()>manifest.budget().maxCandidatesPerQuery())) {
            throw new AssessmentFailure(Stage.EVIDENCE_SELECTION,AssessmentFailure.Kind.VALIDATION,"Selection differs from the fixed query or evidence bounds");
        }
        List<AllowedEvidence> transmitted=new ArrayList<>();
        for(var evidence:seed.allowedEvidence()) if(evidence.ref().domain()==EvidenceDomain.NOTICE || selected.contains(evidence.ref())) transmitted.add(evidence);
        List<CoverageNote> coverage=new ArrayList<>(seed.inputCoverage()); coverage.addAll(selection.coverage());
        long omitted=companyEvidence.size()-selected.size();
        if(omitted>0) coverage.add(new CoverageNote(CoverageNote.Kind.OMITTED,"company-evidence","NOT_SELECTED_BY_"+selection.method(),(int)omitted));
        return seed.withEvidence(transmitted,new ClassificationInput.EvidenceSelection(selection.method(),selection.selectorVersion(),
            manifest.budget().maxCandidatesPerQuery(),selection.selectedByQuery()),coverage);
    }
    private static void requireStage(AssessmentExecutionManifest.ProviderStage stage,String modelVersion,String promptVersion,Stage at) {
        if(!stage.modelVersion().equals(modelVersion) || !stage.promptVersion().equals(promptVersion))
            throw new AssessmentFailure(at,AssessmentFailure.Kind.VALIDATION,"Provider model/prompt version differs from the fixed manifest");
    }
    private void record(UUID analysisId,Stage stage,UUID requestId,String checksum,String requestSha256,Status status,AssessmentFailure.Kind kind,String artifactRef) {
        executions.record(new ExecutionRecord(analysisId,stage,requestId,checksum,requestSha256,status,kind,artifactRef,clock.instant()));
    }
    public void validateConfiguration(AssessmentExecutionManifest manifest) {
        configurationValidator.validate(manifest);
        classifier.validateConfiguration(manifest.classification(),manifest.budget());
        scorer.validateConfiguration(manifest.scoring(),manifest.budget());
        if(ratioScorer!=null && manifest.qualitativeRatio()!=null) ratioScorer.validateConfiguration(manifest.qualitativeRatio().scoring(),manifest.budget());
    }
    private static String nonNull(String value) { return value==null?"":value; }
}

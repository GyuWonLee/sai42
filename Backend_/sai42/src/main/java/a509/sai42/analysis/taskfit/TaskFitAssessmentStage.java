package a509.sai42.analysis.taskfit;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import a509.sai42.analysis.input.NoticeFixedInputSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import a509.sai42.analysis.eligibility.EligibilityComposer;
import a509.sai42.analysis.eligibility.FilterResultJudge;
import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.rules.AnalysisRules;
import a509.sai42.analysis.taskfit.integration.TaskMatchClient;
import a509.sai42.analysis.taskfit.integration.TaskMatchResponseValidator;

/**
 * Task-fit stage (API 8.6 / 9.6, contract 6.3): a separate step that keeps the TaskMatchClient meaning and never mixes
 * with the official/bonus scoring candidate. Runs outside any transaction: AI match → validation against the fixed
 * request and weights → BE3 decision (eligibility representative, task-fit grade, recommendation group, flags) →
 * sorting basis. The result is what 101/103 need for SUCCEEDED; publication is still the finalization transaction.
 */
public final class TaskFitAssessmentStage {
    /**
     * @param weights fixed S4 weights keyed by the representative 011 id of each core-task key (BE2 review: merged
     *                 requirements are folded into their representative task). Empty when the adopted bundle has no weight
     *                 package; a missing or null weight is a PLAN_NOT_READY hold, never a default. A zero weight is valid input
     * @param filters  112 filter judgments already confirmed by their owners (absence is not exclusion)
     * @param deadline representative deadline for the sorting basis, null when the owner could not decide one
     * @param provenEmptyTasks BE2 고정 입력의 과업 영역이 EMPTY_CONFIRMED(원천 0건 또는 검수 확정 0건)면 true.
     *                 9.6을 부르지 않고 적합도 UNDETERMINED·과업 0으로 판정한다. 요청 과업·가중치가 없어야 한다
     */
    public record Input(TaskMatchClient.Request request,Map<UUID,BigDecimal> weights,EligibilityComposer.Outcome eligibility,
                        List<FilterResultJudge.Status> filters,Instant deadline,AnalysisRules rules,WeightBasis weightBasis,
                        boolean provenEmptyTasks,InputLimit inputLimit) {
        public Input(TaskMatchClient.Request request,Map<UUID,BigDecimal> weights,EligibilityComposer.Outcome eligibility,
                     List<FilterResultJudge.Status> filters,Instant deadline,AnalysisRules rules,WeightBasis weightBasis,boolean provenEmptyTasks) {
            this(request,weights,eligibility,filters,deadline,rules,weightBasis,provenEmptyTasks,null);
        }
        /** 9.6 요청 크기 처리로 줄였을 때의 기록을 붙인다(줄이지 않았으면 null). */
        public Input withInputLimit(InputLimit limit) {
            return new Input(request,weights,eligibility,filters,deadline,rules,weightBasis,provenEmptyTasks,limit);
        }
        public Input(TaskMatchClient.Request request,Map<UUID,BigDecimal> weights,EligibilityComposer.Outcome eligibility,
                     List<FilterResultJudge.Status> filters,Instant deadline,AnalysisRules rules) {
            this(request,weights,eligibility,filters,deadline,rules,null,false);
        }
        public Input(TaskMatchClient.Request request,Map<UUID,BigDecimal> weights,EligibilityComposer.Outcome eligibility,
                     List<FilterResultJudge.Status> filters,Instant deadline,AnalysisRules rules,WeightBasis weightBasis) {
            this(request,weights,eligibility,filters,deadline,rules,weightBasis,false);
        }
        public Input {
            Objects.requireNonNull(request); Objects.requireNonNull(eligibility); Objects.requireNonNull(rules);
            // Null values are kept so that assess() can report them as "not ready" instead of failing here with an NPE.
            weights=weights==null?Map.of():Collections.unmodifiableMap(new LinkedHashMap<>(weights)); filters=List.copyOf(filters);
        }
        public static Input fromFixed(TaskMatchClient.Request request,NoticeFixedInputSource.FixedInput fixed,
                                      EligibilityComposer.Outcome eligibility,List<FilterResultJudge.Status> filters,
                                      Instant deadline,AnalysisRules rules) {
            Set<UUID> expected=new HashSet<>();
            fixed.tasks().forEach(task -> expected.add(task.taskId()));
            Set<UUID> requested=new HashSet<>();
            request.tasks().forEach(task -> requested.add(task.id()));
            if(!request.noticeVersionId().equals(fixed.noticeVersionId()) || !requested.equals(expected)
                || expected.size()!=fixed.tasks().size() || requested.size()!=request.tasks().size()) {
                throw new AssessmentFailure(AssessmentFailure.Stage.PLAN,AssessmentFailure.Kind.VALIDATION,"Task request differs from the fixed adoption");
            }
            // 고정 과업에 채택 근거(evidenceSpanIds)가 있으면 9.6 허용 공고 근거는 정확히 그 집합이다.
            // 아직 비어 있으면(BE2 칸 채우기 전) 기존 방식(1단계 추출 인용)을 그대로 둔다.
            Map<UUID,List<UUID>> fixedEvidence=new HashMap<>();
            fixed.tasks().forEach(task -> fixedEvidence.put(task.taskId(),task.evidenceSpanIds()));
            for(var task:request.tasks()) {
                var allowed=fixedEvidence.get(task.id());
                if(!allowed.isEmpty() && !new HashSet<>(allowed).equals(task.noticeEvidenceIds())) {
                    throw new AssessmentFailure(AssessmentFailure.Stage.PLAN,AssessmentFailure.Kind.VALIDATION,"Task evidence differs from the fixed adoption");
                }
            }
            Map<UUID,BigDecimal> weights=new LinkedHashMap<>();
            WeightBasis basis=null;
            for(var weight:fixed.weights()) {
                if(!expected.contains(weight.taskId()) || weights.containsKey(weight.taskId())) {
                    throw new AssessmentFailure(AssessmentFailure.Stage.PLAN,AssessmentFailure.Kind.VALIDATION,"Unexpected or duplicate fixed weight");
                }
                weights.put(weight.taskId(),weight.weight());
                var current=new WeightBasis(weight.basis(),weight.weightVersion());
                if(basis!=null && !basis.equals(current)) {
                    throw new AssessmentFailure(AssessmentFailure.Stage.PLAN,AssessmentFailure.Kind.VALIDATION,"Inconsistent fixed weight identity");
                }
                basis=current;
            }
            boolean provenEmpty=fixed.tasksArea().status()==NoticeFixedInputSource.AreaStatus.EMPTY_CONFIRMED;
            return new Input(request,weights,eligibility,filters,deadline,rules,basis,provenEmpty);
        }
    }
    public record WeightBasis(String weightMode,String policyVersion) {}
    /**
     * 9.6 요청 크기 처리 기록(task-match-input-budget-v1): 전체 실적 수·보낸 실적 수·설명을 줄인 실적 수. 줄였을 때만 있다.
     * 101 result_summary_json의 task_match_input으로 남고 8.2가 "설명 일부 축약"·"일부 실적 제외"를 구분해 안내한다.
     */
    public record InputLimit(String ruleVersion,int totalProjects,int sentProjects,int shortenedProjects) {
        public InputLimit {
            if(ruleVersion==null || ruleVersion.isBlank() || sentProjects<0 || shortenedProjects<0 || sentProjects>totalProjects || shortenedProjects>sentProjects
                || sentProjects==totalProjects && shortenedProjects==0) throw new IllegalArgumentException("Input limit record needs a reduction");
        }
        public boolean projectsExcluded() { return sentProjects<totalProjects; }
    }
    public record Assessment(List<TaskRelevance> relevances,AnalysisDecisionService.Decision decision,Map<String,Object> sortingBasis,
                             String modelVersion,String promptVersion,String rulesVersion,String rulesChecksum,WeightBasis weightBasis,
                             InputLimit inputLimit) {
        public Assessment(List<TaskRelevance> relevances,AnalysisDecisionService.Decision decision,Map<String,Object> sortingBasis,
                          String modelVersion,String promptVersion,String rulesVersion,String rulesChecksum,WeightBasis weightBasis) {
            this(relevances,decision,sortingBasis,modelVersion,promptVersion,rulesVersion,rulesChecksum,weightBasis,null);
        }
        public Assessment {
            Objects.requireNonNull(decision); relevances=List.copyOf(relevances); sortingBasis=Collections.unmodifiableMap(new LinkedHashMap<>(sortingBasis));
            if(modelVersion==null || modelVersion.isBlank() || promptVersion==null || promptVersion.isBlank()) throw new IllegalArgumentException("Task-match model/prompt version required");
            if(rulesVersion==null || rulesChecksum==null) throw new IllegalArgumentException("Rules identity required");
        }
    }
    private final TaskMatchClient client; private final TaskMatchResponseValidator validator=new TaskMatchResponseValidator();
    private final AnalysisDecisionService decisions=new AnalysisDecisionService(); private final SortingBasisFactory sorting=new SortingBasisFactory();
    public TaskFitAssessmentStage(TaskMatchClient client) { this.client=Objects.requireNonNull(client); }

    /** 9.6 호출 없이 쓰는 모델·프롬프트 표기(증명된 빈 과업). */
    public static final String NOT_CALLED = "NOT_CALLED";

    public Assessment assess(Input input) {
        if(TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("Task-fit assessment must run outside a transaction");
        // Checked before the paid/remote match call: no weight package, a task without a weight or a null weight is not ready.
        Set<UUID> taskIds=new HashSet<>(); input.request().tasks().forEach(t->taskIds.add(t.id()));
        if(input.provenEmptyTasks()) return provenEmpty(input,taskIds);
        // 참가 제한(11-11 확정): 회사 정보를 보완해도 바뀌지 않고 추천 목록에도 나오지 않으므로 유료 9.6을 부르지 않는다(103 0행)
        if(AnalysisDecisionService.participationRestricted(input.eligibility(),input.filters())) return notRunParticipationRestricted(input);
        if(taskIds.isEmpty())
            throw new AssessmentFailure(AssessmentFailure.Stage.PLAN,AssessmentFailure.Kind.PLAN_NOT_READY,"Task selection boundary needs an approved policy");
        if(!input.weights().keySet().equals(taskIds) || input.weights().values().stream().anyMatch(Objects::isNull))
            throw new AssessmentFailure(AssessmentFailure.Stage.PLAN,AssessmentFailure.Kind.PLAN_NOT_READY,"WEIGHTS_NOT_READY: fixed task weights are missing for the selected tasks");
        TaskMatchClient.Response response=client.match(input.request());
        if(response==null || response.modelVersion()==null || response.modelVersion().isBlank() || response.promptVersion()==null || response.promptVersion().isBlank())
            throw new AssessmentFailure(AssessmentFailure.Stage.SCORING,AssessmentFailure.Kind.MALFORMED,"Task-match response lacks model/prompt identity");
        List<TaskRelevance> relevances;
        try { relevances=validator.validateForTaskMatching(input.request(),response,input.weights()); }
        catch(IllegalArgumentException ex) { throw new AssessmentFailure(AssessmentFailure.Stage.SCORING,AssessmentFailure.Kind.VALIDATION,"Task-match response rejected: "+ex.getMessage()); }
        AnalysisDecisionService.Decision decision;
        try { decision=decisions.decide(input.eligibility(),input.filters(),relevances,input.rules()); }
        catch(IllegalStateException ex) {
            // An unapproved task-fit boundary must not silently become a grade.
            throw new AssessmentFailure(AssessmentFailure.Stage.PLAN,AssessmentFailure.Kind.PLAN_NOT_READY,"Task selection boundary needs an approved policy");
        }
        var basis=sorting.create(decision.group(),decision.taskFit(),decision.confirmationRatio(),input.deadline());
        return new Assessment(relevances,decision,basis,response.modelVersion(),response.promptVersion(),input.rules().version(),input.rules().checksum(),input.weightBasis(),
            input.inputLimit());
    }

    /**
     * 증명된 빈 과업: 9.6 호출 없음·103 0행·적합도 UNDETERMINED. 자격·112 필터 판정은 그대로 반영한다.
     * 최종화가 101 사유 {@link TaskFitCalculator#NO_CORE_TASKS}와 BE2 증명을 잠금 아래 다시 확인한다.
     */
    /** 참가 제한: 9.6 호출 없음·103 0행·적합도 UNDETERMINED(과업 0·비교 0). 최종화가 101 자격 요약과 함께 다시 확인한다. */
    private Assessment notRunParticipationRestricted(Input input) {
        var decision=decisions.decideWithoutTaskFit(input.eligibility(),input.filters(),input.rules());
        var basis=sorting.create(decision.group(),decision.taskFit(),decision.confirmationRatio(),input.deadline());
        return new Assessment(List.of(),decision,basis,NOT_CALLED,NOT_CALLED,input.rules().version(),input.rules().checksum(),input.weightBasis());
    }

    private Assessment provenEmpty(Input input,Set<UUID> taskIds) {
        if(!taskIds.isEmpty() || !input.weights().isEmpty())
            throw new AssessmentFailure(AssessmentFailure.Stage.PLAN,AssessmentFailure.Kind.VALIDATION,"Proven empty task area cannot carry tasks or weights");
        var decision=decisions.decide(input.eligibility(),input.filters(),List.of(),input.rules(),true);
        var basis=sorting.create(decision.group(),decision.taskFit(),decision.confirmationRatio(),input.deadline());
        return new Assessment(List.of(),decision,basis,NOT_CALLED,NOT_CALLED,input.rules().version(),input.rules().checksum(),null);
    }
}

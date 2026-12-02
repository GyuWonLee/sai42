package a509.sai42.analysis.taskfit;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import a509.sai42.analysis.eligibility.EligibilityComposer;
import a509.sai42.analysis.eligibility.FilterResultJudge;
import a509.sai42.analysis.eligibility.JudgmentStatus;
import a509.sai42.analysis.input.NoticeFixedInputSource;
import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.rules.AnalysisRules;
import a509.sai42.analysis.taskfit.integration.TaskMatchClient;
import a509.sai42.analysis.taskfit.TaskRelevance.Relevance;
import a509.sai42.common.domain.DataBasis;
import static org.junit.jupiter.api.Assertions.*;

class TaskFitAssessmentStageTest {
    final UUID company=UUID.randomUUID(),profile=UUID.randomUUID(),notice=UUID.randomUUID(),taskA=UUID.randomUUID(),taskB=UUID.randomUUID(),
        project=UUID.randomUUID(),evidence=UUID.randomUUID(),ruleA=UUID.randomUUID();
    final AnalysisRules rules=new AnalysisRules("task-fit-v1","c".repeat(64),new BigDecimal("0.5"),new BigDecimal("0.7"),new BigDecimal("0.4"),
        Map.of("DIRECT",BigDecimal.ONE,"PARTIAL",new BigDecimal("0.6"),"INDIRECT",new BigDecimal("0.3"),"NO_EVIDENCE",BigDecimal.ZERO));
    TaskMatchClient.Request request(List<TaskMatchClient.Task> tasks) {
        return new TaskMatchClient.Request(company,DataBasis.COMPANY_SHARED,profile,3,notice,tasks,
            List.of(new TaskMatchClient.Project(project,"검색 시스템 구축","Elasticsearch 기반","G2B_AWARD",Set.of(evidence))),true);
    }
    List<TaskMatchClient.Task> tasks() { return List.of(new TaskMatchClient.Task(taskA,"검색 구축",Set.of()),new TaskMatchClient.Task(taskB,"운영 교육",Set.of())); }
    EligibilityComposer.Outcome satisfied() {
        return new EligibilityComposer.Outcome(JudgmentStatus.SATISFIED,Map.of(ruleA,JudgmentStatus.SATISFIED),1,false,false,BigDecimal.ONE);
    }
    TaskMatchClient scripted(TaskMatchClient.Response response) { return request->response; }
    TaskMatchClient.Match match(UUID task,boolean comparable,Relevance relevance,String reason) {
        return new TaskMatchClient.Match(task,comparable,relevance,reason,Set.of(),comparable && relevance!=Relevance.NO_EVIDENCE?Set.of(evidence):Set.of(),Set.of());
    }

    @Test void validatedMatchesBecomeGradeGroupAndSortingBasisWithoutAnyModelScore() {
        var stage=new TaskFitAssessmentStage(scripted(new TaskMatchClient.Response(List.of(match(taskA,true,Relevance.DIRECT,null),match(taskB,true,Relevance.PARTIAL,null)),"tm-model","tm-prompt")));
        var input=new TaskFitAssessmentStage.Input(request(tasks()),Map.of(taskA,new BigDecimal("0.7"),taskB,new BigDecimal("0.3")),satisfied(),List.of(),Instant.parse("2026-12-01T00:00:00Z"),rules);
        var out=stage.assess(input);
        assertEquals(TaskFitCalculator.Grade.HIGH,out.decision().taskFit().grade());
        assertEquals(RecommendationGroupResolver.Group.PRIORITY_REVIEW,out.decision().group());
        assertEquals(0,new BigDecimal("0.8800").compareTo(out.decision().taskFit().sortingScore()));
        assertEquals(out.decision().taskFit().sortingScore(),out.sortingBasis().get("task_fit_score"));
        assertNull(out.sortingBasis().get("eligibility_confirmation_ratio"));
        assertEquals("tm-model",out.modelVersion());assertEquals("task-fit-v1",out.rulesVersion());
        assertEquals(2,out.relevances().size());
    }
    /** 11-11 확정: 참가 제한(112 EXCLUDED 또는 자격 요약 참가 제한)이면 9.6을 부르지 않고 과업 적합도를 의도적으로 실행하지 않는다. */
    @Test void participationRestrictionSkipsTheTaskMatchCallAndLeavesTaskFitUndetermined() {
        var stage=new TaskFitAssessmentStage(request -> fail("A participation restriction must not call 9.6"));
        var byFilter=new TaskFitAssessmentStage.Input(request(tasks()),Map.of(taskA,BigDecimal.ONE,taskB,BigDecimal.ONE),satisfied(),List.of(FilterResultJudge.Status.EXCLUDED),null,rules);
        var restricted=new EligibilityComposer.Outcome(JudgmentStatus.PARTICIPATION_RESTRICTED,Map.of(ruleA,JudgmentStatus.PARTICIPATION_RESTRICTED),1,false,false,BigDecimal.ONE);
        var byEligibility=new TaskFitAssessmentStage.Input(request(tasks()),Map.of(taskA,BigDecimal.ONE,taskB,BigDecimal.ONE),restricted,List.of(),null,rules);
        for(var input:List.of(byFilter,byEligibility)) {
            var out=stage.assess(input);
            assertEquals(RecommendationGroupResolver.Group.EXCLUDED_ELIGIBILITY,out.decision().group());
            assertEquals(JudgmentStatus.PARTICIPATION_RESTRICTED,out.decision().eligibility());
            assertTrue(out.relevances().isEmpty(),"103 0행");
            assertEquals(TaskFitCalculator.Grade.UNDETERMINED,out.decision().taskFit().grade());
            assertEquals(TaskFitCalculator.State.NOT_RUN_PARTICIPATION_RESTRICTED,out.decision().taskFit().state());
            assertEquals(0,out.decision().taskFit().totalTaskCount());assertEquals(0,out.decision().taskFit().comparableTaskCount());
            assertEquals(TaskFitAssessmentStage.NOT_CALLED,out.modelVersion());
        }
    }
    @Test void nonComparableReasonsAreKeptAndCountedOnlyInTheDenominator() {
        var stage=new TaskFitAssessmentStage(scripted(new TaskMatchClient.Response(List.of(match(taskA,true,Relevance.DIRECT,null),match(taskB,false,null,"NOTICE_TEXT_AMBIGUOUS")),"tm-model","tm-prompt")));
        var input=new TaskFitAssessmentStage.Input(request(tasks()),Map.of(taskA,BigDecimal.ONE,taskB,BigDecimal.ONE),satisfied(),List.of(),null,rules);
        var out=stage.assess(input);
        assertEquals("NOTICE_TEXT_AMBIGUOUS",out.relevances().get(1).nonComparableReason());
        assertEquals(1,out.decision().taskFit().comparableTaskCount());assertEquals(2,out.decision().taskFit().totalTaskCount());
        // 비교 가능 비율 0.5는 판정한다(0.5 미만만 UNDETERMINED)
        assertEquals(TaskFitCalculator.State.CALCULATED,out.decision().taskFit().state());
    }
    @Test void incompleteOrUnidentifiedResponsesFailTheStageInsteadOfBecomingZeroRelevance() {
        var incomplete=new TaskFitAssessmentStage(scripted(new TaskMatchClient.Response(List.of(match(taskA,true,Relevance.DIRECT,null)),"tm-model","tm-prompt")));
        var input=new TaskFitAssessmentStage.Input(request(tasks()),Map.of(taskA,BigDecimal.ONE,taskB,BigDecimal.ONE),satisfied(),List.of(),null,rules);
        assertEquals(AssessmentFailure.Kind.VALIDATION,assertThrows(AssessmentFailure.class,()->incomplete.assess(input)).kind());
        var unidentified=new TaskFitAssessmentStage(scripted(new TaskMatchClient.Response(List.of(),"","tm-prompt")));
        assertEquals(AssessmentFailure.Kind.MALFORMED,assertThrows(AssessmentFailure.class,()->unidentified.assess(input)).kind());
    }
    @Test void zeroSelectedTasksIsAPolicyHoldNotAGrade() {
        var stage=new TaskFitAssessmentStage(request -> fail("Empty tasks must not call 9.6"));
        var input=new TaskFitAssessmentStage.Input(request(List.of()),Map.of(),satisfied(),List.of(),null,rules);
        assertEquals(AssessmentFailure.Kind.PLAN_NOT_READY,assertThrows(AssessmentFailure.class,()->stage.assess(input)).kind());
    }
    /** BE2 11-08 합의: 증명된 빈 과업은 9.6 없이 UNDETERMINED·과업 0, 자격 판정은 그대로 반영한다. */
    @Test void provenEmptyTaskAreaSkips96AndBecomesUndeterminedWithEligibilityKept() {
        var stage=new TaskFitAssessmentStage(request -> fail("A proven empty task area must not call 9.6"));
        var empty = new NoticeFixedInputSource.Area(NoticeFixedInputSource.AreaStatus.EMPTY_CONFIRMED,UUID.randomUUID());
        var fixed = new NoticeFixedInputSource.FixedInput(notice,1,UUID.randomUUID(),2,"bundle-hash",
            empty,List.of(),empty,List.of(),List.of(),empty,List.of(),List.of());
        var input = TaskFitAssessmentStage.Input.fromFixed(request(List.of()),fixed,satisfied(),List.of(),null,rules);
        assertTrue(input.provenEmptyTasks());
        var assessment=stage.assess(input);
        assertTrue(assessment.relevances().isEmpty());
        assertEquals(TaskFitCalculator.Grade.UNDETERMINED,assessment.decision().taskFit().grade());
        assertEquals(TaskFitCalculator.State.PROVEN_NO_CORE_TASKS,assessment.decision().taskFit().state());
        assertEquals(0,assessment.decision().taskFit().totalTaskCount());
        assertEquals(JudgmentStatus.SATISFIED,assessment.decision().eligibility());
        assertEquals(RecommendationGroupResolver.Group.ENRICHMENT_REQUIRED,assessment.decision().group());
        assertEquals(TaskFitAssessmentStage.NOT_CALLED,assessment.modelVersion());
        assertNull(assessment.sortingBasis().get("task_fit_score"));
        // 112 제외는 빈 과업이어도 그대로 참여 제한이다
        var excluded=stage.assess(new TaskFitAssessmentStage.Input(request(List.of()),Map.of(),satisfied(),
            List.of(FilterResultJudge.Status.EXCLUDED),null,rules,null,true));
        assertEquals(JudgmentStatus.PARTICIPATION_RESTRICTED,excluded.decision().eligibility());
        // 빈 과업 표시인데 과업이 실려 오면 계약 위반
        assertEquals(AssessmentFailure.Kind.VALIDATION,assertThrows(AssessmentFailure.class,()->stage.assess(
            new TaskFitAssessmentStage.Input(request(tasks()),Map.of(taskA,BigDecimal.ONE,taskB,BigDecimal.ONE),satisfied(),List.of(),null,rules,null,true))).kind());
    }
    @Test void fixedAdoptionCarriesEqualWeightsAndRejectsOtherRepresentativeIds() {
        var ready = new NoticeFixedInputSource.Area(NoticeFixedInputSource.AreaStatus.READY_DATA,null);
        var empty = new NoticeFixedInputSource.Area(NoticeFixedInputSource.AreaStatus.EMPTY_CONFIRMED,UUID.randomUUID());
        var fixed = new NoticeFixedInputSource.FixedInput(notice,1,UUID.randomUUID(),2,"bundle-hash",
            empty,List.of(),empty,List.of(),List.of(),ready,
            List.of(new NoticeFixedInputSource.CoreTask(taskA,"검색 구축",null,null,null),
                    new NoticeFixedInputSource.CoreTask(taskB,"운영 교육",null,null,null)),
            List.of(new NoticeFixedInputSource.TaskWeight(taskA,BigDecimal.ONE,"equal-weight/v1","EQUAL"),
                    new NoticeFixedInputSource.TaskWeight(taskB,BigDecimal.ONE,"equal-weight/v1","EQUAL")));
        var input = TaskFitAssessmentStage.Input.fromFixed(request(tasks()),fixed,satisfied(),List.of(),null,rules);
        assertEquals(Map.of(taskA,BigDecimal.ONE,taskB,BigDecimal.ONE),input.weights());
        assertEquals(new TaskFitAssessmentStage.WeightBasis("EQUAL","equal-weight/v1"),input.weightBasis());
        var other = request(List.of(tasks().getFirst(),new TaskMatchClient.Task(UUID.randomUUID(),"운영 교육",Set.of())));
        assertEquals(AssessmentFailure.Kind.VALIDATION,assertThrows(AssessmentFailure.class,
            () -> TaskFitAssessmentStage.Input.fromFixed(other,fixed,satisfied(),List.of(),null,rules)).kind());
    }
    /** 고정 과업의 evidenceSpanIds가 있으면 9.6 허용 공고 근거는 정확히 그 집합, 없으면 기존 방식 유지. */
    @Test void fixedTaskEvidenceBoundsTheMatchRequestOnceBe2FillsIt() {
        var ready = new NoticeFixedInputSource.Area(NoticeFixedInputSource.AreaStatus.READY_DATA,null);
        var empty = new NoticeFixedInputSource.Area(NoticeFixedInputSource.AreaStatus.EMPTY_CONFIRMED,UUID.randomUUID());
        UUID span1=UUID.fromString("ffffffff-0000-4000-8000-000000000001"), span2=UUID.fromString("00000000-0000-4000-8000-000000000002");
        var task=new NoticeFixedInputSource.CoreTask(taskA,"검색 구축",null,null,null,List.of(span1,span2,span1));
        assertEquals(List.of(span2,span1),task.evidenceSpanIds(),"중복 제거, 소문자 문자열 오름차순");
        assertEquals(List.of(),new NoticeFixedInputSource.CoreTask(taskB,"운영 교육",null,null,null).evidenceSpanIds());
        assertEquals(List.of(),new NoticeFixedInputSource.CoreTask(taskB,"운영 교육",null,null,null,null).evidenceSpanIds(),"JSON에 칸이 없으면 빈 목록");
        assertThrows(NullPointerException.class,()->new NoticeFixedInputSource.CoreTask(taskB,"x",null,null,null,Arrays.asList(span1,null)));
        var fixed = new NoticeFixedInputSource.FixedInput(notice,1,UUID.randomUUID(),2,"bundle-hash",
            empty,List.of(),empty,List.of(),List.of(),ready,
            List.of(task,new NoticeFixedInputSource.CoreTask(taskB,"운영 교육",null,null,null)),
            List.of(new NoticeFixedInputSource.TaskWeight(taskA,BigDecimal.ONE,"equal-weight/v1","EQUAL"),
                    new NoticeFixedInputSource.TaskWeight(taskB,BigDecimal.ONE,"equal-weight/v1","EQUAL")));
        var bounded=request(List.of(new TaskMatchClient.Task(taskA,"검색 구축",Set.of(span1,span2)),new TaskMatchClient.Task(taskB,"운영 교육",Set.of(evidence))));
        assertDoesNotThrow(()->TaskFitAssessmentStage.Input.fromFixed(bounded,fixed,satisfied(),List.of(),null,rules),
            "근거가 빈 과업(taskB)은 기존 방식 그대로");
        var widened=request(List.of(new TaskMatchClient.Task(taskA,"검색 구축",Set.of(span1,span2,evidence)),new TaskMatchClient.Task(taskB,"운영 교육",Set.of())));
        var failure=assertThrows(AssessmentFailure.class,()->TaskFitAssessmentStage.Input.fromFixed(widened,fixed,satisfied(),List.of(),null,rules));
        assertEquals(AssessmentFailure.Kind.VALIDATION,failure.kind());
        assertTrue(failure.getMessage().contains("Task evidence"));
        assertEquals(NoticeFixedInputSource.AreaStatus.NOT_READY,new NoticeFixedInputSource.Area(NoticeFixedInputSource.AreaStatus.NOT_READY,null,
            NoticeFixedInputSource.TaskAreaReason.TASK_EVIDENCE_EMPTY,null).status());
        assertThrows(IllegalArgumentException.class,()->new NoticeFixedInputSource.Area(NoticeFixedInputSource.AreaStatus.EMPTY_CONFIRMED,UUID.randomUUID(),
            NoticeFixedInputSource.TaskAreaReason.TASK_EVIDENCE_EMPTY,null),"TASK_EVIDENCE_EMPTY는 보류(NOT_READY)여야 한다");
    }
    @Test void missingWeightPackageOrPartialOrNullWeightsHoldBeforeTheMatchCall() {
        int[] calls={0};
        TaskMatchClient counting=request->{calls[0]++;return new TaskMatchClient.Response(List.of(),"tm-model","tm-prompt");};
        var stage=new TaskFitAssessmentStage(counting);
        Map<UUID,BigDecimal> nullWeight=new HashMap<>(); nullWeight.put(taskA,BigDecimal.ONE); nullWeight.put(taskB,null);
        for(Map<UUID,BigDecimal> weights:List.of(Map.<UUID,BigDecimal>of(),Map.of(taskA,BigDecimal.ONE),nullWeight)) {
            var input=new TaskFitAssessmentStage.Input(request(tasks()),weights,satisfied(),List.of(),null,rules);
            var failure=assertThrows(AssessmentFailure.class,()->stage.assess(input));
            assertEquals(AssessmentFailure.Kind.PLAN_NOT_READY,failure.kind());
            assertTrue(failure.getMessage().contains("WEIGHTS_NOT_READY"));
        }
        assertEquals(0,calls[0]);
        assertThrows(AssessmentFailure.class,()->stage.assess(new TaskFitAssessmentStage.Input(request(tasks()),null,satisfied(),List.of(),null,rules)));
    }
    @Test void stageRefusesToRunInsideATransaction() {
        var stage=new TaskFitAssessmentStage(scripted(new TaskMatchClient.Response(List.of(),"tm-model","tm-prompt")));
        var input=new TaskFitAssessmentStage.Input(request(tasks()),Map.of(taskA,BigDecimal.ONE,taskB,BigDecimal.ONE),satisfied(),List.of(),null,rules);
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try { assertThrows(IllegalStateException.class,()->stage.assess(input)); }
        finally { TransactionSynchronizationManager.setActualTransactionActive(false); }
    }
}

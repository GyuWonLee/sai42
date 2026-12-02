package a509.sai42.analysis.taskfit;
import java.math.*;
import java.util.*;
import a509.sai42.analysis.rules.AnalysisRules;

public final class TaskFitCalculator {
    public enum Grade { HIGH, MEDIUM, LOW, UNDETERMINED }
    /** PROVEN_NO_CORE_TASKS: BE2가 증명한 빈 과업(EMPTY_CONFIRMED) — 9.6 없이 UNDETERMINED, 101 사유 NO_CORE_TASKS. */
    /** NOT_RUN_PARTICIPATION_RESTRICTED: 참가 제한이라 과업 적합도를 의도적으로 실행하지 않음(11-11 확정) — 9.6 없이 UNDETERMINED, 103 0행. */
    public enum State { CALCULATED, INSUFFICIENT_COMPARABLE_TASKS, ZERO_TASK_POLICY_REQUIRED, ZERO_COMPARABLE_WEIGHT, PROVEN_NO_CORE_TASKS,
        NOT_RUN_PARTICIPATION_RESTRICTED }
    /** 101 primary_reason 값. 최종화가 이 사유와 빈 과업 증명을 함께 확인하고, 추천 목록 조회는 이 사유를 뺀다. */
    public static final String NO_CORE_TASKS = "NO_CORE_TASKS";
    /** 증명된 빈 과업: 선택 과업이 없고 비교도 없다. 정책 미정(ZERO_TASK_POLICY_REQUIRED)과 구분한다. */
    public Outcome provenEmpty() { return unknown(0,0,null,State.PROVEN_NO_CORE_TASKS); }
    /** 참가 제한: 과업 적합도 의도적 미실행. 과업·비교 수는 0이고 점수가 없다(최종화가 103 0행과 함께 확인). */
    public Outcome notRunParticipationRestricted() { return unknown(0,0,null,State.NOT_RUN_PARTICIPATION_RESTRICTED); }
    public record Outcome(Grade grade, BigDecimal sortingScore, int comparableTaskCount,
                          int totalTaskCount, BigDecimal coverage, State state) {
        public boolean requiresPolicyDecision() { return state==State.ZERO_TASK_POLICY_REQUIRED; }
    }
    public Outcome calculate(List<TaskRelevance> tasks,AnalysisRules rules) {
        Objects.requireNonNull(rules); tasks=List.copyOf(tasks);
        if(tasks.stream().map(TaskRelevance::taskId).distinct().count()!=tasks.size())
            throw new IllegalArgumentException("Duplicate selected task");
        int total=tasks.size(), count=(int)tasks.stream().filter(TaskRelevance::comparable).count();
        if(total==0) return unknown(0,0,null,State.ZERO_TASK_POLICY_REQUIRED);
        BigDecimal coverage=BigDecimal.valueOf(count).divide(BigDecimal.valueOf(total),4,RoundingMode.HALF_UP);
        if(BigDecimal.valueOf(count).compareTo(rules.minComparableRatio().multiply(BigDecimal.valueOf(total)))<0)
            return unknown(count,total,coverage,State.INSUFFICIENT_COMPARABLE_TASKS);
        BigDecimal numerator=BigDecimal.ZERO,denominator=BigDecimal.ZERO;
        for(var task:tasks) if(task.comparable()) {
            BigDecimal relevance=rules.relevance().get(task.relevance().name());
            if(relevance==null) throw new IllegalArgumentException("Missing registered relevance value");
            numerator=numerator.add(task.weight().multiply(relevance)); denominator=denominator.add(task.weight());
        }
        // DB-05 confirmed: an explicit zero is valid input; a zero denominator is UNDETERMINED, not an unapproved policy.
        if(denominator.signum()==0) return unknown(count,total,coverage,State.ZERO_COMPARABLE_WEIGHT);
        Grade grade=numerator.compareTo(denominator.multiply(rules.highThreshold()))>=0?Grade.HIGH:
            numerator.compareTo(denominator.multiply(rules.mediumThreshold()))>=0?Grade.MEDIUM:Grade.LOW;
        return new Outcome(grade,numerator.divide(denominator,4,RoundingMode.HALF_UP),count,total,coverage,State.CALCULATED);
    }
    private Outcome unknown(int comparable,int total,BigDecimal coverage,State state) {
        return new Outcome(Grade.UNDETERMINED,null,comparable,total,coverage,state);
    }
}

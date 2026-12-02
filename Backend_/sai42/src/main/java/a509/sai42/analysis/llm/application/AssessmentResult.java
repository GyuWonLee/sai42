package a509.sai42.analysis.llm.application;
import java.util.*;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.analysis.llm.persistence.AssessmentArtifactStore.ArtifactRef;
/**
 * Outcome of one assessment run. Scores stay as candidate figures; nothing here is published or fed into the
 * current task-fit grouping, which keeps its own TaskMatch path.
 */
public record AssessmentResult(Outcome outcome,String manifestChecksum,ClassificationInput input,ClassificationResponseValidator.Verdict classification,
                               boolean planReused,ScoringPlan plan,AssessmentResponseValidator.ValidatedScoring scoring,List<ArtifactRef> artifacts,
                               OfficialScoringPolicy scoringPolicy,boolean qualitativeRatio,boolean qualitativeEstimate) {
    /** 정성 추정 범위(scoring-v6)를 쓰지 않은 결과. */
    public AssessmentResult(Outcome outcome,String manifestChecksum,ClassificationInput input,ClassificationResponseValidator.Verdict classification,
                            boolean planReused,ScoringPlan plan,AssessmentResponseValidator.ValidatedScoring scoring,List<ArtifactRef> artifacts,
                            OfficialScoringPolicy scoringPolicy,boolean qualitativeRatio) {
        this(outcome,manifestChecksum,input,classification,planReused,plan,scoring,artifacts,scoringPolicy,qualitativeRatio,false);
    }
    /** 점수 방식 채점(정성 비율 분기 아님). */
    public AssessmentResult(Outcome outcome,String manifestChecksum,ClassificationInput input,ClassificationResponseValidator.Verdict classification,
                            boolean planReused,ScoringPlan plan,AssessmentResponseValidator.ValidatedScoring scoring,List<ArtifactRef> artifacts,
                            OfficialScoringPolicy scoringPolicy) {
        this(outcome,manifestChecksum,input,classification,planReused,plan,scoring,artifacts,scoringPolicy,false);
    }
    public AssessmentResult(Outcome outcome,String manifestChecksum,ClassificationInput input,ClassificationResponseValidator.Verdict classification,
                            boolean planReused,ScoringPlan plan,AssessmentResponseValidator.ValidatedScoring scoring,List<ArtifactRef> artifacts) {
        this(outcome,manifestChecksum,input,classification,planReused,plan,scoring,artifacts,null);
    }
    public enum Outcome { SCORED, PLAN_BLOCKED, REVIEW_REQUIRED }
    public AssessmentResult { Objects.requireNonNull(outcome); Objects.requireNonNull(manifestChecksum); Objects.requireNonNull(input); Objects.requireNonNull(plan); artifacts=List.copyOf(artifacts);
        if((outcome==Outcome.SCORED)!=(scoring!=null)) throw new IllegalArgumentException("SCORED outcome needs validated scoring");
        if(qualitativeRatio && qualitativeEstimate) throw new IllegalArgumentException("Ratio and estimate scoring never mix");
        if(planReused && classification!=null) throw new IllegalArgumentException("A reused plan has no fresh classification");
        // 모델 없이 만든 계획(기준 0건, 11-13)만 분류 없이 새로 만들 수 있다
        if(!planReused && classification==null && !plan.builtWithoutModel()) throw new IllegalArgumentException("A fresh plan needs its classification unless it was built without the model"); }
}

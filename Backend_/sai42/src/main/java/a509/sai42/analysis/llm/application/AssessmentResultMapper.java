package a509.sai42.analysis.llm.application;
import java.util.*;
import a509.sai42.analysis.llm.api.*;

/** Validated candidate only. No conversion to task relevance, recommendation group or ranking. */
public final class AssessmentResultMapper {
    /**
     * @param estimated 제출 전 추정 점수인 공식 항목(itemRef, 11-17). 정성 추정 범위(scoring-v6, 배점의 65~90%)로 채점한 정성 항목과,
     *                  회사 근거 없이 원문 채점 구간 값으로 양수 점수를 받은 정량 항목(sourceBandOnly)이다. 8.2가 추정 표시에 쓴다
     */
    public record Candidate(UUID analysisId,String inputHash,String manifestChecksum,UUID planId,String planHash,
        Map<String,ScoringResponse.ItemScore> official,Map<String,ScoringResponse.ItemScore> bonus,
        List<ScoringPlan.DeferredItem> deferred,AssessmentResponseValidator.ScoreSummary summary,boolean publishable,Set<String> estimated) {
        public Candidate {
            Objects.requireNonNull(analysisId);Objects.requireNonNull(planId);Objects.requireNonNull(summary);
            if(!CanonicalHashing.isSha256Hex(inputHash) || !CanonicalHashing.isSha256Hex(manifestChecksum)
                || !CanonicalHashing.isSha256Hex(planHash) || publishable || summary.publishable()) throw new IllegalArgumentException("Candidate identity/publication");
            official=Map.copyOf(official);bonus=Map.copyOf(bonus);deferred=List.copyOf(deferred);
            estimated=estimated==null?Set.of():Set.copyOf(estimated);
        }
        /** 추정 항목 표시 없이 만드는 후보(이전 형식). */
        public Candidate(UUID analysisId,String inputHash,String manifestChecksum,UUID planId,String planHash,
            Map<String,ScoringResponse.ItemScore> official,Map<String,ScoringResponse.ItemScore> bonus,
            List<ScoringPlan.DeferredItem> deferred,AssessmentResponseValidator.ScoreSummary summary,boolean publishable) {
            this(analysisId,inputHash,manifestChecksum,planId,planHash,official,bonus,deferred,summary,publishable,Set.of());
        }
    }
    /**
     * 제출 전 추정 점수인 공식 항목(11-17): 정성 추정 범위로 채점한 항목, 그리고 원문 구간 값만으로 양수 점수를 받은 정량 항목(sourceBandOnly).
     * 평가됨이고 점수가 있는 항목만 넣는다.
     */
    static Set<String> estimated(ScoringProvider.ScoringRequest request,Map<String,ScoringResponse.ItemScore> official) {
        Set<String> out=new TreeSet<>();
        for(var item:request.plan().officialItems()) {
            var score=official.get(item.criterionId().toString());
            if(score==null || score.status()!=ScoringResponse.EvaluationStatus.EVALUATED || score.score()==null) continue;
            if(request.estimated(item) || request.sourceBandOnly(item) && score.score().signum()>0) out.add(item.criterionId().toString());
        }
        return out;
    }
    public Candidate map(AssessmentResult result) {
        if(result.outcome()!=AssessmentResult.Outcome.SCORED || result.scoring()==null || result.plan().eligibility().reviewRequired())
            throw new AssessmentFailure(AssessmentFailure.Stage.PLAN,AssessmentFailure.Kind.PLAN_NOT_READY,"Assessment is held, not a scoring result");
        var plan=result.plan();
        if(!plan.analysisId().equals(result.input().analysisId()) || !plan.inputHash().equals(result.input().inputHash())
            || !plan.manifestChecksum().equals(result.manifestChecksum()) || !plan.computeHash().equals(plan.planHash()))
            throw new AssessmentFailure(AssessmentFailure.Stage.PLAN,AssessmentFailure.Kind.VALIDATION,"Candidate fixed identity mismatch");
        Map<EvidenceRef,AllowedEvidence> evidence=new TreeMap<>();result.input().allowedEvidence().forEach(e->evidence.put(e.ref(),e));
        var request=new ScoringProvider.ScoringRequest(result.scoring().response().scoringRequestId(),
            plan,evidence,false,result.input().officialCriteria(),result.scoringPolicy(),result.qualitativeRatio(),result.qualitativeEstimate());
        var checked=new AssessmentResponseValidator().validate(request,result.scoring().response());
        if(!checked.equals(result.scoring())) throw new AssessmentFailure(AssessmentFailure.Stage.SCORING,AssessmentFailure.Kind.VALIDATION,"Candidate aggregation differs from validated items");
        return new Candidate(plan.analysisId(),plan.inputHash(),result.manifestChecksum(),plan.planId(),plan.planHash(),
            result.scoring().officialScores(),result.scoring().bonusScores(),plan.deferredItems(),result.scoring().summary(),false,
            estimated(request,result.scoring().officialScores()));
    }
}

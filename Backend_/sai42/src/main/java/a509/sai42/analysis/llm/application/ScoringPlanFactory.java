package a509.sai42.analysis.llm.application;
import java.util.*;
import a509.sai42.analysis.eligibility.JudgmentStatus;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.analysis.llm.config.AssessmentRubricRegistry;
import static a509.sai42.analysis.llm.api.ScoringPlan.*;
/**
 * Builds the immutable plan (4.5 C). Official max scores come from the fixed input, rubrics and bonus caps from the
 * rubric policy, eligibility from BE3's own judgment. Items without an agreed rubric or approval are deferred, so a
 * plan can be READY_WITH_DEFERRED or BLOCKED but never silently complete.
 */
public final class ScoringPlanFactory {
    public static final String PLAN_VERSION="scoring-plan-v3";
    private final AssessmentRubricRegistry rubrics;
    public ScoringPlanFactory(AssessmentRubricRegistry rubrics) { this.rubrics=Objects.requireNonNull(rubrics); }
    public ScoringPlan create(ClassificationInput input,ClassificationResponseValidator.Verdict verdict,AssessmentExecutionManifest manifest,
                              JudgmentStatus eligibilitySummary,Map<UUID,JudgmentStatus> judgments) {
        var rubric=rubrics.require(manifest.rubricVersion());
        List<OfficialItem> official=new ArrayList<>(); List<BonusItem> bonus=new ArrayList<>(); List<DeferredItem> deferred=new ArrayList<>();
        // 공식 점수는 잎 항목만 채점한다(OfficialScoringPolicy와 같은 기준: 잎 배점 합계 100). 상위 항목 배점은 하위 합계라
        // 함께 채점하면 이중 합산돼 공식 점수가 100을 넘는다(FE 11-11 확인 요청).
        Set<UUID> parents=new HashSet<>();
        var sourceReviewCriteria=ScopedSourceReview.heldCriteria(input);
        for(var criterion:input.officialCriteria()) if(criterion.parentId()!=null) parents.add(criterion.parentId());
        for(var criterion:input.officialCriteria()) {
            if(sourceReviewCriteria.contains(criterion.criterionId())) {
                deferred.add(new DeferredItem(criterion.criterionId().toString(),DeferredKind.OFFICIAL,"SOURCE_REVIEW_REQUIRED:EXTRACTION_SCOPE"));continue;
            }
            if(parents.contains(criterion.criterionId())) continue;
            var mapping=verdict.officials().get(criterion.criterionId());
            if(mapping==null) throw new AssessmentFailure(AssessmentFailure.Stage.PLAN,AssessmentFailure.Kind.VALIDATION,"Verdict lacks an official mapping");
            // 방식 누락은 보류가 아니라 미준비다(OfficialScoringPolicy.validate와 같은 판정, BE2 11-06 지적 2로 단일화).
            if(!criterion.hasMethod()) throw new AssessmentFailure(AssessmentFailure.Stage.PLAN,AssessmentFailure.Kind.PLAN_NOT_READY,"METHOD_MISSING: official criterion "+criterion.criterionId()+" has points but no scoring method");
            if(rubric.requiresAbsentInput(criterion.method())) { deferred.add(new DeferredItem(criterion.criterionId().toString(),DeferredKind.OFFICIAL,"METHOD_REQUIRES_ABSENT_INPUT:"+criterion.method())); continue; }
            var agreed=rubric.officialRubric(criterion.method());
            if(agreed.isEmpty()) { deferred.add(new DeferredItem(criterion.criterionId().toString(),DeferredKind.OFFICIAL,"NO_AGREED_RUBRIC:"+criterion.method())); continue; }
            boolean evaluable=mapping.evaluable() && !mapping.companyEvidence().isEmpty();
            official.add(new OfficialItem(criterion.criterionId(),criterion.maxScore(),criterion.method(),agreed.get().rubricId(),mapping.companyEvidence(),evaluable));
        }
        for(var entry:verdict.bonus().values()) {
            if(!sourceReviewCriteria.isEmpty()) { deferred.add(new DeferredItem(entry.criterionCode(),DeferredKind.BONUS,"SOURCE_REVIEW_REQUIRED:EXTRACTION_SCOPE"));continue; }
            if(entry.decision()==ClassificationResponseValidator.BonusDecision.DEFERRED) { deferred.add(new DeferredItem(entry.criterionCode(),DeferredKind.BONUS,entry.reason())); continue; }
            var approved=rubric.approvedBonus(entry.criterionCode());
            if(approved.isEmpty()) { deferred.add(new DeferredItem(entry.criterionCode(),DeferredKind.BONUS,"POLICY_NOT_APPROVED")); continue; }
            var candidate=entry.candidate();
            bonus.add(new BonusItem(entry.criterionCode(),candidate.targetScope(),approved.get().cap(),approved.get().rubricId(),candidate.companyEvidence(),
                rubric.version()+":"+approved.get().rubricId()));
        }
        for(UUID ruleId:verdict.gateMismatches()) deferred.add(new DeferredItem("gate:"+ruleId,DeferredKind.GATE_REVIEW,"GATE_CANDIDATE_DIFFERS_FROM_SERVER_JUDGMENT"));
        boolean scorable=official.stream().anyMatch(OfficialItem::evaluable) || !bonus.isEmpty();
        PlanStatus status=!scorable?PlanStatus.BLOCKED:deferred.isEmpty()?PlanStatus.READY:PlanStatus.READY_WITH_DEFERRED;
        // 충족 판정의 회사 근거(056 ID)를 계획에 봉인한다(A안 11-10). 재사용 실행은 분류를 다시 부르지 않고 이 값을 쓴다
        Map<UUID,List<UUID>> evidence=new TreeMap<>();
        verdict.gates().forEach((rule,gate)->{
            if(judgments.get(rule)!=JudgmentStatus.SATISFIED) return;
            List<UUID> ids=gate.evidence().stream().filter(ref->ref.domain()==EvidenceDomain.COMPANY).map(EvidenceRef::evidenceId).distinct().toList();
            if(!ids.isEmpty()) evidence.put(rule,ids);
        });
        var eligibility=new Eligibility(eligibilitySummary,judgments,verdict.status()==ClassificationResponseValidator.Status.REVIEW_REQUIRED,evidence);
        return new ScoringPlan(UUID.randomUUID(),PLAN_VERSION,null,input.analysisId(),input.inputHash(),input.classificationRequestId(),input.fixedVersions(),manifest.checksum(),
            rubric.version(),eligibility,official,bonus,deferred,status).sealed();
    }
    /**
     * 모델 없이 만드는 계획(기준 0건): 분류를 부르지 않으므로 공식·가산·보류 항목이 없고 BLOCKED다. 자격은 서버 판정 그대로이고,
     * 충족 판정의 회사 근거는 판정기가 실제로 센 056 ID 중 이 입력이 허용한 것만 봉인한다. 허용 밖 근거는 버리며, 근거가 남지 않은
     * 충족 판정은 저장 단계가 보류한다(근거 없이 충족을 게시하지 않는다).
     */
    public ScoringPlan createWithoutModel(ClassificationInput input,AssessmentExecutionManifest manifest,JudgmentStatus eligibilitySummary,
                                          Map<UUID,JudgmentStatus> judgments,Map<UUID,? extends Collection<UUID>> judgmentEvidence) {
        if(!input.officialCriteria().isEmpty()) throw new AssessmentFailure(AssessmentFailure.Stage.PLAN,AssessmentFailure.Kind.VALIDATION,"A plan without the model needs an empty official criteria list");
        var rubric=rubrics.require(manifest.rubricVersion());
        Set<UUID> allowed=new HashSet<>();
        for(var e:input.allowedEvidence()) if(e.ref().domain()==EvidenceDomain.COMPANY) allowed.add(e.ref().evidenceId());
        Map<UUID,List<UUID>> evidence=new TreeMap<>();
        judgmentEvidence.forEach((rule,ids)->{
            if(judgments.get(rule)!=JudgmentStatus.SATISFIED) return;
            List<UUID> kept=ids.stream().filter(allowed::contains).distinct().toList();
            if(!kept.isEmpty()) evidence.put(rule,kept);
        });
        var eligibility=new Eligibility(eligibilitySummary,judgments,false,evidence);
        return new ScoringPlan(UUID.randomUUID(),PLAN_VERSION,null,input.analysisId(),input.inputHash(),input.classificationRequestId(),input.fixedVersions(),manifest.checksum(),
            rubric.version(),eligibility,List.of(),List.of(),List.of(),PlanStatus.BLOCKED).sealed();
    }
}

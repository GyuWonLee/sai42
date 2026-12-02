package a509.sai42.analysis.llm.application;
import java.util.*;
import a509.sai42.analysis.llm.api.*;
import static a509.sai42.analysis.llm.api.AssessmentFailure.Kind;
import static a509.sai42.analysis.llm.api.AssessmentFailure.Stage;
/** Plan readiness and immutability: a stored or freshly built plan must still match the fixed input and manifest. */
public final class ScoringPlanValidator {
    public void validate(ScoringPlan plan,ClassificationInput input,AssessmentExecutionManifest manifest) {
        if(plan.planHash()==null || !plan.planHash().equals(plan.computeHash())) throw reject("Plan hash does not match plan content");
        if(!plan.analysisId().equals(input.analysisId()) || !plan.inputHash().equals(input.inputHash())) throw reject("Plan belongs to another fixed input");
        if(!plan.manifestChecksum().equals(manifest.checksum()) || !plan.rubricVersion().equals(manifest.rubricVersion())) throw reject("Plan was built under another execution configuration");
        if(!plan.fixedVersions().equals(input.fixedVersions())) throw reject("Plan belongs to another notice/profile revision or fingerprint");
        Set<EvidenceRef> allowed=input.allowedRefs(); Set<String> catalog=input.catalogCodes();
        if(!plan.eligibility().judgments().keySet().equals(input.ruleIds())) throw reject("Plan eligibility does not cover the fixed rules");
        // 봉인된 자격 근거는 이 입력이 허용한 회사 근거(056)여야 한다
        Set<UUID> companyEvidence=new HashSet<>();
        allowed.stream().filter(ref->ref.domain()==EvidenceDomain.COMPANY).forEach(ref->companyEvidence.add(ref.evidenceId()));
        for(var ids:plan.eligibility().evidence().values())
            if(!companyEvidence.containsAll(ids)) throw reject("Plan eligibility evidence outside the fixed company evidence");
        Map<UUID,ClassificationInput.OfficialCriterion> criteria=new HashMap<>(); input.officialCriteria().forEach(c->criteria.put(c.criterionId(),c));
        // 상위 항목은 하위 배점의 합이라 채점하지 않는다(잎만 채점, 공식 점수 0~100)
        Set<UUID> parents=new HashSet<>();
        input.officialCriteria().forEach(c->{ if(c.parentId()!=null) parents.add(c.parentId()); });
        Set<String> covered=new HashSet<>();
        var held=ScopedSourceReview.heldCriteria(input);
        for(var item:plan.officialItems()) {
            if(held.contains(item.criterionId()))throw reject("Plan scores a source-conflicted official criterion");
            var criterion=criteria.get(item.criterionId());
            if(criterion==null) throw reject("Plan official item outside the fixed input");
            if(parents.contains(item.criterionId())) throw reject("Plan scores a parent official criterion");
            if(criterion.maxScore().compareTo(item.maxScore())!=0 || !Objects.equals(criterion.method(),item.method())) throw reject("Plan changed an official max score or method");
            if(!allowed.containsAll(item.allowedEvidence())) throw reject("Plan official item allows evidence outside the fixed input");
            // 기준별 선택 범위 밖 근거는 분류 검증이 기록만 하고 허용한다(11-17). 허용 근거 밖은 위에서 거절한다
            if(item.allowedEvidence().stream().anyMatch(ref->ref.domain()!=EvidenceDomain.COMPANY)) throw reject("Plan official item requires company evidence");
            if(item.evaluable() && item.allowedEvidence().isEmpty()) throw reject("Evaluable official item without evidence");
            covered.add(item.criterionId().toString());
        }
        for(var item:plan.bonusItems()) {
            if(!catalog.contains(item.criterionCode())) throw reject("Plan bonus item outside the criteria catalog");
            if(!allowed.containsAll(item.allowedEvidence())) throw reject("Plan bonus item allows evidence outside the fixed input");
            if(item.allowedEvidence().stream().anyMatch(ref->ref.domain()!=EvidenceDomain.COMPANY)) throw reject("Plan bonus item requires company evidence");
            if(!covered.add(item.criterionCode())) throw reject("Duplicate planned item reference");
        }
        for(var item:plan.deferredItems()) {
            if(held.stream().anyMatch(id->id.toString().equals(item.itemRef()))
                &&(item.kind()!=ScoringPlan.DeferredKind.OFFICIAL||!item.reason().startsWith("SOURCE_REVIEW_REQUIRED:")))
                throw reject("Source review deferral was relabeled");
            if(!covered.add(item.itemRef()))throw reject("Item is both planned and deferred");
        }
        for(var criterion:input.officialCriteria()) if(!parents.contains(criterion.criterionId()) && !covered.contains(criterion.criterionId().toString())) throw reject("Official criterion neither planned nor explicitly deferred");
        ScoringPlan.PlanStatus expected=!plan.hasScorableItems()?ScoringPlan.PlanStatus.BLOCKED:plan.deferredItems().isEmpty()?ScoringPlan.PlanStatus.READY:ScoringPlan.PlanStatus.READY_WITH_DEFERRED;
        if(plan.status()!=expected) throw reject("Plan status does not match its contents");
    }
    public void requireReadyForScoring(ScoringPlan plan) {
        if(plan.status()==ScoringPlan.PlanStatus.BLOCKED || !plan.hasScorableItems()) throw new AssessmentFailure(Stage.PLAN,Kind.PLAN_NOT_READY,"NO_SCORABLE_ITEM: Plan has no scorable item");
    }
    private static AssessmentFailure reject(String message) { return new AssessmentFailure(Stage.PLAN,Kind.VALIDATION,message); }
}

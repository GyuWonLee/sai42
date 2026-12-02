package a509.sai42.analysis.llm.application;

import java.util.*;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.analysis.eligibility.*;
import static a509.sai42.analysis.llm.api.ExtractionReview.Scope;

/** Server-only projection after exact BE2 approval. It can reduce certainty; it cannot grant eligibility or scores. */
public final class ScopedSourceReview {
    static final String KEY="serverScopedSourceReview";
    public record Constraints(String sourceChecksum,List<UUID> criteria,List<UUID> rules,List<UUID> tasks) {
        public Constraints {
            if(!CanonicalHashing.isSha256Hex(sourceChecksum))throw invalid();
            criteria=List.copyOf(criteria);rules=List.copyOf(rules);tasks=List.copyOf(tasks);
        }
    }
    public record Projected(ClassificationInput input,Map<UUID,JudgmentStatus> judgments,JudgmentStatus summary) {}
    public static Projected project(ClassificationInput input,DocumentExtractionResponse response,NoticeExtractionApproval.Approved approved) {
        if(!response.checksum().equals(approved.extractionChecksum()))throw invalid();
        var decision=new ExtractionReviewPolicy().assess(response);
        if(!decision.allows(Scope.WHOLE_INPUT)||!decision.allows(Scope.TASK_FIT))throw invalid();
        var heldRules=mapped(decision,Scope.ELIGIBILITY,approved);
        // An unresolved aggregation/formula prevents an official total. Retain all allocations, defer the calculation.
        var heldCriteria=decision.allows(Scope.OFFICIAL_SCORING)&&heldRules.isEmpty()?List.<UUID>of():input.officialCriteria().stream().map(ClassificationInput.OfficialCriterion::criterionId).sorted().toList();
        return hold(input,approved,heldRules,heldCriteria,response.checksum(),Map.of());
    }
    /**
     * Adopted-input v2: the model names adopted rule/criterion identifiers directly, so no candidate mapping is involved.
     * Whole-input, task or unidentifiable issues keep the entire analysis on hold. Eligibility issues hold only their leaf
     * rules and any issue defers every official criterion (NOT_SCORED). Nothing becomes satisfied or scored.
     */
    public static Projected projectAdopted(ClassificationInput input,NoticeExtractionApproval.Approved approved,ExtractionReview review) {
        if(review.issues().isEmpty())throw invalid();
        if(review.issues().stream().anyMatch(i->i.scope()!=Scope.ELIGIBILITY&&i.scope()!=Scope.OFFICIAL_SCORING))
            throw new AssessmentFailure(AssessmentFailure.Stage.PLAN,AssessmentFailure.Kind.PLAN_NOT_READY,"SCOPED_REVIEW_WHOLE_HOLD");
        Set<String> criteria=new HashSet<>();input.officialCriteria().forEach(c->criteria.add(c.criterionId().toString()));
        Set<String> rules=new HashSet<>();input.ruleIds().forEach(id->rules.add(id.toString()));
        var heldRules=new TreeSet<UUID>();
        for(var issue:review.issues()){
            var expected=issue.scope()==Scope.ELIGIBILITY?rules:criteria;
            // A rule named as a scoring problem (or the reverse) does not identify the affected scope safely.
            if(!expected.containsAll(issue.candidateIds()))
                throw new AssessmentFailure(AssessmentFailure.Stage.PLAN,AssessmentFailure.Kind.PLAN_NOT_READY,"SCOPED_REVIEW_TARGET_MISMATCH");
            if(issue.scope()==Scope.ELIGIBILITY)issue.candidateIds().forEach(id->heldRules.add(UUID.fromString(id)));
        }
        var heldCriteria=input.officialCriteria().stream().map(ClassificationInput.OfficialCriterion::criterionId).sorted().toList();
        return hold(input,approved,List.copyOf(heldRules),heldCriteria,approved.extractionChecksum(),
            Map.of("extractionReviewSchema",ExtractionReview.SCHEMA,"extractionReview",CanonicalHashing.canonicalJson(review)));
    }
    private static Projected hold(ClassificationInput input,NoticeExtractionApproval.Approved approved,List<UUID> heldRules,List<UUID> heldCriteria,
                                  String sourceChecksum,Map<String,String> reviewContext) {
        // A group-level issue does not identify which leaf is uncertain. Do not overwrite all children.
        if(input.eligibilityRules().stream().anyMatch(r->heldRules.contains(r.ruleId())
            &&("LOGICAL".equals(r.kind())||input.eligibilityRules().stream().anyMatch(child->r.ruleId().equals(child.parentRuleId())))))
            throw new AssessmentFailure(AssessmentFailure.Stage.PLAN,AssessmentFailure.Kind.PLAN_NOT_READY,"SCOPED_REVIEW_TARGET_NOT_LEAF");
        if(!input.ruleIds().containsAll(heldRules))throw invalid();
        var judgments=new LinkedHashMap<>(approved.judgments());
        heldRules.forEach(id->judgments.put(id,JudgmentStatus.SOURCE_REVIEW_REQUIRED));
        var rules=new LinkedHashMap<UUID,ClassificationInput.EligibilityRule>();input.eligibilityRules().forEach(r->rules.put(r.ruleId(),r));
        var composer=new EligibilityComposer();var visited=new HashSet<UUID>();
        var roots=input.eligibilityRules().stream().filter(r->r.parentRuleId()==null)
            .map(r->node(r,rules,judgments,visited,new HashSet<>())).toList();
        if(visited.size()!=rules.size())throw invalid();
        var outcome=composer.compose(roots);
        var constraints=new Constraints(sourceChecksum,heldCriteria,heldRules,List.of());
        var context=new TreeMap<>(input.applicationContext());context.putAll(reviewContext);context.put(KEY,CanonicalHashing.canonicalJson(constraints));
        context.put("serverEligibilityJudgments",CanonicalHashing.canonicalJson(outcome.judgments()));
        var projected=new ClassificationInput(input.classificationRequestId(),input.analysisId(),input.inputHash(),input.companyId(),input.dataBasis(),context,
            input.fixedVersions(),input.criteriaCatalogVersion(),input.classificationPolicyVersion(),input.promptVersion(),input.criteriaCatalog(),
            input.eligibilityRules(),input.officialCriteria(),input.tasks(),input.company(),input.allowedEvidence(),input.evidenceSelection(),input.inputCoverage());
        return new Projected(projected,outcome.judgments(),outcome.summary());
    }
    private static EligibilityComposer.Node node(ClassificationInput.EligibilityRule rule,Map<UUID,ClassificationInput.EligibilityRule> all,
        Map<UUID,JudgmentStatus> judgments,Set<UUID> visited,Set<UUID> path) {
        if(!path.add(rule.ruleId())||!visited.add(rule.ruleId()))throw invalid();
        var children=all.values().stream().filter(r->rule.ruleId().equals(r.parentRuleId()))
            .map(r->node(r,all,judgments,visited,new HashSet<>(path))).toList();
        if(!children.isEmpty()) {
            EligibilityComposer.Operator operator;
            try { operator=EligibilityComposer.Operator.valueOf(rule.logicalOperator()); }
            catch(RuntimeException ex){throw invalid();}
            return new EligibilityComposer.Node(rule.ruleId(),rule.mandatory(),judgments.get(rule.ruleId())==null,operator,null,children);
        }
        return new EligibilityComposer.Node(rule.ruleId(),rule.mandatory(),judgments.get(rule.ruleId())==null,null,judgments.get(rule.ruleId()),List.of());
    }
    private static List<UUID> mapped(ExtractionReviewPolicy.Decision decision,Scope scope,NoticeExtractionApproval.Approved approved) {
        var result=new TreeSet<UUID>();
        for(String candidate:decision.heldCandidates().getOrDefault(scope,Set.of())) {
            var id=approved.candidateIds().get(candidate);if(id==null)throw invalid();result.add(id);
        }
        return List.copyOf(result);
    }
    public static Constraints constraints(ClassificationInput input) {
        String text=input.applicationContext().get(KEY);if(text==null)return null;
        try {
            var constraints=new JsonMapper().readValue(text,Constraints.class);
            Set<UUID> criteria=new HashSet<>();input.officialCriteria().forEach(c->criteria.add(c.criterionId()));
            Set<UUID> tasks=new HashSet<>();input.tasks().forEach(t->tasks.add(t.taskId()));
            if(!criteria.containsAll(constraints.criteria())||!input.ruleIds().containsAll(constraints.rules())||!tasks.containsAll(constraints.tasks()))throw invalid();
            return constraints;
        }catch(RuntimeException ex){throw invalid();}
    }
    public static Set<UUID> heldCriteria(ClassificationInput input) {
        var constraints=constraints(input);return constraints==null?Set.of():Set.copyOf(constraints.criteria());
    }
    public static boolean permitsPartialTaskResult(ClassificationInput input) {
        var constraints=constraints(input);boolean scoped=constraints!=null&&constraints.tasks().isEmpty()
            &&ExtractionReview.SCHEMA.equals(input.applicationContext().get("extractionReviewSchema"))
            &&input.applicationContext().containsKey("extractionReview");
        if(!scoped)return false;
        try {
            var review=new JsonMapper().readValue(input.applicationContext().get("extractionReview"),ExtractionReview.class);
            return !review.issues().isEmpty()&&review.issues().stream().allMatch(i->i.scope()==Scope.ELIGIBILITY||i.scope()==Scope.OFFICIAL_SCORING);
        }catch(RuntimeException ex){throw invalid();}
    }
    public static boolean permitsPartialTaskResult(ClassificationInput input,String extractionChecksum) {
        return permitsPartialTaskResult(input)&&constraints(input).sourceChecksum().equals(extractionChecksum);
    }
    public static EligibilityComposer.Outcome preserveSourceReview(EligibilityComposer.Outcome outcome) {
        return new EligibilityComposer.Outcome(outcome.summary(),outcome.judgments(),outcome.applicableGroupCount(),
            outcome.needsCompanyInput(),true,outcome.confirmationRatio());
    }
    private static AssessmentFailure invalid() { return new AssessmentFailure(AssessmentFailure.Stage.PLAN,AssessmentFailure.Kind.VALIDATION,"Invalid fixed scoped source review"); }
}

package a509.sai42.analysis.llm.application;

import java.util.*;
import a509.sai42.analysis.input.NoticeAdoptedEvidenceSource;
import a509.sai42.analysis.input.NoticeFixedInputSource.*;
import a509.sai42.analysis.llm.api.*;

/** Immutable server source; the model may supplement methods, never these adopted facts. */
public record AdoptedNoticePreparation(FixedInput fixed,NoticeAdoptedEvidenceSource.Snapshot evidence) {
    public static final String VERSION="SERVER_ADOPTED_WITH_MODEL_METHODS_V1";
    public AdoptedNoticePreparation {
        Objects.requireNonNull(fixed);Objects.requireNonNull(evidence);
        if(!fixed.ready()||fixed.criteria().isEmpty()||!fixed.noticeVersionId().equals(evidence.noticeVersionId())
            ||!fixed.bundleId().equals(evidence.bundleId())||fixed.pointerSeq()!=evidence.pointerSeq())throw hold("ADOPTED_INPUT_NOT_READY");
        if(!fixed.tasks().isEmpty()&&fixed.tasksArea().taskEvidenceState()!=TaskEvidenceState.ADOPTED_013)throw hold("ADOPTED_TASK_EVIDENCE_REQUIRED");
        Set<UUID> ids=new HashSet<>();fixed.eligibilityRules().forEach(r->ids.add(r.ruleId()));fixed.criteria().forEach(c->ids.add(c.criterionId()));fixed.tasks().forEach(t->ids.add(t.taskId()));
        if(!ids.containsAll(evidence.byEntity().keySet()))throw hold("ADOPTED_SOURCE_OUTSIDE_FIXED_INPUT");
        for(var rule:fixed.eligibilityRules()) {
            Set<UUID> expected=new HashSet<>(rule.evidenceSpanIds());
            if(!expected.equals(spanIds(evidence,rule.ruleId())))throw hold("ADOPTED_RULE_EVIDENCE_CHANGED");
        }
        for(var task:fixed.tasks())if(task.evidenceSpanIds().isEmpty()||!new HashSet<>(task.evidenceSpanIds()).equals(spanIds(evidence,task.taskId())))throw hold("ADOPTED_TASK_EVIDENCE_CHANGED");
        Set<UUID> parents=new HashSet<>();fixed.criteria().stream().filter(c->c.officialPoints()!=null).forEach(c->{UUID p=scoredParent(fixed,c);if(p!=null)parents.add(p);});
        for(var criterion:fixed.criteria())if(criterion.officialPoints()!=null&&!parents.contains(criterion.criterionId())&&evidence.byEntity().getOrDefault(criterion.criterionId(),List.of()).isEmpty())throw hold("ADOPTED_CRITERION_EVIDENCE_REQUIRED");
        var leafRows=fixed.criteria().stream().filter(c->c.officialPoints()!=null&&!parents.contains(c.criterionId())).toList();
        var points=leafRows.stream().map(EvaluationCriterion::officialPoints).reduce(java.math.BigDecimal.ZERO,java.math.BigDecimal::add);
        // 11-17: 기술 원배점 100 + 가격 비율 표기 공고(잎 합 110)도 받아들인다(OfficialScoringPolicy.pointsComplete와 같은 규칙)
        var withoutPrice=leafRows.stream().filter(c->!isPrice(fixed,c)).map(EvaluationCriterion::officialPoints).reduce(java.math.BigDecimal.ZERO,java.math.BigDecimal::add);
        if(!OfficialScoringPolicy.pointsComplete(points,withoutPrice,leafRows.stream().anyMatch(c->isPrice(fixed,c))))throw hold("OFFICIAL_POINTS_NOT_100");
    }
    private static Set<UUID> spanIds(NoticeAdoptedEvidenceSource.Snapshot e,UUID entity){var ids=new HashSet<UUID>();e.byEntity().getOrDefault(entity,List.of()).forEach(s->ids.add(s.spanId()));return ids;}
    public String checksum(){return CanonicalHashing.sha256(Map.of("source",VERSION,"fixed",fixed,"evidence",evidence));}
    public List<EvaluationCriterion> scored(){return fixed.criteria().stream().filter(c->c.officialPoints()!=null).toList();}
    public List<EvaluationCriterion> leaves(){var parents=new HashSet<UUID>();scored().forEach(c->{UUID p=scoredParent(fixed,c);if(p!=null)parents.add(p);});return scored().stream().filter(c->!parents.contains(c.criterionId())).toList();}
    public boolean price(EvaluationCriterion criterion){return isPrice(fixed,criterion);}
    private static boolean isPrice(FixedInput fixed,EvaluationCriterion criterion){return fixed.stages().stream().anyMatch(s->s.kind()==StageKind.PRICE&&Objects.equals(s.evaluationStage(),criterion.evaluationStage()));}
    public List<EvaluationCriterion> methodTargets(){return leaves().stream().filter(c->!price(c)).toList();}
    public List<AllowedEvidence> allowedEvidence(){
        var out=new TreeMap<EvidenceRef,AllowedEvidence>();
        evidence.byEntity().values().forEach(spans->spans.forEach(s->{var e=allowed(s);out.putIfAbsent(e.ref(),e);}));
        return List.copyOf(out.values());
    }
    public List<EvidenceRef> refs(UUID entity){return EvidenceRef.sorted(evidence.byEntity().getOrDefault(entity,List.of()).stream().map(s->allowed(s).ref()).toList());}
    public static AllowedEvidence allowed(NoticeAdoptedEvidenceSource.Span span){
        var ref=AllowedEvidence.ref(EvidenceDomain.NOTICE,span.spanId(),"adopted:"+span.spanKey(),span.quote());
        var scope=new TreeMap<String,Object>();scope.put("documentId",span.documentId());scope.put("source",VERSION);if(span.page()!=null)scope.put("page",span.page());
        return new AllowedEvidence(ref,span.quote(),"NOTICE_DOCUMENT",scope,"evidence_span/"+span.spanId());
    }
    public void requireDocuments(List<AssessmentDocument> documents){
        Set<UUID> ids=new HashSet<>();documents.forEach(d->{if(!fixed.noticeVersionId().equals(d.noticeVersionId()))throw hold("ADOPTED_DOCUMENT_VERSION_CHANGED");ids.add(d.documentId());});
        if(evidence.byEntity().values().stream().flatMap(List::stream).anyMatch(s->!ids.contains(s.documentId())))throw hold("ADOPTED_EVIDENCE_OUTSIDE_VERIFIED_DOCUMENTS");
    }
    public static UUID scoredParent(FixedInput fixed,EvaluationCriterion child){
        var all=new HashMap<UUID,EvaluationCriterion>();fixed.criteria().forEach(c->all.put(c.criterionId(),c));
        UUID parent=child.parentId();var visited=new HashSet<UUID>();visited.add(child.criterionId());
        while(parent!=null){if(!visited.add(parent))throw hold("ADOPTED_CRITERION_CYCLE");var row=all.get(parent);if(row==null)throw hold("ADOPTED_CRITERION_PARENT_MISSING");if(row.officialPoints()!=null)return parent;parent=row.parentId();}
        return null;
    }
    static AssessmentFailure hold(String code){return new AssessmentFailure(AssessmentFailure.Stage.PLAN,AssessmentFailure.Kind.PLAN_NOT_READY,code+": adopted input cannot be used");}
    @Override public String toString(){return "AdoptedNoticePreparation[bundle="+fixed.bundleId()+", contents=REDACTED]";}
}

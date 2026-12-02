package a509.sai42.analysis.llm.application;
import java.util.*;
import a509.sai42.analysis.eligibility.JudgmentStatus;
import a509.sai42.analysis.llm.api.*;
import static a509.sai42.analysis.llm.api.AssessmentFailure.Kind;
import static a509.sai42.analysis.llm.api.AssessmentFailure.Stage;
import static a509.sai42.analysis.llm.api.ClassificationResponse.*;
/**
 * Structural and role checks on the common classification result (4.5 A). Generated IDs, foreign evidence, missing or
 * duplicate official items and gates reject the response. Semantic doubt about a bonus never rejects: the bonus is
 * deferred with a reason. Gate candidates that disagree with BE3's own judgment flag REVIEW_REQUIRED; BE3 wins.
 */
public final class ClassificationResponseValidator {
    public enum Status { VALIDATED, REVIEW_REQUIRED }
    public enum BonusDecision { ACCEPTED, DEFERRED }
    public record BonusVerdict(String criterionCode,BonusDecision decision,String reason,BonusCandidate candidate) {}
    public record Verdict(Status status,ClassificationResponse response,Map<UUID,GateCandidate> gates,Map<UUID,OfficialMapping> officials,
                          Map<String,BonusVerdict> bonus,List<UUID> gateMismatches,List<String> findings) {
        public Verdict { gates=Collections.unmodifiableMap(new LinkedHashMap<>(gates)); officials=Collections.unmodifiableMap(new LinkedHashMap<>(officials));
            bonus=Collections.unmodifiableMap(new LinkedHashMap<>(bonus)); gateMismatches=List.copyOf(gateMismatches); findings=List.copyOf(findings); }
    }
    /** @param serverJudgments BE3 judgment for every requested rule (null value = not applicable). A missing rule rejects the response. */
    public Verdict validate(ClassificationInput input,ClassificationResponse response,Map<UUID,JudgmentStatus> serverJudgments) {
        if(!input.classificationRequestId().equals(response.classificationRequestId()) || !input.inputHash().equals(response.inputHash())
            || !input.classificationPolicyVersion().equals(response.classificationPolicyVersion()) || !input.promptVersion().equals(response.promptVersion()))
            throw reject("Response identity does not match the request");
        Set<EvidenceRef> allowed=input.allowedRefs(); Set<String> catalog=input.catalogCodes();
        Set<UUID> ruleIds=input.ruleIds(),criterionIds=input.criterionIds();
        if(!serverJudgments.keySet().equals(ruleIds)) throw reject("Server judgments must cover every requested rule exactly once");
        Map<UUID,GateCandidate> gates=new LinkedHashMap<>();
        for(var gate:response.gateCandidates()) {
            if(!ruleIds.contains(gate.ruleId())) throw reject("Gate candidate for a rule outside the request");
            if(gates.put(gate.ruleId(),gate)!=null) throw reject("Duplicate gate candidate");
            if(!allowed.containsAll(gate.evidence())) throw reject("Gate candidate cites evidence outside the allowed set");
        }
        if(!gates.keySet().equals(ruleIds)) throw reject("Every eligibility rule must be returned exactly once");
        Map<UUID,OfficialMapping> officials=new LinkedHashMap<>();
        List<String> findings=new ArrayList<>();
        for(var mapping:response.officialMappings()) {
            if(!criterionIds.contains(mapping.criterionId())) throw reject("Official mapping for a criterion outside the request");
            if(officials.containsKey(mapping.criterionId())) throw reject("Duplicate official mapping");
            if(!catalog.containsAll(mapping.criteriaCodes())) throw reject("Official mapping uses an unknown criteria code");
            if(!allowed.containsAll(mapping.companyEvidence())) throw reject("Official mapping cites evidence outside the allowed set");
            for(var ref:mapping.companyEvidence()) if(ref.domain()!=EvidenceDomain.COMPANY) throw reject("Official mapping company evidence must be company evidence");
            // 허용 근거 안에 있지만 이 기준용 선택 범위 밖인 근거는 거절하거나 빼지 않고 그대로 쓴다(11-17).
            // 빼면 근거가 하나뿐인 항목이 평가 불가(0점)가 된다. 선택 범위는 후보를 좁히는 장치이고, 허용 근거 밖 인용은 위에서 거절한다.
            for(var ref:mapping.companyEvidence()) {
                if(!input.evidenceSelection().permitsOfficial(mapping.criterionId(),List.of(ref)))
                    findings.add("OFFICIAL_EVIDENCE_OUTSIDE_SELECTION:"+mapping.criterionId()+":"+ref.evidenceId());
            }
            officials.put(mapping.criterionId(),mapping);
        }
        if(!officials.keySet().equals(criterionIds)) throw reject("Every official criterion must be returned exactly once");
        Map<String,List<OverlapEntry>> overlapByCode=new LinkedHashMap<>();
        for(var entry:response.overlapMap()) {
            if(!catalog.contains(entry.criterionCode())) throw reject("Overlap entry uses an unknown criteria code");
            boolean known=entry.targetKind()==TargetKind.OFFICIAL?criterionIds.contains(entry.targetId()):ruleIds.contains(entry.targetId());
            if(!known) throw reject("Overlap entry targets an item outside the request");
            overlapByCode.computeIfAbsent(entry.criterionCode(),k->new ArrayList<>()).add(entry);
        }
        Set<String> unresolvedSubjects=new HashSet<>(); response.unresolved().forEach(u->unresolvedSubjects.add(u.subject()));
        Map<String,BonusVerdict> bonus=new LinkedHashMap<>();
        for(var candidate:response.bonusCandidates()) {
            if(!catalog.contains(candidate.criterionCode())) throw reject("Bonus candidate uses an unknown criteria code");
            if(!allowed.containsAll(candidate.companyEvidence()) || !allowed.containsAll(candidate.noticeEvidence())) throw reject("Bonus candidate cites evidence outside the allowed set");
            if(candidate.companyEvidence().stream().anyMatch(ref->ref.domain()!=EvidenceDomain.COMPANY)
                || candidate.noticeEvidence().stream().anyMatch(ref->ref.domain()!=EvidenceDomain.NOTICE))
                throw reject("Bonus evidence domain differs from its declared role");
            if(bonus.containsKey(candidate.criterionCode())) throw reject("Duplicate bonus candidate");
            String deferral=deferralReason(candidate,overlapByCode.getOrDefault(candidate.criterionCode(),List.of()),unresolvedSubjects);
            bonus.put(candidate.criterionCode(),new BonusVerdict(candidate.criterionCode(),deferral==null?BonusDecision.ACCEPTED:BonusDecision.DEFERRED,
                deferral==null?"DISTINCT_FROM_OFFICIAL_AND_GATE":deferral,candidate));
            if(deferral!=null) findings.add("BONUS_DEFERRED:"+candidate.criterionCode()+":"+deferral);
        }
        List<UUID> mismatches=new ArrayList<>();
        for(var gate:gates.values()) {
            JudgmentStatus server=serverJudgments.get(gate.ruleId());
            boolean agrees=server==null?gate.notApplicable():!gate.notApplicable() && server==gate.candidate();
            if(!agrees) { mismatches.add(gate.ruleId()); findings.add("GATE_MISMATCH:"+gate.ruleId()); }
        }
        return new Verdict(mismatches.isEmpty()?Status.VALIDATED:Status.REVIEW_REQUIRED,response,gates,officials,bonus,mismatches,findings);
    }
    /** Null when the bonus may enter the plan; otherwise the deferral reason. A DUPLICATE of an official item is a role violation. */
    static String deferralReason(BonusCandidate candidate,List<OverlapEntry> entries,Set<String> unresolvedSubjects) {
        if(candidate.targetScope()==null || candidate.targetScope().isBlank() || candidate.distinctReason()==null || candidate.distinctReason().isBlank()) return "MISSING_SCOPE_OR_REASON";
        if(entries.isEmpty()) return "NO_OVERLAP_MAPPING";
        if(unresolvedSubjects.contains(candidate.criterionCode())) return "UNRESOLVED_SUBJECT";
        for(var entry:entries) switch(entry.relation()) {
            case DUPLICATE -> { return "ROLE_CONFLICT_DUPLICATE_OF_"+entry.targetKind(); }
            case UNRESOLVED -> { return "UNRESOLVED_OVERLAP"; }
            case PARTIAL_OVERLAP -> { if(entry.remainingScope()==null || entry.remainingScope().isBlank() || entry.overlappingScope()==null || entry.overlappingScope().isBlank()) return "PARTIAL_OVERLAP_WITHOUT_REMAINING_SCOPE"; }
            case DISTINCT -> {}
        }
        return null;
    }
    private static AssessmentFailure reject(String message) { return new AssessmentFailure(Stage.CLASSIFICATION,Kind.VALIDATION,message); }
}

package a509.sai42.analysis.llm.api;
import java.util.*;
import a509.sai42.analysis.eligibility.JudgmentStatus;
/** Common classification result after provider-specific parsing, before BE3 validation. Relation codes are proposals. */
public record ClassificationResponse(UUID classificationRequestId,String inputHash,String classificationPolicyVersion,String promptVersion,
                                     List<GateCandidate> gateCandidates,List<OfficialMapping> officialMappings,List<BonusCandidate> bonusCandidates,
                                     List<OverlapEntry> overlapMap,List<Unresolved> unresolved) {
    public enum Relation { DUPLICATE, PARTIAL_OVERLAP, DISTINCT, UNRESOLVED }
    public enum TargetKind { OFFICIAL, GATE }
    /** Candidate judgment only; BE3 keeps the final judgment. notApplicable excludes a status. */
    public record GateCandidate(UUID ruleId,JudgmentStatus candidate,boolean notApplicable,String reason,List<EvidenceRef> evidence) {
        public GateCandidate { Objects.requireNonNull(ruleId); if(notApplicable==(candidate!=null)) throw new IllegalArgumentException("notApplicable xor candidate");
            evidence=EvidenceRef.sorted(evidence); }
    }
    public record OfficialMapping(UUID criterionId,List<String> criteriaCodes,boolean evaluable,String reason,List<EvidenceRef> companyEvidence) {
        public OfficialMapping { Objects.requireNonNull(criterionId); criteriaCodes=List.copyOf(criteriaCodes); companyEvidence=EvidenceRef.sorted(companyEvidence); }
    }
    public record BonusCandidate(String criterionCode,String targetScope,String distinctReason,List<EvidenceRef> companyEvidence,List<EvidenceRef> noticeEvidence) {
        public BonusCandidate { if(criterionCode==null || criterionCode.isBlank()) throw new IllegalArgumentException("criterionCode");
            companyEvidence=EvidenceRef.sorted(companyEvidence); noticeEvidence=EvidenceRef.sorted(noticeEvidence); }
    }
    public record OverlapEntry(String criterionCode,UUID targetId,TargetKind targetKind,Relation relation,String overlappingScope,String remainingScope,String reason) {
        public OverlapEntry { if(criterionCode==null || criterionCode.isBlank()) throw new IllegalArgumentException("criterionCode"); Objects.requireNonNull(targetId);
            Objects.requireNonNull(targetKind); Objects.requireNonNull(relation); }
    }
    public record Unresolved(String code,String subject,String detail) {
        public Unresolved { if(code==null || code.isBlank() || subject==null || subject.isBlank()) throw new IllegalArgumentException("unresolved code/subject"); }
    }
    public ClassificationResponse {
        Objects.requireNonNull(classificationRequestId);
        gateCandidates=List.copyOf(gateCandidates); officialMappings=List.copyOf(officialMappings); bonusCandidates=List.copyOf(bonusCandidates);
        overlapMap=List.copyOf(overlapMap); unresolved=List.copyOf(unresolved);
    }
}

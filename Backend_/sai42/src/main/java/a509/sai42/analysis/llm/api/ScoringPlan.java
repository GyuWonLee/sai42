package a509.sai42.analysis.llm.api;
import java.math.BigDecimal;
import java.util.*;
import a509.sai42.analysis.eligibility.JudgmentStatus;
/**
 * Immutable second-stage plan. Official max scores come from the BE2 fixed input, bonus caps and rubrics from server
 * policy; nothing here comes from a model number. The hash covers every field except the hash itself.
 */
public record ScoringPlan(UUID planId,String planVersion,String planHash,UUID analysisId,String inputHash,UUID classificationRequestId,ClassificationInput.FixedVersions fixedVersions,
                          String manifestChecksum,String rubricVersion,Eligibility eligibility,List<OfficialItem> officialItems,
                          List<BonusItem> bonusItems,List<DeferredItem> deferredItems,PlanStatus status) {
    public enum PlanStatus { READY, READY_WITH_DEFERRED, BLOCKED }
    public enum DeferredKind { OFFICIAL, BONUS, GATE_REVIEW }
    /** Plan-time judgment from BE3 code. Finalization recomposes and rejects on mismatch; it is not the published value. */
    /**
     * @param evidence 충족(SATISFIED) 판정을 뒷받침한 회사 근거(056 ID). 2단계 분류가 조건마다 인용한 회사 근거에서 만들고, 계획 해시가 함께 덮는다.
     *                 계획을 재사용한 실행(분류를 다시 부르지 않음)이 저장 단계에서 근거를 꺼내 쓴다(A안, 11-10). 충족 판정에만 붙는다.
     *                 규칙 ID 순서, 근거는 소문자 UUID 문자열 순서로 정렬한다.
     */
    public record Eligibility(JudgmentStatus summary,Map<UUID,JudgmentStatus> judgments,boolean reviewRequired,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY) Map<UUID,List<UUID>> evidence) {
        public Eligibility { Objects.requireNonNull(summary); judgments=Collections.unmodifiableMap(new TreeMap<>(judgments));
            var sorted=new TreeMap<UUID,List<UUID>>();
            if(evidence!=null) for(var entry:evidence.entrySet()) {
                if(entry.getKey()==null || entry.getValue()==null || entry.getValue().stream().anyMatch(Objects::isNull))
                    throw new IllegalArgumentException("eligibility evidence identity");
                if(judgments.get(entry.getKey())!=JudgmentStatus.SATISFIED) throw new IllegalArgumentException("eligibility evidence is only for satisfied judgments");
                var byText=new TreeMap<String,UUID>(); entry.getValue().forEach(id->byText.put(id.toString(),id));
                if(!byText.isEmpty()) sorted.put(entry.getKey(),List.copyOf(byText.values()));
            }
            evidence=Collections.unmodifiableMap(sorted); }
        /** 근거 칸 이전 형식(근거 없음). */
        public Eligibility(JudgmentStatus summary,Map<UUID,JudgmentStatus> judgments,boolean reviewRequired) { this(summary,judgments,reviewRequired,Map.of()); }
    }
    public record OfficialItem(UUID criterionId,BigDecimal maxScore,String method,String rubricId,List<EvidenceRef> allowedEvidence,boolean evaluable) {
        public OfficialItem { Objects.requireNonNull(criterionId); Objects.requireNonNull(maxScore); if(maxScore.signum()<0) throw new IllegalArgumentException("maxScore");
            if(method==null || method.isBlank() || rubricId==null || rubricId.isBlank()) throw new IllegalArgumentException("method/rubricId");
            allowedEvidence=EvidenceRef.sorted(allowedEvidence); }
    }
    public record BonusItem(String criterionCode,String targetScope,BigDecimal cap,String rubricId,List<EvidenceRef> allowedEvidence,String approvalBasis) {
        public BonusItem { if(criterionCode==null || criterionCode.isBlank() || rubricId==null || rubricId.isBlank() || approvalBasis==null || approvalBasis.isBlank())
            throw new IllegalArgumentException("bonus item identity"); if(cap==null || cap.signum()<=0) throw new IllegalArgumentException("cap");
            allowedEvidence=EvidenceRef.sorted(allowedEvidence); }
    }
    public record DeferredItem(String itemRef,DeferredKind kind,String reason) {
        public DeferredItem { if(itemRef==null || itemRef.isBlank() || reason==null || reason.isBlank()) throw new IllegalArgumentException("deferred item"); Objects.requireNonNull(kind); }
    }
    public ScoringPlan {
        Objects.requireNonNull(fixedVersions); Objects.requireNonNull(planId); Objects.requireNonNull(analysisId); Objects.requireNonNull(classificationRequestId); Objects.requireNonNull(eligibility); Objects.requireNonNull(status);
        if(planVersion==null || planVersion.isBlank() || rubricVersion==null || rubricVersion.isBlank()) throw new IllegalArgumentException("planVersion/rubricVersion");
        if(!CanonicalHashing.isSha256Hex(inputHash) || !CanonicalHashing.isSha256Hex(manifestChecksum)) throw new IllegalArgumentException("inputHash/manifestChecksum");
        officialItems=List.copyOf(officialItems); bonusItems=List.copyOf(bonusItems); deferredItems=List.copyOf(deferredItems);
        ClassificationInput.unique(officialItems.stream().map(OfficialItem::criterionId).toList(),"official item");
        ClassificationInput.unique(bonusItems.stream().map(BonusItem::criterionCode).toList(),"bonus item");
        ClassificationInput.unique(deferredItems.stream().map(DeferredItem::itemRef).toList(),"deferred item");
        if(planHash!=null && !planHash.equals(hashOf(planId,planVersion,analysisId,inputHash,classificationRequestId,fixedVersions,manifestChecksum,rubricVersion,eligibility,officialItems,bonusItems,deferredItems,status)))
            throw new IllegalArgumentException("planHash does not match plan content");
    }
    /** Hash of everything but planHash; a changed plan always has a new hash. */
    public String computeHash() {
        return hashOf(planId,planVersion,analysisId,inputHash,classificationRequestId,fixedVersions,manifestChecksum,rubricVersion,eligibility,officialItems,bonusItems,deferredItems,status);
    }
    public String canonicalTextForHash() {
        return CanonicalHashing.canonicalJson(new ScoringPlan(planId,planVersion,null,analysisId,inputHash,
            classificationRequestId,fixedVersions,manifestChecksum,rubricVersion,eligibility,officialItems,bonusItems,deferredItems,status));
    }
    private static String hashOf(UUID planId,String planVersion,UUID analysisId,String inputHash,UUID classificationRequestId,ClassificationInput.FixedVersions fixedVersions,String manifestChecksum,String rubricVersion,
                                 Eligibility eligibility,List<OfficialItem> officialItems,List<BonusItem> bonusItems,List<DeferredItem> deferredItems,PlanStatus status) {
        return CanonicalHashing.sha256(new ScoringPlan(planId,planVersion,null,analysisId,inputHash,classificationRequestId,fixedVersions,manifestChecksum,rubricVersion,
            eligibility,officialItems,bonusItems,deferredItems,status));
    }
    public ScoringPlan sealed() { return planHash!=null?this:new ScoringPlan(planId,planVersion,computeHash(),analysisId,inputHash,classificationRequestId,fixedVersions,
        manifestChecksum,rubricVersion,eligibility,officialItems,bonusItems,deferredItems,status); }
    public List<OfficialItem> scorableOfficialItems() { return officialItems.stream().filter(OfficialItem::evaluable).toList(); }
    /** 모델 없이 만든 계획(기준 0건): 공식·가산·보류 항목이 모두 없고 BLOCKED. 분류 CALL 없이 등록되는 유일한 계획 모양. */
    public boolean builtWithoutModel() { return officialItems.isEmpty() && bonusItems.isEmpty() && deferredItems.isEmpty() && status==PlanStatus.BLOCKED; }
    public boolean hasScorableItems() { return !scorableOfficialItems().isEmpty() || !bonusItems.isEmpty(); }
}

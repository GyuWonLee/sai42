package a509.sai42.analysis.llm.api;
import java.math.BigDecimal;
import java.util.*;
import a509.sai42.common.domain.DataBasis;
/**
 * BE3-internal common model for the first (classification) stage. It is not a provider request format; adapters
 * turn it into an LLM prompt or an AI classification request. Field names follow the design note and remain proposals.
 */
public record ClassificationInput(UUID classificationRequestId,UUID analysisId,String inputHash,UUID companyId,DataBasis dataBasis,
                                  Map<String,String> applicationContext,FixedVersions fixedVersions,
                                  String criteriaCatalogVersion,String classificationPolicyVersion,String promptVersion,
                                  List<CatalogCriterion> criteriaCatalog,List<EligibilityRule> eligibilityRules,
                                  List<OfficialCriterion> officialCriteria,List<Task> tasks,List<CompanyFact> company,
                                  List<AllowedEvidence> allowedEvidence,EvidenceSelection evidenceSelection,List<CoverageNote> inputCoverage) {
    public record FixedVersions(UUID profileRevisionId,long profileVersion,String profileHash,UUID noticeVersionId,long noticeVersionNo,String adoptionGeneration,
                                String noticeInputHash,String structureVersion,String canonicalHash) {
        public FixedVersions { Objects.requireNonNull(profileRevisionId); Objects.requireNonNull(noticeVersionId);
            if(profileVersion<=0 || noticeVersionNo<=0 || profileHash==null || profileHash.isBlank()) throw new IllegalArgumentException("Invalid fixed versions");
            // BE2 NoticeCanonicalJson hashes are opaque: retain them verbatim, never recompute using BE3 JSON.
            text(noticeInputHash,"noticeInputHash"); text(structureVersion,"structureVersion"); text(canonicalHash,"canonicalHash"); }
    }
    /** BE3 criteria list entry. allowedUse says where the criterion may apply; exclusionRules are literal policy text. */
    public record CatalogCriterion(String code,String definition,String allowedUse,List<String> exclusionRules) {
        public CatalogCriterion { text(code,"code"); text(definition,"definition"); text(allowedUse,"allowedUse"); exclusionRules=List.copyOf(exclusionRules); }
    }
    public record EligibilityRule(UUID ruleId,UUID parentRuleId,String kind,String logicalOperator,boolean mandatory,String requirement,
                                  String applicationScope,List<EvidenceRef> noticeEvidence) {
        public EligibilityRule { Objects.requireNonNull(ruleId); text(kind,"kind"); text(requirement,"requirement"); text(applicationScope,"applicationScope");
            noticeEvidence=EvidenceRef.sorted(noticeEvidence); }
    }
    /**
     * Official evaluation item with the fixed max score copied from the extracted source (BE2-approved ID). The model may never change the score or hierarchy.
     * @param method BE3 method code (QUALITATIVE, QUANTITATIVE or a not-evaluable method such as PRICE)
     * @param detail source criterion text and formula as extracted at stage 1 (null for legacy seeds)
     */
    public record OfficialCriterion(UUID criterionId,UUID parentId,String title,BigDecimal maxScore,String unit,String method,String detail,List<EvidenceRef> noticeEvidence) {
        public OfficialCriterion(UUID criterionId,UUID parentId,String title,BigDecimal maxScore,String unit,String method,List<EvidenceRef> noticeEvidence) {
            this(criterionId,parentId,title,maxScore,unit,method,null,noticeEvidence);
        }
        /**
         * 배점(004 official_points)이 없는 적격/부적격·배점 미기재 항목은 채점 잎이 아니므로 이 목록에 넣지 않는다(조립 단계에서 제외).
         * 배점은 있는데 채점 방식(scoring_method_text)이 없는 항목은 만들 수는 있되 계획 단계에서 PLAN_NOT_READY(METHOD_MISSING)로 끝난다
         * (BE2 11-06 전제 1). method는 공백이면 null로 정규화한다.
         */
        public OfficialCriterion { Objects.requireNonNull(criterionId); text(title,"title");
            if(maxScore==null || maxScore.signum()<0) throw new IllegalArgumentException("maxScore must be >= 0");
            method=method==null || method.isBlank()?null:method;
            noticeEvidence=EvidenceRef.sorted(noticeEvidence); }
        /** 채점 방식이 고정 입력에 있는지. 없으면 계획에서 보류·미준비로 처리한다. */
        public boolean hasMethod() { return method!=null; }
    }
    public record Task(UUID taskId,String purpose,String technology,String deliverables,String scope,List<EvidenceRef> noticeEvidence) {
        public Task { Objects.requireNonNull(taskId); text(purpose,"purpose"); noticeEvidence=EvidenceRef.sorted(noticeEvidence); }
    }
    /** Frozen company fact: profile item or performance record projection plus its verification level. */
    public record CompanyFact(String factId,String kind,String field,Map<String,Object> scope,String valueText,String sourceType,
                              String verificationStatus,List<EvidenceRef> evidence) {
        public CompanyFact { text(factId,"factId"); text(kind,"kind"); text(field,"field"); text(sourceType,"sourceType"); text(verificationStatus,"verificationStatus");
            scope=scope==null?Map.of():Collections.unmodifiableMap(new TreeMap<>(scope)); evidence=EvidenceRef.sorted(evidence); }
    }
    public record EvidenceSelection(AssessmentExecutionManifest.SelectionMethod method,String selectorVersion,int candidateBudget,
                                    Map<String,List<EvidenceRef>> selectedByQuery) {
        public EvidenceSelection(AssessmentExecutionManifest.SelectionMethod method,String selectorVersion,int candidateBudget) {
            this(method,selectorVersion,candidateBudget,Map.of());
        }
        public EvidenceSelection {
            Objects.requireNonNull(method);
            text(selectorVersion,"selectorVersion");
            if(candidateBudget<=0) throw new IllegalArgumentException("candidateBudget");
            var frozen=new TreeMap<String,List<EvidenceRef>>();
            selectedByQuery.forEach((key,refs)->frozen.put(key,EvidenceRef.sorted(refs)));
            selectedByQuery=Collections.unmodifiableMap(frozen);
        }
        public boolean permitsOfficial(UUID criterionId,Collection<EvidenceRef> refs) {
            return selectedByQuery.isEmpty()
                || selectedByQuery.getOrDefault("criterion:"+criterionId,List.of()).containsAll(refs);
        }
    }
    public ClassificationInput {
        Objects.requireNonNull(classificationRequestId); Objects.requireNonNull(analysisId); Objects.requireNonNull(companyId); Objects.requireNonNull(dataBasis);
        Objects.requireNonNull(fixedVersions); Objects.requireNonNull(evidenceSelection);
        if(!CanonicalHashing.isSha256Hex(inputHash)) throw new IllegalArgumentException("inputHash must be sha256 hex");
        text(criteriaCatalogVersion,"criteriaCatalogVersion"); text(classificationPolicyVersion,"classificationPolicyVersion"); text(promptVersion,"promptVersion");
        applicationContext=applicationContext==null?Map.of():Collections.unmodifiableMap(new TreeMap<>(applicationContext));
        criteriaCatalog=List.copyOf(criteriaCatalog); eligibilityRules=List.copyOf(eligibilityRules); officialCriteria=List.copyOf(officialCriteria);
        tasks=List.copyOf(tasks); company=List.copyOf(company); allowedEvidence=List.copyOf(allowedEvidence); inputCoverage=List.copyOf(inputCoverage);
        unique(criteriaCatalog.stream().map(CatalogCriterion::code).toList(),"criteria code");
        unique(eligibilityRules.stream().map(EligibilityRule::ruleId).toList(),"ruleId");
        unique(officialCriteria.stream().map(OfficialCriterion::criterionId).toList(),"criterionId");
        unique(tasks.stream().map(Task::taskId).toList(),"taskId");
        unique(company.stream().map(CompanyFact::factId).toList(),"factId");
        unique(allowedEvidence.stream().map(AllowedEvidence::ref).toList(),"evidence ref");
        Set<UUID> ruleIds=new HashSet<>(); eligibilityRules.forEach(rule->ruleIds.add(rule.ruleId()));
        for(var rule:eligibilityRules) if(rule.parentRuleId()!=null && !ruleIds.contains(rule.parentRuleId())) throw new IllegalArgumentException("Parent rule outside input");
        Set<UUID> criterionIds=new HashSet<>(); officialCriteria.forEach(c->criterionIds.add(c.criterionId()));
        for(var criterion:officialCriteria) if(criterion.parentId()!=null && !criterionIds.contains(criterion.parentId())) throw new IllegalArgumentException("Parent criterion outside input");
        if(dataBasis==DataBasis.PUBLIC_ONLY) for(var fact:company) if(PRIVATE_SOURCES.contains(fact.sourceType())) throw new IllegalArgumentException("Private source in PUBLIC_ONLY input");
        if(dataBasis==DataBasis.PUBLIC_ONLY) for(var evidence:allowedEvidence) if(PRIVATE_SOURCES.contains(evidence.sourceType())) throw new IllegalArgumentException("Private evidence in PUBLIC_ONLY input");
        for(var fact:company) for(var ref:fact.evidence()) if(ref.domain()!=EvidenceDomain.COMPANY) throw new IllegalArgumentException("Company fact cites notice evidence");
    }
    private static final Set<String> PRIVATE_SOURCES=Set.of("USER_SUPPLEMENT","USER_INPUT","COMPANY_DOCUMENT");
    public Set<EvidenceRef> allowedRefs() { Set<EvidenceRef> refs=new TreeSet<>(); allowedEvidence.forEach(e->refs.add(e.ref())); return Collections.unmodifiableSet(refs); }
    public Set<UUID> ruleIds() { Set<UUID> ids=new LinkedHashSet<>(); eligibilityRules.forEach(r->ids.add(r.ruleId())); return ids; }
    public Set<UUID> criterionIds() { Set<UUID> ids=new LinkedHashSet<>(); officialCriteria.forEach(c->ids.add(c.criterionId())); return ids; }
    public Set<String> catalogCodes() { Set<String> codes=new LinkedHashSet<>(); criteriaCatalog.forEach(c->codes.add(c.code())); return codes; }
    public ClassificationInput withEvidence(List<AllowedEvidence> evidence,EvidenceSelection selection,List<CoverageNote> coverage) {
        return new ClassificationInput(classificationRequestId,analysisId,inputHash,companyId,dataBasis,applicationContext,fixedVersions,criteriaCatalogVersion,
            classificationPolicyVersion,promptVersion,criteriaCatalog,eligibilityRules,officialCriteria,tasks,company,evidence,selection,coverage);
    }
    static void text(String value,String name) { if(value==null || value.isBlank()) throw new IllegalArgumentException(name+" required"); }
    static <T> void unique(List<T> values,String name) { if(new HashSet<>(values).size()!=values.size()) throw new IllegalArgumentException("Duplicate "+name); }
}

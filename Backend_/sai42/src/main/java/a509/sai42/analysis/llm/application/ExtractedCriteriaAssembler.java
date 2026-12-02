package a509.sai42.analysis.llm.application;

import java.util.*;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.analysis.llm.api.ClassificationInput.*;
import a509.sai42.analysis.llm.api.DocumentExtractionResponse.Candidate;
import a509.sai42.analysis.llm.api.DocumentExtractionResponse.Kind;

/**
 * Builds the stage-2 input from the approved stage-1 extraction (계약 4.2 → 5.2): official criteria and tasks are the
 * extracted candidates under the BE2-approved fixed IDs, their source citations become NOTICE evidence, and the frozen
 * company projection is the only company input. Eligibility rules keep the BE3 structure needed for server judgments
 * and every extracted participation condition must map to one; an adopted rule without an extracted candidate keeps only
 * its own 010 evidence (BE2 187, 2026-11-09). Nothing here comes from an independently assembled seed.
 */
public final class ExtractedCriteriaAssembler {
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(ExtractedCriteriaAssembler.class);
    public static final String NOTICE_SOURCE_TYPE="NOTICE_DOCUMENT";
    public ClassificationInput assemble(ClassificationInput seed,DocumentExtractionResponse extraction,NoticeExtractionApproval.Approved approved,CompanyFact companyFact) {
        Map<String,Candidate> byId=new LinkedHashMap<>();
        for(var c:extraction.candidates()) if(byId.put(c.candidateId(),c)!=null) throw fail("Duplicate extraction candidate");
        var ids=approved.candidateIds();
        for(var key:ids.keySet()) if(!byId.containsKey(key)) throw fail("Approval maps a candidate that was not extracted");
        if(new HashSet<>(ids.values()).size()!=ids.size()) throw fail("Approval maps two candidates to one fixed ID");
        // Source citations are the notice evidence the later stages may quote; the text hash binds the exact quote.
        Map<EvidenceRef,AllowedEvidence> allowed=new TreeMap<>();
        Map<String,List<EvidenceRef>> citedBy=new HashMap<>();
        List<CoverageNote> coverage=new ArrayList<>(seed.inputCoverage()); int omittedCitations=0;
        for(var c:extraction.candidates()) {
            List<EvidenceRef> refs=new ArrayList<>();
            // BE2 11-07: when the approval maps citations to 009 evidence_span ids, the span id is the evidence identity
            // (one allowed entry per overlapping span, same fragment and quote hash, any one of them satisfies a later cite).
            // MappedNoticeExtractionApproval holds incomplete mappings before reaching this assembler.
            var spans=approved.citationSpans().get(c.candidateId());
            for(var citation:c.citations()) {
                String fragment="p"+citation.page()+":"+citation.location();
                Map<String,Object> scope=Map.of("page",citation.page(),"location",citation.location());
                if(spans==null) {
                    var ref=AllowedEvidence.ref(EvidenceDomain.NOTICE,citation.documentId(),fragment,citation.quote());
                    allowed.putIfAbsent(ref,new AllowedEvidence(ref,citation.quote(),NOTICE_SOURCE_TYPE,scope,citation.documentId()+"#"+fragment));
                    refs.add(ref);
                    continue;
                }
                boolean mapped=false;
                for(var span:spans) {
                    if (!span.matches(citation.documentId(), citation.page(), citation.location())) continue;
                    var ref=AllowedEvidence.ref(EvidenceDomain.NOTICE,span.spanId(),fragment,citation.quote());
                    allowed.putIfAbsent(ref,new AllowedEvidence(ref,citation.quote(),NOTICE_SOURCE_TYPE,scope,citation.documentId()+"#"+fragment+"#span"+span.order()));
                    refs.add(ref); mapped=true;
                }
                if(!mapped) omittedCitations++;
            }
            citedBy.put(c.candidateId(),refs);
        }
        if(omittedCitations>0) coverage.add(new CoverageNote(CoverageNote.Kind.OMITTED,"noticeCitations","NO_009_SPAN_MAPPING",omittedCitations));
        for(var evidence:seed.allowedEvidence()) {
            if(evidence.ref().domain()==EvidenceDomain.COMPANY) allowed.putIfAbsent(evidence.ref(),evidence);
        }
        List<OfficialCriterion> official=new ArrayList<>(); List<Task> tasks=new ArrayList<>(); List<UUID> unscored=new ArrayList<>();
        // BE2 11-06 전제 1·4: 배점 없는 공식 항목(적격/부적격·배점 미기재·제목만 있는 부모)은 채점 잎이 아니다.
        // 제외하되 자식은 가장 가까운 배점 있는 조상에 다시 연결하고(없으면 최상위), 자식이 모두 제외된 부모는 자기 배점으로 잎이 된다.
        Set<String> unscoredCandidates=new HashSet<>();
        for(var c:extraction.candidates()) if(c.kind().official() && c.maxScore()==null) unscoredCandidates.add(c.candidateId());
        for(var c:extraction.candidates()) {
            UUID id=ids.get(c.candidateId());
            if(c.kind().official()) {
                if(id==null) throw fail("Official criterion lacks an approved fixed ID");
                if(c.maxScore()==null) { unscored.add(id); continue; }
                UUID parent=null;
                String parentCandidateId=c.parentId();
                while(parentCandidateId!=null && unscoredCandidates.contains(parentCandidateId)) parentCandidateId=byId.get(parentCandidateId).parentId();
                if(parentCandidateId!=null) {
                    var parentCandidate=byId.get(parentCandidateId);
                    if(parentCandidate==null || !parentCandidate.kind().official() || (parent=ids.get(parentCandidateId))==null) throw fail("Official criterion parent is not an approved official criterion");
                }
                String method=approved.methods().getOrDefault(id,c.kind()==Kind.OFFICIAL_QUANTITATIVE?"QUANTITATIVE":"QUALITATIVE");
                String detail=c.method()==null?c.detail():c.detail()+" / "+c.method();
                official.add(new OfficialCriterion(id,parent,c.title(),c.maxScore(),c.unit(),method,detail,citedBy.get(c.candidateId())));
            } else if(c.kind()==Kind.TASK) {
                if(id==null) throw fail("Task candidate lacks an approved fixed ID");
                tasks.add(new Task(id,c.title(),null,null,c.detail(),citedBy.get(c.candidateId())));
            }
        }
        // 덮어쓰지 않도록 규칙별 후보 목록으로 모은다. 다:1(같은 010에 자격 후보 둘 이상)은 인용을 합치지 않고
        // 거절한다. 포트 불변식(한 고정 ID에 한 후보)과 BE2 매처(둘 다 대응 취소 → 승인 대기)가 앞에서 막으므로 여기 오면 계약 위반이다.
        Map<UUID,List<String>> ruleCandidates=new HashMap<>();
        for(var entry:ids.entrySet()) if(byId.get(entry.getKey()).kind()==Kind.ELIGIBILITY)
            ruleCandidates.computeIfAbsent(entry.getValue(),k->new ArrayList<>()).add(entry.getKey());
        for(var listed:ruleCandidates.values())
            if(listed.size()>1) throw fail("Two eligibility candidates map to one rule; hold for review instead of merging citations");
        Map<UUID,String> ruleCandidate=new HashMap<>();
        ruleCandidates.forEach((rule,listed)->ruleCandidate.put(rule,listed.getFirst()));
        List<EligibilityRule> rules=new ArrayList<>(); int uncited=0;
        for(var rule:seed.eligibilityRules()) {
            String candidate=ruleCandidate.remove(rule.ruleId());
            // 추출 후보가 없는 채택 010(LOGICAL 묶음, 1단계가 놓친 조건)은 막지 않는다. 서버 판정은 010 원문과
            // 그 013 근거로 하고, 추출 인용은 근거를 보탤 뿐이다. 그런 규칙은 010 자체 근거 중 허용된 것만 쓴다.
            Set<EvidenceRef> refs=new TreeSet<>(candidate==null?List.of():citedBy.get(candidate));
            if(candidate==null) uncited++;
            for(var ref:rule.noticeEvidence()) if(allowed.containsKey(ref)) refs.add(ref);
            rules.add(new EligibilityRule(rule.ruleId(),rule.parentRuleId(),rule.kind(),rule.logicalOperator(),rule.mandatory(),rule.requirement(),rule.applicationScope(),List.copyOf(refs)));
        }
        if(!ruleCandidate.isEmpty()) throw fail("Extracted participation condition has no structured eligibility rule");
        if(uncited>0) log.info("eligibility_rules_without_extraction analysisId={} count={}",seed.analysisId(),uncited);
        if(!unscored.isEmpty()) log.info("unscored_official_criteria analysisId={} criterionIds={}",seed.analysisId(),unscored);
        var context=new TreeMap<String,String>(seed.applicationContext());
        context.remove(ScopedSourceReview.KEY);
        // Retain diagnostics under the response checksum; informational notes are not eligibility evidence or points.
        if(extraction.review()!=null) {
            context.put("extractionReviewSchema",ExtractionReview.SCHEMA);
            context.put("extractionReview",CanonicalHashing.canonicalJson(extraction.review()));
        }
        return new ClassificationInput(seed.classificationRequestId(),seed.analysisId(),seed.inputHash(),seed.companyId(),seed.dataBasis(),context,
            seed.fixedVersions(),seed.criteriaCatalogVersion(),seed.classificationPolicyVersion(),seed.promptVersion(),seed.criteriaCatalog(),rules,official,tasks,
            List.of(companyFact),List.copyOf(allowed.values()),seed.evidenceSelection(),coverage);
    }
    private static AssessmentFailure fail(String message) { return new AssessmentFailure(AssessmentFailure.Stage.EXTRACTION,AssessmentFailure.Kind.VALIDATION,message); }
}

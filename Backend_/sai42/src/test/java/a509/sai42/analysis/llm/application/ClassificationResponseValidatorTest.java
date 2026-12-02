package a509.sai42.analysis.llm.application;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.analysis.eligibility.JudgmentStatus;
import a509.sai42.analysis.llm.api.*;
import static a509.sai42.analysis.llm.AssessmentFixtures.*;
import static a509.sai42.analysis.llm.api.ClassificationResponse.*;
import static org.junit.jupiter.api.Assertions.*;
class ClassificationResponseValidatorTest {
    ClassificationInput input=seed(); ClassificationResponseValidator validator=new ClassificationResponseValidator(); ClassificationResponseParser parser=new ClassificationResponseParser();
    ClassificationResponse valid() { return parser.parse(classificationAnswer(new JsonMapper().valueToTree(input),judgments())); }
    ClassificationResponse with(List<GateCandidate> gates,List<OfficialMapping> officials,List<BonusCandidate> bonus,List<OverlapEntry> overlap,List<Unresolved> unresolved) {
        var v=valid(); return new ClassificationResponse(v.classificationRequestId(),v.inputHash(),v.classificationPolicyVersion(),v.promptVersion(),
            gates==null?v.gateCandidates():gates,officials==null?v.officialMappings():officials,bonus==null?v.bonusCandidates():bonus,overlap==null?v.overlapMap():overlap,unresolved==null?v.unresolved():unresolved);
    }
    @Test void validAnswerIsAcceptedWithDistinctBonusAndMatchingGates() {
        var verdict=validator.validate(input,valid(),judgments());
        assertEquals(ClassificationResponseValidator.Status.VALIDATED,verdict.status());
        assertEquals(ClassificationResponseValidator.BonusDecision.ACCEPTED,verdict.bonus().get(CODE_TECH).decision());
        assertEquals(2,verdict.officials().size()); assertTrue(verdict.gateMismatches().isEmpty());
    }
    @Test void identityMismatchIsRejected() {
        var v=valid();
        var wrong=new ClassificationResponse(UUID.randomUUID(),v.inputHash(),v.classificationPolicyVersion(),v.promptVersion(),v.gateCandidates(),v.officialMappings(),v.bonusCandidates(),v.overlapMap(),v.unresolved());
        assertEquals(AssessmentFailure.Kind.VALIDATION,assertThrows(AssessmentFailure.class,()->validator.validate(input,wrong,judgments())).kind());
    }
    @Test void missingServerJudgmentsCannotSilentlyApproveModelGates() {
        assertThrows(AssessmentFailure.class,()->validator.validate(input,valid(),Map.of()));
    }
    @Test void noticeEvidenceCannotBeRelabeledAsCompanyBonusEvidence() {
        var notice=evidence().stream().filter(e->e.ref().domain()==EvidenceDomain.NOTICE).findFirst().orElseThrow().ref();
        var bonus=List.of(new BonusCandidate(CODE_TECH,"scope","distinct",List.of(notice),List.of()));
        assertThrows(AssessmentFailure.class,()->validator.validate(input,with(null,null,bonus,null,null),judgments()));
    }
    @Test void missingDuplicateOrForeignOfficialItemsAndGatesAreRejected() {
        var v=valid(); var official=v.officialMappings().getFirst();
        assertThrows(AssessmentFailure.class,()->validator.validate(input,with(null,List.of(official),null,null,null),judgments()));
        assertThrows(AssessmentFailure.class,()->validator.validate(input,with(null,List.of(official,official,v.officialMappings().get(1)),null,null,null),judgments()));
        var foreign=new OfficialMapping(UUID.randomUUID(),List.of(CODE_FIT),true,"x",List.of());
        assertThrows(AssessmentFailure.class,()->validator.validate(input,with(null,List.of(official,v.officialMappings().get(1),foreign),null,null,null),judgments()));
        assertThrows(AssessmentFailure.class,()->validator.validate(input,with(List.of(v.gateCandidates().getFirst()),null,null,null,null),judgments()));
    }
    @Test void forgedEvidenceAndUnknownCodesAreRejected() {
        var v=valid(); var forged=AllowedEvidence.ref(EvidenceDomain.COMPANY,UUID.randomUUID(),"zz","not sent");
        var mapping=new OfficialMapping(CRIT_Q,List.of(CODE_FIT),true,"x",List.of(forged));
        assertThrows(AssessmentFailure.class,()->validator.validate(input,with(null,List.of(mapping,v.officialMappings().get(1)),null,null,null),judgments()));
        var unknownCode=new OfficialMapping(CRIT_Q,List.of("NOT_A_CODE"),true,"x",List.of());
        assertThrows(AssessmentFailure.class,()->validator.validate(input,with(null,List.of(unknownCode,v.officialMappings().get(1)),null,null,null),judgments()));
        var noticeAsCompany=new OfficialMapping(CRIT_Q,List.of(CODE_FIT),true,"x",List.of(evidence().get(3).ref()));
        assertThrows(AssessmentFailure.class,()->validator.validate(input,with(null,List.of(noticeAsCompany,v.officialMappings().get(1)),null,null,null),judgments()));
    }
    @Test void bonusIsDeferredNotRejectedWhenMeaningIsUnresolvedOrDuplicatesOfficial() {
        var evidenceRef=evidence().getFirst().ref();
        var dup=List.of(new OverlapEntry(CODE_TECH,CRIT_Q,TargetKind.OFFICIAL,Relation.DUPLICATE,"전체",null,"same"));
        assertEquals("ROLE_CONFLICT_DUPLICATE_OF_OFFICIAL",validator.validate(input,with(null,null,null,dup,null),judgments()).bonus().get(CODE_TECH).reason());
        var partial=List.of(new OverlapEntry(CODE_TECH,CRIT_Q,TargetKind.OFFICIAL,Relation.PARTIAL_OVERLAP,"일부",null,"x"));
        assertEquals("PARTIAL_OVERLAP_WITHOUT_REMAINING_SCOPE",validator.validate(input,with(null,null,null,partial,null),judgments()).bonus().get(CODE_TECH).reason());
        var partialOk=List.of(new OverlapEntry(CODE_TECH,CRIT_Q,TargetKind.OFFICIAL,Relation.PARTIAL_OVERLAP,"일부","운영 교육","x"));
        assertEquals(ClassificationResponseValidator.BonusDecision.ACCEPTED,validator.validate(input,with(null,null,null,partialOk,null),judgments()).bonus().get(CODE_TECH).decision());
        assertEquals("NO_OVERLAP_MAPPING",validator.validate(input,with(null,null,null,List.of(),null),judgments()).bonus().get(CODE_TECH).reason());
        var unresolved=List.of(new Unresolved("AMBIGUOUS_TEXT",CODE_TECH,"unclear"));
        assertEquals("UNRESOLVED_SUBJECT",validator.validate(input,with(null,null,null,null,unresolved),judgments()).bonus().get(CODE_TECH).reason());
        var noScope=List.of(new BonusCandidate(CODE_TECH,null,"why",List.of(evidenceRef),List.of()));
        assertEquals("MISSING_SCOPE_OR_REASON",validator.validate(input,with(null,null,noScope,null,null),judgments()).bonus().get(CODE_TECH).reason());
    }
    @Test void gateCandidateDisagreeingWithServerFlagsReviewButServerJudgmentStays() {
        Map<UUID,JudgmentStatus> server=new LinkedHashMap<>(); server.put(RULE_A,JudgmentStatus.COMPANY_INFO_REQUIRED); server.put(RULE_B,null);
        var verdict=validator.validate(input,valid(),server);
        assertEquals(ClassificationResponseValidator.Status.REVIEW_REQUIRED,verdict.status()); assertEquals(List.of(RULE_A),verdict.gateMismatches());
        var naGate=new GateCandidate(RULE_B,JudgmentStatus.SATISFIED,false,"x",List.of());
        var v=valid(); var gates=List.of(v.gateCandidates().getFirst(),naGate);
        assertEquals(List.of(RULE_B),validator.validate(input,with(gates,null,null,null,null),judgments()).gateMismatches());
    }
    @Test void parserRejectsMalformedShapesWithoutDefaulting() {
        assertEquals(AssessmentFailure.Kind.MALFORMED,assertThrows(AssessmentFailure.class,()->parser.parse("not json")).kind());
        assertEquals(AssessmentFailure.Kind.MALFORMED,assertThrows(AssessmentFailure.class,()->parser.parse("{\"gateCandidates\":[]}")).kind());
        String fenced="```json\n"+classificationAnswer(new JsonMapper().valueToTree(input),judgments())+"\n```";
        assertEquals(input.classificationRequestId(),parser.parse(fenced).classificationRequestId());
    }
    @Test void officialEvidenceSelectedForAnotherCriterionIsKeptAndRecorded() {
        // 2026-11-17 운영: 다른 기준용 회사 근거 인용으로 응답 전체가 거절됐고, 인용을 빼면 근거 1건 항목이 0점이 됐다. 그대로 쓰고 기록만 남긴다.
        var company=evidence().stream().filter(e->e.ref().domain()==EvidenceDomain.COMPANY).map(AllowedEvidence::ref).toList();
        var own=company.get(0); var other=company.get(1);
        var selection=new ClassificationInput.EvidenceSelection(input.evidenceSelection().method(),input.evidenceSelection().selectorVersion(),20,
            Map.of("criterion:"+CRIT_Q,List.of(own),"criterion:"+CRIT_P,List.of(other)));
        var scoped=input.withEvidence(input.allowedEvidence(),selection,input.inputCoverage());
        var v=valid(); var p=v.officialMappings().stream().filter(m->m.criterionId().equals(CRIT_P)).findFirst().orElseThrow();
        var mapping=new OfficialMapping(CRIT_Q,List.of(CODE_FIT),true,"x",List.of(own,other));
        var verdict=validator.validate(scoped,with(null,List.of(mapping,new OfficialMapping(CRIT_P,p.criteriaCodes(),p.evaluable(),p.reason(),List.of())),null,null,null),judgments());
        assertEquals(EvidenceRef.sorted(List.of(own,other)),verdict.officials().get(CRIT_Q).companyEvidence());
        assertTrue(verdict.findings().contains("OFFICIAL_EVIDENCE_OUTSIDE_SELECTION:"+CRIT_Q+":"+other.evidenceId()));
        var forged=AllowedEvidence.ref(EvidenceDomain.COMPANY,UUID.randomUUID(),"zz","not sent");
        var outside=new OfficialMapping(CRIT_Q,List.of(CODE_FIT),true,"x",List.of(forged));
        assertThrows(AssessmentFailure.class,()->validator.validate(scoped,with(null,List.of(outside,p),null,null,null),judgments()));
    }
}

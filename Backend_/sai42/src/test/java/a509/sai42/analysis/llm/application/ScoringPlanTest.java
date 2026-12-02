package a509.sai42.analysis.llm.application;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.analysis.eligibility.JudgmentStatus;
import a509.sai42.analysis.llm.api.*;
import static a509.sai42.analysis.llm.AssessmentFixtures.*;
import static org.junit.jupiter.api.Assertions.*;
class ScoringPlanTest {
    ClassificationInput input=seed(); AssessmentExecutionManifest manifest=manifest();
    ScoringPlanFactory factory=new ScoringPlanFactory(rubrics()); ScoringPlanValidator validator=new ScoringPlanValidator();
    ClassificationResponseValidator.Verdict verdict(Map<UUID,JudgmentStatus> server) {
        var response=new ClassificationResponseParser().parse(classificationAnswer(new JsonMapper().valueToTree(input),judgments()));
        return new ClassificationResponseValidator().validate(input,response,server);
    }
    @Test void priceItemIsDeferredBonusWaitsForPolicyAndQualitativeItemIsPlannedWithFixedMaxScore() {
        var plan=factory.create(input,verdict(judgments()),manifest,JudgmentStatus.SATISFIED,judgments());
        validator.validate(plan,input,manifest);
        assertEquals(ScoringPlan.PlanStatus.READY_WITH_DEFERRED,plan.status()); assertNotNull(plan.planHash());
        assertEquals(List.of(CRIT_Q),plan.officialItems().stream().map(ScoringPlan.OfficialItem::criterionId).toList());
        assertEquals(new BigDecimal("20"),plan.officialItems().getFirst().maxScore()); assertEquals("official-qualitative-v1",plan.officialItems().getFirst().rubricId());
        assertTrue(plan.bonusItems().isEmpty());
        assertEquals(Set.of(CRIT_P.toString(),CODE_TECH),plan.deferredItems().stream().map(ScoringPlan.DeferredItem::itemRef).collect(java.util.stream.Collectors.toSet()));
        assertTrue(plan.deferredItems().stream().anyMatch(d->d.reason().equals("METHOD_REQUIRES_ABSENT_INPUT:PRICE")));
        assertTrue(plan.deferredItems().stream().anyMatch(d->d.reason().equals("POLICY_NOT_APPROVED")));
        assertEquals(JudgmentStatus.SATISFIED,plan.eligibility().summary()); assertFalse(plan.eligibility().reviewRequired());
    }
    /** 기준 0건: 분류 없이 만든 계획은 항목 없는 BLOCKED이고, 충족 판정의 서버 근거 중 이 입력이 허용한 회사 근거만 봉인한다. */
    @Test void planWithoutModelIsBlockedEmptyAndSealsOnlyAllowedServerEvidence() {
        var input=noCriteriaSeed();
        var allowed=input.allowedEvidence().stream().filter(e->e.ref().domain()==EvidenceDomain.COMPANY).map(e->e.ref().evidenceId()).toList();
        UUID foreign=UUID.randomUUID();
        var plan=factory.createWithoutModel(input,manifest,JudgmentStatus.SATISFIED,judgments(),
            Map.of(RULE_A,List.of(allowed.getFirst(),foreign),RULE_B,List.of(allowed.getFirst())));
        validator.validate(plan,input,manifest);
        assertEquals(ScoringPlan.PlanStatus.BLOCKED,plan.status()); assertTrue(plan.builtWithoutModel()); assertNotNull(plan.planHash());
        assertTrue(plan.officialItems().isEmpty()); assertTrue(plan.bonusItems().isEmpty()); assertTrue(plan.deferredItems().isEmpty());
        assertFalse(plan.hasScorableItems()); assertFalse(plan.eligibility().reviewRequired());
        // 허용 밖 근거는 버리고, 충족이 아닌 판정(RULE_B는 해당 없음)의 근거는 받지 않는다
        assertEquals(Map.of(RULE_A,List.of(allowed.getFirst())),plan.eligibility().evidence());
        // 기준이 있는 입력에는 쓸 수 없다
        assertEquals(AssessmentFailure.Kind.VALIDATION,assertThrows(AssessmentFailure.class,
            ()->factory.createWithoutModel(seed(),manifest,JudgmentStatus.SATISFIED,judgments(),Map.of())).kind());
    }
    /** A안(11-10): 충족 판정의 회사 근거(056)를 계획에 봉인하고 해시가 함께 덮는다. 충족이 아닌 판정·허용 밖 근거는 받지 않는다. */
    @Test void satisfiedJudgmentEvidenceIsSealedIntoThePlan() {
        var plan=factory.create(input,verdict(judgments()),manifest,JudgmentStatus.SATISFIED,judgments());
        validator.validate(plan,input,manifest);
        var company=input.allowedEvidence().stream().filter(e->e.ref().domain()==EvidenceDomain.COMPANY).map(e->e.ref().evidenceId()).toList();
        assertFalse(plan.eligibility().evidence().isEmpty());
        plan.eligibility().evidence().forEach((rule,ids)->{
            assertEquals(JudgmentStatus.SATISFIED,plan.eligibility().judgments().get(rule)); assertTrue(company.containsAll(ids)); });
        assertTrue(plan.canonicalTextForHash().contains("\"evidence\""));
        var e=plan.eligibility(); UUID rule=e.evidence().keySet().iterator().next();
        // 근거를 바꾸면 해시가 달라진다
        var foreign=new ScoringPlan.Eligibility(e.summary(),e.judgments(),e.reviewRequired(),Map.of(rule,List.of(UUID.randomUUID())));
        var changed=new ScoringPlan(plan.planId(),plan.planVersion(),null,plan.analysisId(),plan.inputHash(),plan.classificationRequestId(),plan.fixedVersions(),plan.manifestChecksum(),plan.rubricVersion(),
            foreign,plan.officialItems(),plan.bonusItems(),plan.deferredItems(),plan.status()).sealed();
        assertNotEquals(plan.planHash(),changed.planHash());
        assertTrue(assertThrows(AssessmentFailure.class,()->validator.validate(changed,input,manifest)).getMessage().contains("Plan eligibility evidence outside the fixed company evidence"));
        // 충족이 아닌 판정에는 붙지 않는다
        var notSatisfied=new HashMap<>(e.judgments()); notSatisfied.put(rule,JudgmentStatus.COMPANY_INFO_REQUIRED);
        assertThrows(IllegalArgumentException.class,()->new ScoringPlan.Eligibility(e.summary(),notSatisfied,e.reviewRequired(),e.evidence()));
    }
    /** 근거 칸 이전 형식의 계획은 직렬화 모양과 해시가 그대로다(빈 근거는 쓰지 않는다). */
    @Test void planWithoutEligibilityEvidenceKeepsItsCanonicalShape() {
        var plan=factory.create(input,verdict(judgments()),manifest,JudgmentStatus.SATISFIED,judgments());
        var e=plan.eligibility();
        var legacy=new ScoringPlan(plan.planId(),plan.planVersion(),null,plan.analysisId(),plan.inputHash(),plan.classificationRequestId(),plan.fixedVersions(),plan.manifestChecksum(),plan.rubricVersion(),
            new ScoringPlan.Eligibility(e.summary(),e.judgments(),e.reviewRequired()),plan.officialItems(),plan.bonusItems(),plan.deferredItems(),plan.status());
        assertFalse(legacy.canonicalTextForHash().contains("\"evidence\""));
        validator.validate(legacy.sealed(),input,manifest);
    }
    @Test void gateMismatchBecomesReviewDeferralAndServerJudgmentIsKept() {
        Map<UUID,JudgmentStatus> server=new LinkedHashMap<>(); server.put(RULE_A,JudgmentStatus.COMPANY_INFO_REQUIRED); server.put(RULE_B,null);
        var plan=factory.create(input,verdict(server),manifest,JudgmentStatus.COMPANY_INFO_REQUIRED,server);
        assertTrue(plan.eligibility().reviewRequired()); assertEquals(JudgmentStatus.COMPANY_INFO_REQUIRED,plan.eligibility().judgments().get(RULE_A));
        assertTrue(plan.deferredItems().stream().anyMatch(d->d.kind()==ScoringPlan.DeferredKind.GATE_REVIEW && d.itemRef().equals("gate:"+RULE_A)));
    }
    /** FE 11-11 확인: 상위 항목(하위 배점의 합)은 채점하지 않아 공식 점수가 잎 배점 합계(100)를 넘지 않는다. */
    @Test void parentCriterionIsNeitherScoredNorRequiredToBeDeferred() {
        UUID parent=UUID.randomUUID();
        List<ClassificationInput.OfficialCriterion> official=new ArrayList<>();
        official.add(new ClassificationInput.OfficialCriterion(parent,null,"기술능력평가",new BigDecimal("20"),"점","QUALITATIVE",List.of()));
        for(var c:input.officialCriteria()) official.add(c.criterionId().equals(CRIT_Q)
            ? new ClassificationInput.OfficialCriterion(c.criterionId(),parent,c.title(),c.maxScore(),c.unit(),c.method(),c.noticeEvidence()) : c);
        var nested=new ClassificationInput(input.classificationRequestId(),input.analysisId(),input.inputHash(),input.companyId(),input.dataBasis(),
            input.applicationContext(),input.fixedVersions(),input.criteriaCatalogVersion(),input.classificationPolicyVersion(),input.promptVersion(),
            input.criteriaCatalog(),input.eligibilityRules(),official,input.tasks(),input.company(),input.allowedEvidence(),input.evidenceSelection(),input.inputCoverage());
        var response=new ClassificationResponseParser().parse(classificationAnswer(new JsonMapper().valueToTree(nested),judgments()));
        var verdict=new ClassificationResponseValidator().validate(nested,response,judgments());
        var plan=factory.create(nested,verdict,manifest,JudgmentStatus.SATISFIED,judgments());
        validator.validate(plan,nested,manifest);
        assertEquals(List.of(CRIT_Q),plan.officialItems().stream().map(ScoringPlan.OfficialItem::criterionId).toList());
        assertTrue(plan.deferredItems().stream().noneMatch(d->d.itemRef().equals(parent.toString())));
        assertEquals("scoring-plan-v3",plan.planVersion());
    }
    @Test void planWithoutScorableItemIsBlocked() {
        var v=verdict(judgments());
        var notEvaluable=new ClassificationResponse.OfficialMapping(CRIT_Q,List.of(CODE_FIT),false,"no data",List.of());
        var officials=new LinkedHashMap<>(v.officials()); officials.put(CRIT_Q,notEvaluable);
        var changed=new ClassificationResponseValidator.Verdict(v.status(),v.response(),v.gates(),officials,v.bonus(),v.gateMismatches(),v.findings());
        var plan=factory.create(input,changed,manifest,JudgmentStatus.SATISFIED,judgments());
        assertEquals(ScoringPlan.PlanStatus.BLOCKED,plan.status()); validator.validate(plan,input,manifest);
        assertEquals(AssessmentFailure.Kind.PLAN_NOT_READY,assertThrows(AssessmentFailure.class,()->validator.requireReadyForScoring(plan)).kind());
    }
    @Test void validatorRejectsChangedMaxScoreForeignManifestAndTamperedHash() {
        var plan=factory.create(input,verdict(judgments()),manifest,JudgmentStatus.SATISFIED,judgments());
        var item=plan.officialItems().getFirst();
        var changed=new ScoringPlan(plan.planId(),plan.planVersion(),null,plan.analysisId(),plan.inputHash(),plan.classificationRequestId(),plan.fixedVersions(),plan.manifestChecksum(),plan.rubricVersion(),
            plan.eligibility(),List.of(new ScoringPlan.OfficialItem(item.criterionId(),new BigDecimal("30"),item.method(),item.rubricId(),item.allowedEvidence(),true)),List.of(),plan.deferredItems(),plan.status()).sealed();
        assertThrows(AssessmentFailure.class,()->validator.validate(changed,input,manifest));
        assertThrows(AssessmentFailure.class,()->validator.validate(plan,input,manifest("other-model")));
        var unsealed=new ScoringPlan(plan.planId(),plan.planVersion(),null,plan.analysisId(),plan.inputHash(),plan.classificationRequestId(),plan.fixedVersions(),plan.manifestChecksum(),plan.rubricVersion(),
            plan.eligibility(),plan.officialItems(),plan.bonusItems(),plan.deferredItems(),plan.status());
        assertThrows(AssessmentFailure.class,()->validator.validate(unsealed,input,manifest));
    }
    @Test void sealedReusablePlanCannotRelabelNoticeEvidenceAsCompanyEvidence() {
        var plan=factory.create(input,verdict(judgments()),manifest,JudgmentStatus.SATISFIED,judgments());
        var item=plan.officialItems().getFirst();
        var notice=input.allowedEvidence().stream().filter(e->e.ref().domain()==EvidenceDomain.NOTICE).findFirst().orElseThrow().ref();
        var changed=new ScoringPlan(plan.planId(),plan.planVersion(),null,plan.analysisId(),plan.inputHash(),plan.classificationRequestId(),plan.fixedVersions(),plan.manifestChecksum(),plan.rubricVersion(),
            plan.eligibility(),List.of(new ScoringPlan.OfficialItem(item.criterionId(),item.maxScore(),item.method(),item.rubricId(),List.of(notice),true)),
            plan.bonusItems(),plan.deferredItems(),plan.status()).sealed();
        assertThrows(AssessmentFailure.class,()->validator.validate(changed,input,manifest));
    }
    @Test void sameBe2InputHashCannotReusePlanAfterRenormalization() {
        var plan=factory.create(input,verdict(judgments()),manifest,JudgmentStatus.SATISFIED,judgments());
        var v=input.fixedVersions();
        var changedVersions=new ClassificationInput.FixedVersions(v.profileRevisionId(),v.profileVersion(),v.profileHash(),
            v.noticeVersionId(),v.noticeVersionNo(),v.adoptionGeneration(),v.noticeInputHash(),"notice-structure/v2","new-canonical-fingerprint");
        var changed=new ClassificationInput(input.classificationRequestId(),input.analysisId(),input.inputHash(),input.companyId(),input.dataBasis(),
            input.applicationContext(),changedVersions,input.criteriaCatalogVersion(),input.classificationPolicyVersion(),input.promptVersion(),
            input.criteriaCatalog(),input.eligibilityRules(),input.officialCriteria(),input.tasks(),input.company(),input.allowedEvidence(),input.evidenceSelection(),input.inputCoverage());
        assertThrows(AssessmentFailure.class,()->validator.validate(plan,changed,manifest));
        var newPlan=factory.create(changed,verdict(judgments()),manifest,JudgmentStatus.SATISFIED,judgments());
        assertEquals(changedVersions,newPlan.fixedVersions());
        assertNotEquals(plan.planHash(),newPlan.planHash());
    }
    @Test void missingBe2FingerprintsAreRejectedAndOpaqueValuesArePreserved() {
        var v=input.fixedVersions();
        assertEquals("be2-input-fingerprint",v.noticeInputHash());
        assertEquals("be2-canonical-fingerprint",v.canonicalHash());
        for(String missing:java.util.Arrays.asList(null,""," ")) {
            assertThrows(IllegalArgumentException.class,()->new ClassificationInput.FixedVersions(v.profileRevisionId(),v.profileVersion(),v.profileHash(),
                v.noticeVersionId(),v.noticeVersionNo(),v.adoptionGeneration(),missing,v.structureVersion(),v.canonicalHash()));
            assertThrows(IllegalArgumentException.class,()->new ClassificationInput.FixedVersions(v.profileRevisionId(),v.profileVersion(),v.profileHash(),
                v.noticeVersionId(),v.noticeVersionNo(),v.adoptionGeneration(),v.noticeInputHash(),missing,v.canonicalHash()));
            assertThrows(IllegalArgumentException.class,()->new ClassificationInput.FixedVersions(v.profileRevisionId(),v.profileVersion(),v.profileHash(),
                v.noticeVersionId(),v.noticeVersionNo(),v.adoptionGeneration(),v.noticeInputHash(),v.structureVersion(),missing));
        }
    }
}

package a509.sai42.analysis;

import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import a509.sai42.analysis.api.*;
import a509.sai42.analysis.model.AnalysisReadModel;
import a509.sai42.analysis.repository.AnalysisQueryRepository;
import a509.sai42.analysis.service.*;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.company.api.*;

class AnalysisQueryServiceTest {
    MembershipQueryService memberships=mock(MembershipQueryService.class);
    AnalysisQueryRepository repository=mock(AnalysisQueryRepository.class);
    AnalysisNoticeSource source=mock(AnalysisNoticeSource.class);
    AnalysisEvidenceAccess evidence=mock(AnalysisEvidenceAccess.class);
    @SuppressWarnings("unchecked") ObjectProvider<AnalysisNoticeSource> sources=mock(ObjectProvider.class);
    @SuppressWarnings("unchecked") ObjectProvider<AnalysisEvidenceAccess> evidences=mock(ObjectProvider.class);
    UUID user=UUID.randomUUID(),company=UUID.randomUUID(),notice=UUID.randomUUID(),analysis=UUID.randomUUID();
    JsonMapper json=new JsonMapper(); AnalysisResponseAssembler assembler=new AnalysisResponseAssembler(json);
    AnalysisQueryService service=new AnalysisQueryService(memberships,repository,assembler,sources,evidences);
    @BeforeEach void setup() {
        when(sources.getIfAvailable()).thenReturn(source);when(evidences.getIfAvailable()).thenReturn(evidence);
        when(memberships.requirePublicViewer(user,company)).thenReturn(new PublicViewerAccess(user,company,CompanyRole.MEMBER,DataBasis.COMPANY_SHARED));
        when(source.findNotices(Set.of(notice))).thenReturn(Map.of(notice,new AnalysisNoticeSource.Notice(notice,"ACTIVE")));
    }
    AnalysisReadModel row(String validity,String raw) {
        return new AnalysisReadModel(notice,analysis,UUID.randomUUID(),UUID.randomUUID(),"SUCCEEDED",validity,"PRIORITY_REVIEW",
            "SATISFIED","HIGH",raw,7L,3L,Instant.now(),"NOTICE_CANCELLED",Instant.now(),1,1);
    }
    /**
     * 8.2(FE 11-10 결정): 게시 결과가 없는 예외 상황은 별도 필드 없이 작업 상태와 다시 시도 가능 여부로 알린다.
     * 보류·실패로 끝난 항목은 jobStatus FAILED, 연결 회원은 다시 요청할 수 있고, 취소된 공고는 요청할 수 없다.
     */
    @Test void failedOrHeldAnalysisIsReportedByJobStatusAndRequestability() {
        var failed=new AnalysisReadModel(notice,null,null,null,"FAILED","NO_RESULT",null,null,null,null,null,null,null,null,null,null,null);
        when(repository.find(company,DataBasis.COMPANY_SHARED,List.of(notice))).thenReturn(Map.of(notice,failed));
        var result=service.detail(user,company,notice);
        assertEquals("FAILED",result.jobStatus());assertEquals("NO_RESULT",result.currentValidity());
        assertTrue(result.analysisRequestable());assertNull(result.analysisId());assertNull(result.eligibilityConditions());
        when(source.findNotices(Set.of(notice))).thenReturn(Map.of(notice,new AnalysisNoticeSource.Notice(notice,"CANCELLED")));
        assertFalse(service.detail(user,company,notice).analysisRequestable());
        verify(source,never()).detail(any(),any());
    }
    /** 8.2: 정정 신호 칸은 다른 null 칸과 달리 항상 내보낸다(FE 11-08 "없으면 null"). */
    @Test void detailAlwaysSerializesThePendingNoticeCorrectionField() {
        var base=new a509.sai42.analysis.api.AnalysisDetailResult(notice,UUID.randomUUID(),"SUCCEEDED","CURRENT",null,null,
            a509.sai42.common.domain.DataBasis.COMPANY_SHARED,null,List.of(),List.of(),List.of(),List.of(),List.of(),List.of(),List.of(),
            UUID.randomUUID(),1L,1L,null,null);
        var empty=json.readTree(json.writeValueAsString(base));
        assertTrue(empty.has("pendingNoticeCorrection") && empty.get("pendingNoticeCorrection").isNull());
        assertFalse(empty.has("invalidation"));
        var signal=new a509.sai42.analysis.api.PendingNoticeCorrection("002",java.time.Instant.parse("2026-11-08T12:00:00Z"),List.of("title"));
        var withSignal=json.readTree(json.writeValueAsString(base.withPendingNoticeCorrection(signal)));
        assertEquals("002",withSignal.path("pendingNoticeCorrection").path("order").asString());
        assertEquals("title",withSignal.path("pendingNoticeCorrection").path("changedFields").get(0).asString());
    }
    @Test void invalidationBypassesEverySensitiveReadAndMetadataLookup() {
        when(repository.find(company,DataBasis.COMPANY_SHARED,List.of(notice))).thenReturn(Map.of(notice,row("INVALIDATED","not-json")));
        var result=service.detail(user,company,notice);
        assertEquals("INVALIDATED",result.currentValidity());assertNull(result.recommendation());
        assertEquals("NOTICE_CANCELLED",result.invalidation().reason());
        assertTrue(result.companyStrengths().isEmpty());
        verify(source,never()).detail(any(),any());verify(repository,never()).evidence(any());
        verify(repository,never()).conditions(any());verifyNoInteractions(evidence);
    }
    @Test void candidateCannotRequestAnalysisAndQueriesOnlyPublicBasis() {
        when(memberships.requirePublicViewer(user,company)).thenReturn(new PublicViewerAccess(user,company,CompanyRole.ADMIN_CANDIDATE,DataBasis.PUBLIC_ONLY));
        var row=new AnalysisReadModel(notice,null,null,null,"PROCESSING","NO_RESULT",null,null,null,null,null,null,null,null,null,null,null);
        when(repository.find(company,DataBasis.PUBLIC_ONLY,List.of(notice))).thenReturn(Map.of(notice,row));
        var result=service.detail(user,company,notice);
        assertFalse(result.analysisRequestable());assertEquals("PROCESSING",result.jobStatus());
        verify(repository,never()).find(company,DataBasis.COMPANY_SHARED,List.of(notice));
    }
    @Test void inaccessibleEvidenceAndUncataloguedGenericTextAreNotExposed() {
        UUID id=UUID.randomUUID();
        String raw="{\"reasons\":[{\"code\":\"FACT\",\"text\":\"private fact\",\"ref\":{\"type\":\"ELIGIBILITY_RESULT\",\"id\":\""+id+"\"}},{\"code\":\"GENERIC\",\"text\":\"unapproved free text\",\"ref\":null}]}";
        assertTrue(assembler.phrases(raw,"reasons",Set.of()).isEmpty());
        assertEquals(1,assembler.phrases(raw,"reasons",Set.of(id)).size());
        assertEquals("private fact",assembler.phrases(raw,"reasons",Set.of(id)).getFirst().get("text"));
    }
    @Test void approvedGenericReasonsRequireExactTemplateAndStayOutOfSummaryAndActionFields() {
        String text="현재 정보만으로는 결과를 확인하기 어렵습니다.";
        String raw="{\"reasons\":[{\"code\":\"ANALYSIS_INPUT_REVIEW_REQUIRED\",\"text\":\""+text+"\",\"ref\":null}]}";
        var items=assembler.phrases(raw,"reasons",Set.of(),true);
        assertEquals(1,items.size()); assertTrue(items.getFirst().containsKey("ref")); assertNull(items.getFirst().get("ref"));
        assertTrue(assembler.phrases(raw,"reasons",Set.of()).isEmpty());
        assertTrue(assembler.phrases(raw.replace(text,"기업 비공개 사실"),"reasons",Set.of(),true).isEmpty());
        assertTrue(assembler.phrases(raw.replace("\"ref\":null", "\"extra\":true"),"reasons",Set.of(),true).isEmpty());
        assertTrue(assembler.phrases(raw.replace("reasons","required_actions"),"required_actions",Set.of(),true).isEmpty());
    }
    @Test void coverageUsesFourDecimalHalfUpAndZeroDenominatorStaysNull() {
        var base=row("CURRENT","{}");
        var metadata=new AnalysisNoticeSource.DetailMetadata(Map.of(),List.of(),null);
        var a=new AnalysisReadModel(base.noticeId(),base.analysisId(),base.noticeVersionId(),base.profileRevisionId(),
            base.jobStatus(),base.validity(),base.group(),base.eligibility(),base.taskFit(),base.summaryJson(),
            base.profileVersion(),base.analysisVersion(),base.analyzedAt(),null,null,2,3);
        var result=assembler.assemble(a,DataBasis.COMPANY_SHARED,metadata,List.of(),List.of(),List.of(),Set.of());
        assertEquals(new java.math.BigDecimal("0.6667"),((Map<?,?>)result.recommendation().get("taskFitCoverage")).get("ratio"));
        var empty=new AnalysisReadModel(base.noticeId(),base.analysisId(),base.noticeVersionId(),base.profileRevisionId(),
            base.jobStatus(),base.validity(),base.group(),base.eligibility(),"UNDETERMINED",base.summaryJson(),
            base.profileVersion(),base.analysisVersion(),base.analyzedAt(),null,null,0,0);
        var zero=assembler.assemble(empty,DataBasis.COMPANY_SHARED,metadata,List.of(),List.of(),List.of(),Set.of());
        assertNull(((Map<?,?>)zero.recommendation().get("taskFitCoverage")).get("ratio"));
    }
    /** m = 근거 있는 과업(DIRECT·PARTIAL·INDIRECT), 비교 불가 과업 수 따로. */
    @Test void coverageCountsEvidencedAndNonComparableTasks() {
        var base=row("CURRENT","{}");
        var metadata=new AnalysisNoticeSource.DetailMetadata(Map.of(),List.of(),null);
        var a=new AnalysisReadModel(base.noticeId(),base.analysisId(),base.noticeVersionId(),base.profileRevisionId(),
            base.jobStatus(),base.validity(),base.group(),base.eligibility(),base.taskFit(),base.summaryJson(),
            base.profileVersion(),base.analysisVersion(),base.analyzedAt(),null,null,4,5);
        var tasks=List.of(task("DIRECT",true),task("PARTIAL",true),task("INDIRECT",true),task("NO_EVIDENCE",true),task(null,false));
        var coverage=(Map<?,?>)assembler.assemble(a,DataBasis.COMPANY_SHARED,metadata,List.of(),tasks,List.of(),Set.of())
            .recommendation().get("taskFitCoverage");
        assertEquals(3L,((Number)coverage.get("evidencedTaskCount")).longValue());
        assertEquals(1L,((Number)coverage.get("nonComparableTaskCount")).longValue());
        assertEquals(4,coverage.get("comparableTaskCount"));
        assertEquals(5,coverage.get("totalTaskCount"));
    }
    private static a509.sai42.analysis.repository.AnalysisQueryRepository.Task task(String relevance,boolean comparable) {
        return new a509.sai42.analysis.repository.AnalysisQueryRepository.Task(UUID.randomUUID(),UUID.randomUUID(),relevance,null,
            comparable,comparable?null:"NOT_RUN_PARTICIPATION_RESTRICTED");
    }
    @Test void nonApplicableStatusNullSurvivesNonNullDefaultSerialization() {
        var mapper=JsonMapper.builder().changeDefaultPropertyInclusion(value->value.withValueInclusion(
            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)).build();
        var item=new AnalysisDetailResult.EligibilityCondition(UUID.randomUUID(),"CATEGORY","rule",null,null,true,null,null,null,"not applicable",null,List.of(),null);
        var tree=mapper.readTree(mapper.writeValueAsString(item));
        assertTrue(tree.has("status"));assertTrue(tree.get("status").isNull());
    }
    @Test void publicSubmissionItemsPreserveRequirednessAndLegacyFlag() {
        var item=Map.<String,Object>of("required",false,"requiredness","OPTIONAL","requiredCondition","해당 시 제출");
        var metadata=new AnalysisNoticeSource.DetailMetadata(Map.of(),List.of(item),null);
        var response=assembler.assemble(row("CURRENT","{}"),DataBasis.COMPANY_SHARED,metadata,List.of(),List.of(),List.of(),Set.of());
        assertEquals(List.of(item),response.submissionItems());
    }
    @Test void batchPreservesInputOrderAndPerformsOneReadAndOneEvidenceCall() {
        var a=row("CURRENT","{\"reasons\":[]}");
        when(repository.find(eq(company),eq(DataBasis.COMPANY_SHARED),anyCollection())).thenReturn(Map.of(notice,a));
        when(repository.evidenceFor(List.of(analysis))).thenReturn(Map.of());
        when(evidence.readableResults(eq(user),eq(company),eq(DataBasis.COMPANY_SHARED),anyList())).thenThrow(new IllegalStateException("BE1 unavailable"));
        var result=service.summaries(user,company,List.of(notice,notice));
        assertEquals(2,result.size());assertNull(result.getFirst().representativeReason());
        assertEquals("SATISFIED",result.getFirst().eligibilityStatus());
        verify(repository,times(1)).find(eq(company),eq(DataBasis.COMPANY_SHARED),anyCollection());
        verify(evidence,times(1)).readableResults(eq(user),eq(company),eq(DataBasis.COMPANY_SHARED),anyList());
        verify(source,never()).detail(any(),any());
    }
    @Test void absentOwnerAdapterFailsClosedWithoutReadingStoredContent() {
        when(sources.getIfAvailable()).thenReturn(null);
        assertThrows(a509.sai42.common.exception.BusinessException.class,()->service.detail(user,company,notice));
        verifyNoInteractions(repository);
    }
    @Test void candidateActionChangesButStoredJudgmentDoesNot() {
        UUID rule=UUID.randomUUID(),result=UUID.randomUUID();
        var metadata=new AnalysisNoticeSource.DetailMetadata(Map.of(rule,new AnalysisNoticeSource.Condition("CATEGORY","requirement",null,
            "BID_PARTICIPATION_REGISTRATION",Map.of("type","ADD_INFORMATION"))),List.of(),null);
        var condition=new AnalysisQueryRepository.Condition(result,rule,false,"COMPANY_INFO_REQUIRED","private reason",null,"\"private value\"",null);
        var response=assembler.assemble(row("CURRENT","{}"),DataBasis.PUBLIC_ONLY,metadata,List.of(condition),List.of(),List.of(),Set.of());
        var item=response.eligibilityConditions().getFirst();
        assertEquals("COMPANY_INFO_REQUIRED",item.status());assertNull(item.companyValue());assertNull(item.reason());
        assertEquals(Map.of("type","VERIFY_AFFILIATION"),item.suggestedAction());
    }
    /** 11-15: 충족인 묶음 아래의 회사 정보 필요 줄은 상태는 그대로 두고 입력 안내만 하지 않는다(필요 정보 API와 같은 기준). */
    @Test void companyInfoUnderASettledGroupKeepsItsStatusWithoutAnInputAction() {
        UUID open=UUID.randomUUID(),settled=UUID.randomUUID(),parent=UUID.randomUUID();
        Map<UUID,AnalysisNoticeSource.Condition> conditions=new LinkedHashMap<>();
        for(UUID rule:List.of(open,settled))
            conditions.put(rule,new AnalysisNoticeSource.Condition("CERTIFICATION","requirement",null,"BID_PARTICIPATION_REGISTRATION",Map.of("type","ADD_INFORMATION")));
        var metadata=new AnalysisNoticeSource.DetailMetadata(conditions,List.of(),null);
        var stored=List.of(
            new AnalysisQueryRepository.Condition(UUID.randomUUID(),open,false,"COMPANY_INFO_REQUIRED",null,null,null,null,"CONDITION",null,null,null,false),
            new AnalysisQueryRepository.Condition(UUID.randomUUID(),settled,false,"COMPANY_INFO_REQUIRED",null,null,null,null,"CONDITION",parent,null,null,true));
        var items=assembler.assemble(row("CURRENT","{}"),DataBasis.COMPANY_SHARED,metadata,stored,List.of(),List.of(),Set.of()).eligibilityConditions();
        assertNotNull(items.get(0).suggestedAction());
        assertEquals("COMPANY_INFO_REQUIRED",items.get(1).status());assertNull(items.get(1).suggestedAction());
    }
    @Test void eligibilityConditionsFollowNoticeConditionOrder() {
        // BE2 detail()이 현재 채택 R 행을 먼저 준 순서를 응답이 따른다(BE3 판정 저장 순서와 달라도)
        UUID first=UUID.randomUUID(),second=UUID.randomUUID(),third=UUID.randomUUID();
        Map<UUID,AnalysisNoticeSource.Condition> metadata=new LinkedHashMap<>();
        for(UUID rule:List.of(first,second,third)) metadata.put(rule,new AnalysisNoticeSource.Condition("CATEGORY",rule.toString(),null,null,null));
        List<AnalysisQueryRepository.Condition> stored=new ArrayList<>();
        for(UUID rule:List.of(third,first,second)) stored.add(new AnalysisQueryRepository.Condition(UUID.randomUUID(),rule,false,"SATISFIED",null,null,null,null));
        var result=assembler.assemble(row("CURRENT","{}"),DataBasis.PUBLIC_ONLY,
            new AnalysisNoticeSource.DetailMetadata(metadata,List.of(),null),stored,List.of(),List.of(),Set.of());
        assertEquals(List.of(first,second,third),result.eligibilityConditions().stream().map(AnalysisDetailResult.EligibilityCondition::conditionId).toList());
    }
    /**
     * 11-14(BE2 공유): 묶음(LOGICAL) 판정 줄은 조건 줄로 내보내지 않고 eligibilityGroups로 준다. 잎 조건은 parentRuleId로 묶음에 붙고,
     * 묶음 안 묶음·맨 위(parentRuleId null)·NOT·UNKNOWN 연산자를 그대로 둔다(UNKNOWN을 AND로 바꾸지 않음).
     */
    @Test void logicalNodesBecomeGroupsAndLeavesPointToTheirGroup() {
        UUID top=UUID.randomUUID(),nested=UUID.randomUUID(),excluded=UUID.randomUUID(),a=UUID.randomUUID(),b=UUID.randomUUID(),c=UUID.randomUUID(),d=UUID.randomUUID();
        Map<UUID,AnalysisNoticeSource.Condition> metadata=new LinkedHashMap<>();
        for(UUID rule:List.of(top,a,nested,b,c,excluded,d)) metadata.put(rule,new AnalysisNoticeSource.Condition("CATEGORY",rule.toString(),null,null,null));
        List<AnalysisQueryRepository.Condition> stored=List.of(
            new AnalysisQueryRepository.Condition(UUID.randomUUID(),top,false,"COMPANY_INFO_REQUIRED",null,null,null,null,"LOGICAL",null,"AND"),
            new AnalysisQueryRepository.Condition(UUID.randomUUID(),a,false,"SATISFIED",null,null,null,null,"CONDITION",top,null),
            new AnalysisQueryRepository.Condition(UUID.randomUUID(),nested,false,"SATISFIED",null,null,null,null,"LOGICAL",top,"UNKNOWN"),
            new AnalysisQueryRepository.Condition(UUID.randomUUID(),b,false,"SATISFIED",null,null,null,null,"CONDITION",nested,null),
            new AnalysisQueryRepository.Condition(UUID.randomUUID(),c,false,"COMPANY_INFO_REQUIRED",null,null,null,null,"CONDITION",nested,null),
            new AnalysisQueryRepository.Condition(UUID.randomUUID(),excluded,true,null,null,null,null,null,"LOGICAL",null,"NOT"),
            new AnalysisQueryRepository.Condition(UUID.randomUUID(),d,false,"SATISFIED",null,null,null,null,"CONDITION",null,null));
        var result=assembler.assemble(row("CURRENT","{}"),DataBasis.PUBLIC_ONLY,
            new AnalysisNoticeSource.DetailMetadata(metadata,List.of(),null),stored,List.of(),List.of(),Set.of());
        assertEquals(List.of(a,b,c,d),result.eligibilityConditions().stream().map(AnalysisDetailResult.EligibilityCondition::conditionId).toList());
        assertEquals(Arrays.asList(top,nested,nested,null),result.eligibilityConditions().stream().map(AnalysisDetailResult.EligibilityCondition::parentRuleId).toList());
        assertEquals(List.of(
            new AnalysisDetailResult.EligibilityGroup(top,null,"AND",false,"COMPANY_INFO_REQUIRED"),
            new AnalysisDetailResult.EligibilityGroup(nested,top,"UNKNOWN",false,"SATISFIED"),
            new AnalysisDetailResult.EligibilityGroup(excluded,null,"NOT",true,null)),result.eligibilityGroups());
        // 정정 공고 신호를 붙여도 묶음 목록은 그대로다
        assertEquals(result.eligibilityGroups(),result.withPendingNoticeCorrection(null).eligibilityGroups());
    }
    /** 11-15: 비교 정보가 없어 해당 없음으로 저장한 잎은 원문 확인 줄 + referenceOnly로 보이고, 진짜 해당 없음은 그대로다. */
    @Test void comparisonMissingLeavesAppearAsReferenceOnlySourceReview() {
        UUID top=UUID.randomUUID(),judged=UUID.randomUUID(),reference=UUID.randomUUID(),notApplicable=UUID.randomUUID();
        Map<UUID,AnalysisNoticeSource.Condition> metadata=new LinkedHashMap<>();
        for(UUID rule:List.of(top,judged,reference,notApplicable)) metadata.put(rule,new AnalysisNoticeSource.Condition("CATEGORY",rule.toString(),"원문",null,null));
        UUID referenceResult=UUID.randomUUID();
        List<AnalysisQueryRepository.Condition> stored=List.of(
            new AnalysisQueryRepository.Condition(UUID.randomUUID(),top,false,"SATISFIED",null,null,null,null,"LOGICAL",null,"AND",null),
            new AnalysisQueryRepository.Condition(UUID.randomUUID(),judged,false,"SATISFIED",null,null,null,null,"CONDITION",top,null,null),
            new AnalysisQueryRepository.Condition(referenceResult,reference,true,null,"NOT_APPLICABLE",null,null,null,"CONDITION",top,null,"COMPARISON_MISSING"),
            new AnalysisQueryRepository.Condition(UUID.randomUUID(),notApplicable,true,null,"NOT_APPLICABLE",null,null,null,"CONDITION",top,null,null));
        var result=assembler.assemble(row("CURRENT","{}"),DataBasis.COMPANY_SHARED,
            new AnalysisNoticeSource.DetailMetadata(metadata,List.of(),null),stored,List.of(),List.of(),Set.of(referenceResult));
        var items=result.eligibilityConditions();
        assertEquals(List.of(false,true,false),items.stream().map(AnalysisDetailResult.EligibilityCondition::referenceOnly).toList());
        var ref=items.get(1);
        assertEquals("SOURCE_REVIEW_REQUIRED",ref.status()); assertFalse(ref.notApplicable());
        assertEquals("COMPARISON_MISSING",ref.reason()); assertNull(ref.requiredValue()); assertNull(ref.suggestedAction());
        var na=items.get(2);
        assertTrue(na.notApplicable()); assertNull(na.status());
    }
    @Test void companyInformationActionsUseOnlyKnownBe1InputAndDocumentTypes() {
        var categories=List.of("PROJECT_EXPERIENCE","ANNUAL_REVENUE","CERTIFICATION",
            "PARTICIPATION_ELIGIBILITY","PROJECT_EXPERIENCE","PROJECT_EXPERIENCE");
        Map<UUID,AnalysisNoticeSource.Condition> metadata=new LinkedHashMap<>();
        List<AnalysisQueryRepository.Condition> conditions=new ArrayList<>();
        for(int i=0;i<categories.size();i++) {
            UUID rule=UUID.randomUUID();
            metadata.put(rule,new AnalysisNoticeSource.Condition(categories.get(i),"requirement",null,null,null));
            conditions.add(new AnalysisQueryRepository.Condition(UUID.randomUUID(),rule,i==5,
                i==4?"SATISFIED":"COMPANY_INFO_REQUIRED",null,null,null,null));
        }
        var result=assembler.assemble(row("CURRENT","{}"),DataBasis.COMPANY_SHARED,
            new AnalysisNoticeSource.DetailMetadata(metadata,List.of(),null),conditions,List.of(),List.of(),Set.of());
        var actions=result.eligibilityConditions().stream().map(AnalysisDetailResult.EligibilityCondition::suggestedAction).toList();
        assertEquals(Map.of("type","ADD_INFORMATION","requestedField","project","documentType","PROJECT_EVIDENCE"),actions.get(0));
        // FINANCIAL 문서는 보관만 되어 값이 채워지지 않는다 → 매출은 문서 종류 없음(키는 있고 값은 null)
        var revenue=new HashMap<String,String>(); revenue.put("type","ADD_INFORMATION"); revenue.put("requestedField","annualRevenue"); revenue.put("documentType",null);
        assertEquals(revenue,actions.get(1));
        assertTrue(((Map<?,?>)actions.get(1)).containsKey("documentType"));
        assertEquals(Map.of("type","ADD_INFORMATION","requestedField","certifications","documentType","CERTIFICATE"),actions.get(2));
        assertNull(actions.get(3));
        assertNull(actions.get(4));
        assertNull(actions.get(5));
    }
    @Test void noticeCitationNeedsCurrentAvailabilityAttestationEvenWhenCompanyResultIsReadable() {
        UUID rule=UUID.randomUUID(),result=UUID.randomUUID();
        Object citation=Map.of("quote","notice text","page",2);
        var condition=new AnalysisQueryRepository.Condition(result,rule,false,"SATISFIED","reason",null,null,null);
        var unchecked=new AnalysisNoticeSource.DetailMetadata(Map.of(rule,new AnalysisNoticeSource.Condition(
            "CATEGORY","requirement",citation,"DATE",null)),List.of(),null);
        var hidden=assembler.assemble(row("CURRENT","{}"),DataBasis.COMPANY_SHARED,unchecked,List.of(condition),List.of(),List.of(),Set.of(result));
        assertNull(hidden.eligibilityConditions().getFirst().noticeEvidence());
        assertEquals("SATISFIED",hidden.eligibilityConditions().getFirst().status());
        var available=new AnalysisNoticeSource.DetailMetadata(Map.of(rule,new AnalysisNoticeSource.Condition(
            "CATEGORY","requirement",citation,"DATE",null,true)),List.of(),null);
        var visible=assembler.assemble(row("CURRENT","{}"),DataBasis.COMPANY_SHARED,available,List.of(condition),List.of(),List.of(),Set.of(result));
        assertEquals(citation,visible.eligibilityConditions().getFirst().noticeEvidence());
    }

    /** FE 11-10 요청 5번: 8.2에 8.1과 같은 점수와 추천 이유 한 문장을 준다. 채점하지 않은 분석과 근거를 읽을 수 없는 조회는 null. */
    @Test void scoreAndRecommendationReasonAppearOnlyForScoredReadableAnalyses() {
        var base=row("CURRENT","{}");
        var metadata=new AnalysisNoticeSource.DetailMetadata(Map.of(),List.of(),null);
        var scored=new AnalysisReadModel(base.noticeId(),base.analysisId(),base.noticeVersionId(),base.profileRevisionId(),
            base.jobStatus(),base.validity(),base.group(),base.eligibility(),base.taskFit(),base.summaryJson(),
            base.profileVersion(),base.analysisVersion(),base.analyzedAt(),null,null,1,1,
            new java.math.BigDecimal("62.5"),new java.math.BigDecimal("3.0"),"거의 같은 챗봇을 작년에 만들었습니다");
        UUID resultId=UUID.randomUUID();
        var evaluations=List.of(new a509.sai42.analysis.repository.AnalysisQueryRepository.Evaluation(resultId,UUID.randomUUID(),"READY","ok"));

        var readable=assembler.assemble(scored,DataBasis.COMPANY_SHARED,metadata,List.of(),List.of(),evaluations,Set.of(resultId));
        var score=(Map<?,?>)readable.recommendation().get("score");
        assertEquals(new java.math.BigDecimal("62.5"),score.get("official"));
        assertEquals(new java.math.BigDecimal("3.0"),score.get("bonus"));
        // 최종 총점은 소수 첫째 자리에서 반올림한 정수(11-16): 62.5 + 3.0 = 65.5 → 66
        assertEquals(new java.math.BigDecimal("66"),score.get("total"));
        assertEquals("거의 같은 챗봇을 작년에 만들었습니다",readable.recommendation().get("reason"));

        var hidden=assembler.assemble(scored,DataBasis.COMPANY_SHARED,metadata,List.of(),List.of(),evaluations,Set.of());
        assertNotNull(hidden.recommendation().get("score"));
        assertNull(hidden.recommendation().get("reason"));

        var notScored=assembler.assemble(base,DataBasis.COMPANY_SHARED,metadata,List.of(),List.of(),List.of(),Set.of());
        assertTrue(notScored.recommendation().containsKey("score"));
        assertNull(notScored.recommendation().get("score"));
        assertNull(notScored.recommendation().get("reason"));
    }
    /** 점수 옆 "평가 불가 N개 항목(M점) 제외". 배점은 고정 항목 배점, 하나라도 모르면 null. */
    @Test void scoreCarriesNotEvaluableItemCountAndPoints() {
        var base=row("CURRENT","{}");
        var metadata=new AnalysisNoticeSource.DetailMetadata(Map.of(),List.of(),null);
        var scored=new AnalysisReadModel(base.noticeId(),base.analysisId(),base.noticeVersionId(),base.profileRevisionId(),
            base.jobStatus(),base.validity(),base.group(),base.eligibility(),base.taskFit(),base.summaryJson(),
            base.profileVersion(),base.analysisVersion(),base.analyzedAt(),null,null,1,1,
            new java.math.BigDecimal("30"),java.math.BigDecimal.ZERO,null);
        UUID ready=UUID.randomUUID(),q1=UUID.randomUUID(),q2=UUID.randomUUID();
        var evaluations=List.of(new a509.sai42.analysis.repository.AnalysisQueryRepository.Evaluation(UUID.randomUUID(),ready,"READY","SCORED"),
            new a509.sai42.analysis.repository.AnalysisQueryRepository.Evaluation(UUID.randomUUID(),q1,"PREPARATION_REQUIRED","NOT_EVALUABLE"),
            new a509.sai42.analysis.repository.AnalysisQueryRepository.Evaluation(UUID.randomUUID(),q2,"PREPARATION_REQUIRED","NOT_EVALUABLE"));
        Map<UUID,AnalysisResponseAssembler.ItemLabels.Criterion> criteria=Map.of(
            ready,new AnalysisResponseAssembler.ItemLabels.Criterion("가격",new java.math.BigDecimal("30"),"점",null,true),
            q1,new AnalysisResponseAssembler.ItemLabels.Criterion("이해도",new java.math.BigDecimal("40"),"점",null,true),
            q2,new AnalysisResponseAssembler.ItemLabels.Criterion("수행계획",new java.math.BigDecimal("20"),"점",null,true));
        var labeled=assembler.assemble(scored,DataBasis.COMPANY_SHARED,metadata,List.of(),List.of(),evaluations,Set.of(),
            new AnalysisResponseAssembler.ItemLabels(Map.of(),criteria),Map.of());
        var score=(Map<?,?>)labeled.recommendation().get("score");
        assertEquals(2,score.get("notEvaluableItemCount"));
        assertEquals(new java.math.BigDecimal("60"),score.get("notEvaluablePoints"));
        var unlabeled=(Map<?,?>)assembler.assemble(scored,DataBasis.COMPANY_SHARED,metadata,List.of(),List.of(),evaluations,Set.of())
            .recommendation().get("score");
        assertEquals(2,unlabeled.get("notEvaluableItemCount"));
        assertTrue(unlabeled.containsKey("notEvaluablePoints"));
        assertNull(unlabeled.get("notEvaluablePoints"),"배점을 모르면 일부 합을 주지 않는다");
    }

    /** 11-17: 정성 추정·원문 구간 양수 점수는 "제출 전 추정" 문구를 붙인다. 항목은 사유 코드로, 점수는 사유 코드나 scoring-v6로 판단한다. */
    @Test void estimatedScoresCarryTheSubmissionEstimateNotice() {
        var base=row("CURRENT","{}");
        var metadata=new AnalysisNoticeSource.DetailMetadata(Map.of(),List.of(),null);
        UUID qualitative=UUID.randomUUID(),band=UUID.randomUUID(),quantitative=UUID.randomUUID();
        var evaluations=List.of(
            new a509.sai42.analysis.repository.AnalysisQueryRepository.Evaluation(UUID.randomUUID(),qualitative,"READY","SCORED_ESTIMATE"),
            new a509.sai42.analysis.repository.AnalysisQueryRepository.Evaluation(UUID.randomUUID(),band,"PREPARATION_REQUIRED",
                "SCORED_ESTIMATE_WITHOUT_COMPANY_EVIDENCE"),
            new a509.sai42.analysis.repository.AnalysisQueryRepository.Evaluation(UUID.randomUUID(),quantitative,"READY","SCORED"));
        var flagged=assembler.assemble(scored(base,null),DataBasis.COMPANY_SHARED,metadata,List.of(),List.of(),evaluations,Set.of());
        var score=(Map<?,?>)flagged.recommendation().get("score");
        assertEquals(true,score.get("estimated"));
        assertEquals("제출 전 추정(배점의 65~90%, 공식 심사점수 아님)",score.get("estimateNotice"));
        Map<Object,Map<?,?>> items=new java.util.HashMap<>();
        flagged.evaluationItems().forEach(i->items.put(((Map<?,?>)i).get("evaluationCriterionId"),(Map<?,?>)i));
        assertEquals(true,items.get(qualitative).get("estimated"));
        assertEquals(true,items.get(band).get("estimated"),"원문 구간 양수 점수도 추정");
        assertEquals(false,items.get(quantitative).get("estimated"));
        assertNull(items.get(quantitative).get("estimateNotice"));

        var plain=List.of(new a509.sai42.analysis.repository.AnalysisQueryRepository.Evaluation(UUID.randomUUID(),quantitative,"READY","SCORED"));
        var older=(Map<?,?>)assembler.assemble(scored(base,"scoring-v6"),DataBasis.COMPANY_SHARED,metadata,List.of(),List.of(),plain,Set.of())
            .recommendation().get("score");
        assertEquals(true,older.get("estimated"),"사유 코드 도입 전 scoring-v6 분석도 점수는 추정으로 표시");
        var notEstimated=(Map<?,?>)assembler.assemble(scored(base,"scoring-v5"),DataBasis.COMPANY_SHARED,metadata,List.of(),List.of(),plain,Set.of())
            .recommendation().get("score");
        assertEquals(false,notEstimated.get("estimated"));
        assertNull(notEstimated.get("estimateNotice"));
    }

    private static AnalysisReadModel scored(AnalysisReadModel base,String prompt) {
        return new AnalysisReadModel(base.noticeId(),base.analysisId(),base.noticeVersionId(),base.profileRevisionId(),
            base.jobStatus(),base.validity(),base.group(),base.eligibility(),base.taskFit(),base.summaryJson(),
            base.profileVersion(),base.analysisVersion(),base.analyzedAt(),null,null,1,1,
            new java.math.BigDecimal("30"),java.math.BigDecimal.ZERO,null,prompt);
    }

    /**
     * FE 11-10 요청 1·3·4번: 과업 이름, 평가 항목 이름·배점, 회사 근거의 출처와 기준일을 준다.
     * 항목별 이유는 저장된 문장이 아니라 판정 상태에 대응하는 정해진 문구다. 읽을 수 없는 결과에는 근거를 주지 않는다.
     */
    @Test void detailCarriesItemLabelsEvidenceSourcesAndFixedPhrases() {
        UUID profileRevision=UUID.randomUUID(),version=UUID.randomUUID(),task=UUID.randomUUID(),criterion=UUID.randomUUID(),rule=UUID.randomUUID();
        UUID taskResult=UUID.randomUUID(),evaluationResult=UUID.randomUUID(),conditionResult=UUID.randomUUID(),hiddenResult=UUID.randomUUID();
        UUID e1=UUID.randomUUID(),e2=UUID.randomUUID(),e3=UUID.randomUUID(),hiddenCriterion=UUID.randomUUID();
        var a=new AnalysisReadModel(notice,analysis,UUID.randomUUID(),profileRevision,"SUCCEEDED","CURRENT","PRIORITY_REVIEW",
            "SATISFIED","HIGH","{}",7L,3L,Instant.now(),null,null,1,1);
        when(repository.find(company,DataBasis.COMPANY_SHARED,List.of(notice))).thenReturn(Map.of(notice,a));
        when(source.detail(notice,a.noticeVersionId())).thenReturn(new AnalysisNoticeSource.DetailMetadata(
            Map.of(rule,new AnalysisNoticeSource.Condition("LICENSE","소프트웨어사업자 신고",null,null,null)),List.of(),null));
        Map<UUID,Set<UUID>> links=Map.of(taskResult,Set.of(e1,e2),evaluationResult,Set.of(e1),conditionResult,Set.of(e3),hiddenResult,Set.of(e3));
        when(repository.evidence(analysis)).thenReturn(links);
        when(repository.conditions(analysis)).thenReturn(List.of(new AnalysisQueryRepository.Condition(conditionResult,rule,false,"SATISFIED","SATISFIED",null,null,null)));
        // 원문 구분선("-----")이 과업으로 채택된 행은 표에서 빠지고, 다른 과업 행은 그대로 남는다
        UUID separatorTask=UUID.randomUUID(), separatorResult=UUID.randomUUID(), headerTask=UUID.randomUUID(), headerResult=UUID.randomUUID();
        when(repository.tasks(analysis)).thenReturn(List.of(new AnalysisQueryRepository.Task(separatorResult,separatorTask,"NO_EVIDENCE","x"),
            new AnalysisQueryRepository.Task(headerResult,headerTask,"NO_EVIDENCE","x"),
            new AnalysisQueryRepository.Task(taskResult,task,"DIRECT","모델이 쓴 문장")));
        when(repository.evaluations(analysis)).thenReturn(List.of(
            new AnalysisQueryRepository.Evaluation(evaluationResult,criterion,"READY","모델이 쓴 문장"),
            new AnalysisQueryRepository.Evaluation(hiddenResult,hiddenCriterion,"COMPANY_INFO_REQUIRED","모델이 쓴 문장")));
        UUID bundle=UUID.randomUUID(); String contentHash="c".repeat(64);
        when(repository.fixedAdoption(analysis)).thenReturn(Optional.of(new AnalysisQueryRepository.FixedAdoption(version,bundle,2L,contentHash)));
        when(evidence.readableResults(eq(user),eq(company),eq(DataBasis.COMPANY_SHARED),anyList()))
            .thenReturn(Map.of(analysis,Set.of(taskResult,evaluationResult,conditionResult)));
        var g2b=new AnalysisEvidenceAccess.EvidenceSource("PUBLIC_SOURCE","G2B_VENDOR",java.time.LocalDate.of(2026,10,20));
        var member=new AnalysisEvidenceAccess.EvidenceSource("DOCUMENT_REVIEW",null,null);
        when(evidence.evidenceSources(eq(company),eq(DataBasis.COMPANY_SHARED),eq(profileRevision),eq(Set.of(e1,e2,e3))))
            .thenReturn(Map.of(e1,g2b,e2,g2b,e3,member));

        var fixed=mock(a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput.class);
        // 고정 입력의 과업 이름에 HWP 원문 제어문자와 맨 앞 글머리 기호가 섞여 있어도 화면에는 정리돼 나온다
        when(fixed.tasks()).thenReturn(List.of(new a509.sai42.analysis.input.NoticeFixedInputSource.CoreTask(task,"○ 민원\u0001 유형\u0001 자동 분류와 답변 생성\u0001",null,null,null),
            new a509.sai42.analysis.input.NoticeFixedInputSource.CoreTask(separatorTask,"--------------------",null,null,null),
            new a509.sai42.analysis.input.NoticeFixedInputSource.CoreTask(headerTask,"요구사항 ID",null,null,null)));
        when(fixed.criteria()).thenReturn(List.of(new a509.sai42.analysis.input.NoticeFixedInputSource.EvaluationCriterion(
            criterion,null,"TECH","기술 구현 방안",null,new java.math.BigDecimal("25"),"점",null,true,1)));
        when(fixed.bundleId()).thenReturn(bundle); when(fixed.contentHash()).thenReturn(contentHash);
        var port=mock(a509.sai42.analysis.input.NoticeFixedInputSource.class);
        // 분석이 고정한 묶음(버전·묶음·포인터 세대)으로 찾는다. 현재 묶음 조회는 쓰지 않는다
        when(port.fixedInput(version,bundle,2L)).thenReturn(Optional.of(fixed));
        @SuppressWarnings("unchecked") ObjectProvider<a509.sai42.analysis.input.NoticeFixedInputSource> ports=mock(ObjectProvider.class);
        when(ports.getIfAvailable()).thenReturn(port);
        var withLabels=new AnalysisQueryService(memberships,repository,assembler,sources,evidences,null,ports);

        var result=withLabels.detail(user,company,notice);

        verify(port,never()).fixedInput(any(UUID.class));
        assertEquals(1,result.taskMatches().size());
        var taskItem=(Map<?,?>)result.taskMatches().getFirst();
        assertEquals("민원 유형 자동 분류와 답변 생성",taskItem.get("title"));
        assertEquals("같은 종류의 수행 실적을 확인했습니다.",taskItem.get("reason"));
        // 같은 출처·기준일의 근거 두 개는 한 번만 나온다
        assertEquals(List.of(Map.of("sourceKind","PUBLIC_SOURCE","sourceCode","G2B_VENDOR","basisDate",java.time.LocalDate.of(2026,10,20))),taskItem.get("companyEvidence"));

        var ready=(Map<?,?>)result.evaluationItems().get(0);
        assertEquals("기술 구현 방안",ready.get("title")); assertEquals(new java.math.BigDecimal("25"),ready.get("points"));
        assertEquals("점",ready.get("unit")); assertEquals(true,ready.get("leaf"));
        assertEquals("회사 근거를 확인했습니다.",ready.get("reason"));
        assertEquals(1,((List<?>)ready.get("companyEvidence")).size());

        // 읽을 수 없는 결과: 문구는 주고 근거는 주지 않는다. 포트에 없는 항목은 이름이 null이다
        var hidden=(Map<?,?>)result.evaluationItems().get(1);
        assertNull(hidden.get("title")); assertNull(hidden.get("points"));
        assertEquals("회사 정보를 보완하면 확인할 수 있습니다.",hidden.get("reason"));
        assertEquals(List.of(),hidden.get("companyEvidence"));

        var condition=result.eligibilityConditions().getFirst();
        Map<String,Object> expected=new LinkedHashMap<>();
        expected.put("sourceKind","DOCUMENT_REVIEW"); expected.put("sourceCode",null); expected.put("basisDate",null);
        assertEquals(List.of(expected),condition.companyEvidence());
        // 모델이 쓴 문장은 어디에도 나가지 않는다
        assertFalse(json.writeValueAsString(result).contains("모델이 쓴 문장"));
    }
    @Test void itemLabelsAndEvidenceSourcesAreOptionalExtras() {
        UUID taskResult=UUID.randomUUID(),task=UUID.randomUUID();
        var a=row("CURRENT","{}");
        when(repository.find(company,DataBasis.COMPANY_SHARED,List.of(notice))).thenReturn(Map.of(notice,a));
        when(source.detail(notice,a.noticeVersionId())).thenReturn(new AnalysisNoticeSource.DetailMetadata(Map.of(),List.of(),null));
        when(repository.evidence(analysis)).thenReturn(Map.of(taskResult,Set.of(UUID.randomUUID())));
        when(repository.tasks(analysis)).thenReturn(List.of(new AnalysisQueryRepository.Task(taskResult,task,"NO_EVIDENCE","x")));
        when(evidence.readableResults(any(),any(),any(),anyList())).thenReturn(Map.of(analysis,Set.of(taskResult)));
        when(evidence.evidenceSources(any(),any(),any(),any())).thenThrow(new IllegalStateException("BE1 조회 장애"));
        var port=mock(a509.sai42.analysis.input.NoticeFixedInputSource.class);
        when(repository.fixedAdoption(analysis)).thenReturn(Optional.of(new AnalysisQueryRepository.FixedAdoption(UUID.randomUUID(),UUID.randomUUID(),1L,"c".repeat(64))));
        when(port.fixedInput(any(),any(),anyLong())).thenThrow(new IllegalStateException("BE2 조회 장애"));
        @SuppressWarnings("unchecked") ObjectProvider<a509.sai42.analysis.input.NoticeFixedInputSource> ports=mock(ObjectProvider.class);
        when(ports.getIfAvailable()).thenReturn(port);

        var result=new AnalysisQueryService(memberships,repository,assembler,sources,evidences,null,ports).detail(user,company,notice);

        var item=(Map<?,?>)result.taskMatches().getFirst();
        assertNull(item.get("title")); assertEquals(List.of(),item.get("companyEvidence"));
        assertEquals("관련된 수행 실적을 확인하지 못했습니다.",item.get("reason"));
    }

    /**
     * 이름은 분석이 고정한 묶음에서만 찾는다. 재채택으로 현재 묶음이 달라졌거나(기본 구현은 empty),
     * 받은 묶음의 내용 해시가 분석에 남긴 값과 다르거나, 분석에 채택 값이 없으면 이름 없이 내보낸다.
     */
    @Test void labelsComeOnlyFromTheBundleTheAnalysisFixed() {
        UUID version=UUID.randomUUID(),bundle=UUID.randomUUID(),task=UUID.randomUUID(),taskResult=UUID.randomUUID();
        var a=row("CURRENT","{}");
        when(repository.find(company,DataBasis.COMPANY_SHARED,List.of(notice))).thenReturn(Map.of(notice,a));
        when(source.detail(notice,a.noticeVersionId())).thenReturn(new AnalysisNoticeSource.DetailMetadata(Map.of(),List.of(),null));
        when(repository.tasks(analysis)).thenReturn(List.of(new AnalysisQueryRepository.Task(taskResult,task,"DIRECT","x")));
        var fixed=mock(a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput.class);
        when(fixed.bundleId()).thenReturn(bundle); when(fixed.pointerSeq()).thenReturn(3L); when(fixed.contentHash()).thenReturn("c".repeat(64));
        when(fixed.tasks()).thenReturn(List.of(new a509.sai42.analysis.input.NoticeFixedInputSource.CoreTask(task,"과업 이름",null,null,null)));
        when(fixed.criteria()).thenReturn(List.of());
        // 실제 포트의 기본 구현: 현재 묶음만 안다
        a509.sai42.analysis.input.NoticeFixedInputSource port=noticeVersionId->Optional.of(fixed);
        @SuppressWarnings("unchecked") ObjectProvider<a509.sai42.analysis.input.NoticeFixedInputSource> ports=mock(ObjectProvider.class);
        when(ports.getIfAvailable()).thenReturn(port);
        var withLabels=new AnalysisQueryService(memberships,repository,assembler,sources,evidences,null,ports);
        java.util.function.Supplier<Object> title=()->((Map<?,?>)withLabels.detail(user,company,notice).taskMatches().getFirst()).get("title");

        when(repository.fixedAdoption(analysis)).thenReturn(Optional.of(new AnalysisQueryRepository.FixedAdoption(version,bundle,3L,"c".repeat(64))));
        assertEquals("과업 이름",title.get(),"현재 묶음이 분석이 고정한 묶음과 같다");

        when(repository.fixedAdoption(analysis)).thenReturn(Optional.of(new AnalysisQueryRepository.FixedAdoption(version,bundle,1L,"c".repeat(64))));
        assertNull(title.get(),"같은 묶음이라도 포인터 세대가 다르면 기본 구현은 주지 않는다(이력 검증은 BE2 오버라이드)");

        when(repository.fixedAdoption(analysis)).thenReturn(Optional.of(new AnalysisQueryRepository.FixedAdoption(version,UUID.randomUUID(),3L,"c".repeat(64))));
        assertNull(title.get(),"재채택으로 현재 묶음이 달라졌다");

        when(repository.fixedAdoption(analysis)).thenReturn(Optional.of(new AnalysisQueryRepository.FixedAdoption(version,bundle,3L,"d".repeat(64))));
        assertNull(title.get(),"내용 해시가 분석에 남긴 값과 다르다");

        when(repository.fixedAdoption(analysis)).thenReturn(Optional.empty());
        assertNull(title.get(),"분석에 채택 값이 없다");
    }
}

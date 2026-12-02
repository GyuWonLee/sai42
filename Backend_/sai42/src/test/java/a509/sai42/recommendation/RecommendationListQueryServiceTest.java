package a509.sai42.recommendation;
import java.util.*;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.analysis.api.*;
import a509.sai42.analysis.repository.AnalysisQueryRepository;
import a509.sai42.analysis.service.AnalysisResponseAssembler;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.company.api.*;
import a509.sai42.recommendation.api.*;
import a509.sai42.recommendation.dto.*;
import a509.sai42.recommendation.repository.RecommendationListQueryRepository;
import a509.sai42.recommendation.repository.RecommendationListQueryRepository.Row;
import a509.sai42.recommendation.pagination.RecommendationCursorCodec;
import a509.sai42.recommendation.service.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class RecommendationListQueryServiceTest {
    @Test void unscoredCardRetainsNullScoreAndSourceReviewFlag() {
        var base=row(UUID.randomUUID());var summary=json.writeValueAsString(Map.of("flags",Map.of("needs_company_input",false,"needs_source_review",true),"reasons",List.of()));
        var unscored=new Row(base.recommendationId(),base.noticeId(),base.noticeVersionId(),base.profileRevisionId(),base.analysisId(),"ENRICHMENT_REQUIRED","SOURCE_REVIEW_REQUIRED","UNDETERMINED",summary,null,"CURRENT",1,new RecommendationRankingPolicy.Key(null,BigDecimal.ZERO,base.noticeId()));
        when(repository.page(company,DataBasis.COMPANY_SHARED,all,null,100)).thenReturn(List.of(unscored));
        when(notices.cards(any())).thenReturn(Map.of(new NoticeCardSource.Key(unscored.noticeId(),unscored.noticeVersionId()),card("T",true)));
        when(analyses.evidenceFor(any())).thenReturn(Map.of());
        var result=service.get(user,company,all,null,20);assertEquals(1,result.items().size());
        assertNull(result.items().getFirst().score());assertTrue(result.items().getFirst().needsSourceReview());
    }
    UUID user=UUID.randomUUID(),company=UUID.randomUUID();
    MembershipQueryService memberships=mock(MembershipQueryService.class);
    RecommendationListQueryRepository repository=mock(RecommendationListQueryRepository.class);
    AnalysisQueryRepository analyses=mock(AnalysisQueryRepository.class);
    RecommendationInterestSource interest=mock(RecommendationInterestSource.class);
    NoticeCardSource notices=mock(NoticeCardSource.class);
    AnalysisEvidenceAccess evidence=mock(AnalysisEvidenceAccess.class);
    @SuppressWarnings("unchecked") ObjectProvider<RecommendationInterestSource> interests=mock(ObjectProvider.class);
    @SuppressWarnings("unchecked") ObjectProvider<NoticeCardSource> cards=mock(ObjectProvider.class);
    @SuppressWarnings("unchecked") ObjectProvider<AnalysisEvidenceAccess> evidences=mock(ObjectProvider.class);
    JsonMapper json=new JsonMapper(); RecommendationCursorCodec cursors=new RecommendationCursorCodec();
    Instant now=Instant.parse("2026-11-07T00:00:00Z");
    RecommendationListQueryService service=new RecommendationListQueryService(memberships,repository,analyses,new AnalysisResponseAssembler(json),json,cursors,interests,cards,evidences,Clock.fixed(now,ZoneOffset.UTC));
    RecommendationFilters all=new RecommendationFilters(null,null,null);
    @BeforeEach void setup() {
        when(memberships.requirePublicViewer(user,company)).thenReturn(new PublicViewerAccess(user,company,CompanyRole.MEMBER,DataBasis.COMPANY_SHARED));
        when(interests.getIfAvailable()).thenReturn(interest);when(cards.getIfAvailable()).thenReturn(notices);when(evidences.getIfAvailable()).thenReturn(evidence);
        when(interest.current(company)).thenReturn(new RecommendationInterestSource.Snapshot(company,1,List.of(new RecommendationInterestSource.Field("T",RecommendationInterestSource.Kind.TECH,null))));
        when(repository.cardFacts(any())).thenAnswer(call->{
            Map<UUID,RecommendationListQueryRepository.CardFacts> facts=new HashMap<>();
            for(Object id:(Collection<?>)call.getArgument(0)) facts.put((UUID)id,new RecommendationListQueryRepository.CardFacts(
                new RecommendationListQueryRepository.EligibilityCount(0,0),List.of()));
            return facts;
        });
    }
    Row row(UUID resultId) {
        UUID notice=UUID.randomUUID();
        String summary=json.writeValueAsString(Map.of("flags",Map.of("needs_company_input",false,"needs_source_review",false),
            "reasons",List.of(Map.of("code","EXPERIENCE_MATCH","text","private company fact","ref",Map.of("type","REQUIREMENT_RESULT","id",resultId.toString())))));
        return new Row(UUID.randomUUID(),notice,UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),"PRIORITY_REVIEW","SATISFIED","HIGH",summary,"private company fact","CURRENT",1,
            new RecommendationRankingPolicy.Key(new BigDecimal("90.00"), BigDecimal.ZERO, notice));
    }
    NoticeCardSource.Card card(String code,boolean readable) { return new NoticeCardSource.Card("title","organization",Set.of(new NoticeCardSource.Classification(code,null)),null,readable,false); }
    @Test void cancelledAndClosedNoticesAreFilteredBeforePagination() {
        Row cancelled=row(UUID.randomUUID()), expired=row(UUID.randomUUID()), closesNow=row(UUID.randomUUID());
        Row unknown=row(UUID.randomUUID()), open=row(UUID.randomUUID());
        when(repository.page(company,DataBasis.COMPANY_SHARED,all,null,100))
            .thenReturn(List.of(cancelled,expired,closesNow,unknown,open));
        when(notices.cards(any())).thenReturn(Map.of(
            new NoticeCardSource.Key(cancelled.noticeId(),cancelled.noticeVersionId()),visibilityCard(now.plusSeconds(1),true),
            new NoticeCardSource.Key(expired.noticeId(),expired.noticeVersionId()),visibilityCard(now.minusSeconds(1),false),
            new NoticeCardSource.Key(closesNow.noticeId(),closesNow.noticeVersionId()),visibilityCard(now,false),
            new NoticeCardSource.Key(unknown.noticeId(),unknown.noticeVersionId()),visibilityCard(null,false),
            new NoticeCardSource.Key(open.noticeId(),open.noticeVersionId()),visibilityCard(now.plusSeconds(1),false)));
        when(analyses.evidenceFor(any())).thenReturn(Map.of());
        var result=service.get(user,company,all,null,2);
        assertEquals(List.of(unknown.noticeId(),open.noticeId()),result.items().stream().map(r->r.noticeId()).toList());
        assertFalse(result.hasNext());
    }
    private NoticeCardSource.Card visibilityCard(Instant deadline,boolean cancelled) {
        return new NoticeCardSource.Card("title","organization",Set.of(new NoticeCardSource.Classification("T",null)),
            deadline==null?null:new NoticeCardSource.Deadline("BID_CLOSE",deadline),false,cancelled);
    }
    @Test void parentNoticeIdLinksApplicationUnitCardsToTheAnnouncement() {
        // BE2·FE 11-13: 신청 단위 카드는 noticeId가 신청 단위 id라 7.1 공고 id와 다르다. 소속 공고 id를 parentNoticeId로 준다
        UUID parent=UUID.randomUUID();
        Row base=row(UUID.randomUUID());
        Row unit=new Row(base.recommendationId(),base.noticeId(),base.noticeVersionId(),base.profileRevisionId(),base.analysisId(),base.group(),
            base.eligibility(),base.taskFit(),base.summaryJson(),base.primaryReason(),base.validity(),base.analysisVersion(),base.key(),parent);
        Row announcement=row(UUID.randomUUID());
        var unitKey=new NoticeCardSource.Key(unit.noticeId(),unit.noticeVersionId());
        var announcementKey=new NoticeCardSource.Key(announcement.noticeId(),announcement.noticeVersionId());
        when(repository.page(any(),any(),any(),any(),anyInt())).thenReturn(List.of(unit,announcement));
        var unitCard=new NoticeCardSource.Card("title","organization",Set.of(new NoticeCardSource.Classification("T",null)),null,false,false,null,"2");
        when(notices.cards(any())).thenReturn(Map.of(unitKey,unitCard,announcementKey,card("T",false)));
        when(analyses.evidenceFor(any())).thenReturn(Map.of());
        var items=service.get(user,company,all,null,20).items();
        var byNotice=new HashMap<UUID,a509.sai42.recommendation.dto.response.RecommendationCardResponse>();
        items.forEach(i->byNotice.put(i.noticeId(),i));
        assertEquals(parent,byNotice.get(unit.noticeId()).parentNoticeId());
        assertNull(byNotice.get(announcement.noticeId()).parentNoticeId());
        // BE2 11-13: 신청 단위 분류 번호를 그대로 싣고, DEFAULT 단위(포트 값 없음)는 null
        assertEquals("2",byNotice.get(unit.noticeId()).bidClassificationNo());
        assertNull(byNotice.get(announcement.noticeId()).bidClassificationNo());
        // 칸은 항상 있다(null이어도 JSON에 나옴)
        assertTrue(json.writeValueAsString(byNotice.get(announcement.noticeId())).contains("\"parentNoticeId\":null"));
        assertTrue(json.writeValueAsString(byNotice.get(announcement.noticeId())).contains("\"bidClassificationNo\":null"));
    }
    @Test void currentEvidenceFailureHidesCompanyTextButKeepsClassification() {
        UUID result=UUID.randomUUID();var row=row(result);var key=new NoticeCardSource.Key(row.noticeId(),row.noticeVersionId());
        when(repository.page(eq(company),eq(DataBasis.COMPANY_SHARED),eq(all),isNull(),eq(100))).thenReturn(List.of(row));
        when(notices.cards(Set.of(key))).thenReturn(Map.of(key,card("T",true)));
        when(analyses.evidenceFor(any())).thenReturn(Map.of(row.analysisId(),Map.of(result,Set.of(UUID.randomUUID()))));
        when(evidence.readableResults(any(),any(),any(),any())).thenThrow(new IllegalStateException("lookup unavailable"));
        var answer=service.get(user,company,all,null,20).items().getFirst();
        assertNull(answer.representativeReason());assertEquals("PRIORITY_REVIEW",answer.group());
        String serialized=json.writeValueAsString(answer);assertFalse(serialized.contains("private company fact"));assertFalse(serialized.contains("taskFitScore"));
        // 11-10 점수 공개: 정렬에 쓰는 공식·가산 합계를 그대로 준다
        assertEquals(new BigDecimal("90.00"),answer.score().official());assertEquals(BigDecimal.ZERO,answer.score().bonus());
        assertEquals(new BigDecimal("90"),answer.score().total());
    }
    @Test void noticeEvidenceMustAlsoBeAvailableAndReturnedIdsAreRestrictedToLinkedResults() {
        UUID result=UUID.randomUUID();var row=row(result);var key=new NoticeCardSource.Key(row.noticeId(),row.noticeVersionId());
        when(repository.page(any(),any(),any(),any(),anyInt())).thenReturn(List.of(row));
        when(notices.cards(Set.of(key))).thenReturn(Map.of(key,card("T",false)));
        when(analyses.evidenceFor(any())).thenReturn(Map.of(row.analysisId(),Map.of(result,Set.of(UUID.randomUUID()))));
        when(evidence.readableResults(any(),any(),any(),any())).thenReturn(Map.of(row.analysisId(),Set.of(result)));
        assertNull(service.get(user,company,all,null,20).items().getFirst().representativeReason());
        when(notices.cards(Set.of(key))).thenReturn(Map.of(key,card("T",true)));
        assertEquals("private company fact",service.get(user,company,all,null,20).items().getFirst().representativeReason());
        when(analyses.evidenceFor(any())).thenReturn(Map.of());
        assertNull(service.get(user,company,all,null,20).items().getFirst().representativeReason());
    }
    @Test void interestFilteringContinuesScanningSoUnmatchedRowsDoNotCreateEmptyPages() {
        List<Row> first=new ArrayList<>();for(int i=0;i<100;i++) first.add(row(UUID.randomUUID()));
        Row matching=row(UUID.randomUUID());
        when(repository.page(eq(company),eq(DataBasis.COMPANY_SHARED),eq(all),isNull(),eq(100))).thenReturn(first);
        when(repository.page(company,DataBasis.COMPANY_SHARED,all,first.getLast().key(),100)).thenReturn(List.of(matching));
        when(analyses.evidenceFor(any())).thenReturn(Map.of());when(evidence.readableResults(any(),any(),any(),any())).thenReturn(Map.of());
        when(notices.cards(any())).thenAnswer(i->{
            Set<NoticeCardSource.Key> keys=i.getArgument(0);Map<NoticeCardSource.Key,NoticeCardSource.Card> response=new HashMap<>();
            keys.forEach(k->response.put(k,card(k.noticeId().equals(matching.noticeId())?"T":"OTHER",false)));return response;
        });
        var result=service.get(user,company,all,null,20);
        assertEquals(List.of(matching.noticeId()),result.items().stream().map(r->r.noticeId()).toList());assertFalse(result.hasNext());
        verify(notices,times(2)).cards(any());
    }
    @Test void candidateUsesPublicBasisAndMissingOwnerAdapterIsNotAnEmptySuccessfulResult() {
        when(memberships.requirePublicViewer(user,company)).thenReturn(new PublicViewerAccess(user,company,CompanyRole.ADMIN_CANDIDATE,DataBasis.PUBLIC_ONLY));
        when(repository.page(company,DataBasis.PUBLIC_ONLY,all,null,100)).thenReturn(List.of());
        assertTrue(service.get(user,company,all,null,20).items().isEmpty());verify(repository).page(company,DataBasis.PUBLIC_ONLY,all,null,100);
        when(cards.getIfAvailable()).thenReturn(null);
        assertThrows(BusinessException.class,()->service.get(user,company,all,null,20));
    }
    @Test void nextCursorIsLastReturnedCardAndBindsCurrentInterests() {
        Row a=row(UUID.randomUUID()),b=row(UUID.randomUUID());
        when(repository.page(any(),any(),any(),any(),anyInt())).thenReturn(List.of(a,b));when(analyses.evidenceFor(any())).thenReturn(Map.of());
        when(evidence.readableResults(any(),any(),any(),any())).thenReturn(Map.of());
        when(notices.cards(any())).thenAnswer(i->{Set<NoticeCardSource.Key> keys=i.getArgument(0);Map<NoticeCardSource.Key,NoticeCardSource.Card> map=new HashMap<>();keys.forEach(k->map.put(k,card("T",false)));return map;});
        var result=service.get(user,company,all,null,1);assertTrue(result.hasNext());assertEquals(1,result.items().size());
        assertEquals(a.key(),cursors.decode(result.nextCursor(),new RecommendationCursorCodec.Scope(company,DataBasis.COMPANY_SHARED,1,all.key())));
        when(interest.current(company)).thenReturn(new RecommendationInterestSource.Snapshot(company,2,List.of(new RecommendationInterestSource.Field("T",RecommendationInterestSource.Kind.TECH,null))));
        assertThrows(BusinessException.class,()->service.get(user,company,all,result.nextCursor(),1));
    }

    /** FE 11-11: 카드에 사업예산·자격 충족률·유사 실적 건수. 근거를 못 읽는 과업이 있으면 건수는 null(0으로 오해하지 않게). */
    @Test void cardCarriesBudgetEligibilityRatioAndRelatedProjects() {
        UUID first=UUID.randomUUID(),second=UUID.randomUUID(),p1=UUID.randomUUID(),p2=UUID.randomUUID();
        var row=row(first);var key=new NoticeCardSource.Key(row.noticeId(),row.noticeVersionId());
        when(repository.page(eq(company),eq(DataBasis.COMPANY_SHARED),eq(all),isNull(),eq(100))).thenReturn(List.of(row));
        when(notices.cards(Set.of(key))).thenReturn(Map.of(key,new NoticeCardSource.Card("title","organization",
            Set.of(new NoticeCardSource.Classification("T",null)),null,true,false,new NoticeCardSource.Amount(150_000_000L,"KRW"))));
        when(analyses.evidenceFor(any())).thenReturn(Map.of(row.analysisId(),Map.of(first,Set.of(UUID.randomUUID()),second,Set.of(UUID.randomUUID()))));
        when(repository.cardFacts(List.of(row.analysisId()))).thenReturn(Map.of(row.analysisId(),new RecommendationListQueryRepository.CardFacts(
            new RecommendationListQueryRepository.EligibilityCount(3,4),
            List.of(new RecommendationListQueryRepository.RelatedTask(first,Set.of(p1,p2)),new RecommendationListQueryRepository.RelatedTask(second,Set.of(p2))))));
        when(evidence.readableResults(any(),any(),any(),any())).thenReturn(Map.of(row.analysisId(),Set.of(first,second)));
        var card=service.get(user,company,all,null,20).items().getFirst();
        assertEquals(new NoticeCardSource.Amount(150_000_000L,"KRW"),card.amount());
        assertEquals(3,card.eligibilitySummary().satisfied()); assertEquals(4,card.eligibilitySummary().total());
        assertEquals(2,card.relatedProjectCount(),"같은 실적은 한 번");
        var serialized=json.readTree(json.writeValueAsString(card));
        assertEquals(150_000_000L,serialized.path("amount").path("value").asLong()); assertEquals("KRW",serialized.path("amount").path("currency").asString());

        when(evidence.readableResults(any(),any(),any(),any())).thenReturn(Map.of(row.analysisId(),Set.of(first)));
        assertNull(service.get(user,company,all,null,20).items().getFirst().relatedProjectCount());
        when(notices.cards(Set.of(key))).thenReturn(Map.of(key,card("T",true)));
        var empty=json.readTree(json.writeValueAsString(service.get(user,company,all,null,20).items().getFirst()));
        assertTrue(empty.has("amount") && empty.get("amount").isNull(),"예산이 없어도 칸은 있다");
        assertTrue(empty.has("relatedProjectCount"));
    }

    /** FE 11-10: 8.1 응답에 회사 단위 진행 상태를 함께 준다. 목록이 비어도 상태는 항상 있다. */
    @Test void pageCarriesCompanyAnalysisState() {
        when(repository.pending(company,DataBasis.COMPANY_SHARED)).thenReturn(new RecommendationListQueryRepository.Pending(12,3));
        var page=service.page(user,company,new RecommendationFilters(null,null,null),null,20);
        assertEquals(12,page.analysisState().queued()); assertEquals(3,page.analysisState().processing());
        assertEquals(interests.getIfAvailable().current(company).fields().stream().anyMatch(f->f.kind()==RecommendationInterestSource.Kind.TECH),
            page.analysisState().interestConfigured());
        var same=service.get(user,company,new RecommendationFilters(null,null,null),null,20);
        assertEquals(same.items(),page.items()); assertEquals(same.hasNext(),page.hasNext()); assertEquals(same.nextCursor(),page.nextCursor());
    }
}

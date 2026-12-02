package a509.sai42.conversation;

import java.util.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.company.document.DocumentQueryService;
import a509.sai42.notice.basic.NoticeChatQueryService;
import a509.sai42.notice.saved.*;
import a509.sai42.notice.preparation.*;
import a509.sai42.recommendation.service.RecommendationListQueryService;
import a509.sai42.recommendation.dto.RecommendationFilters;
import a509.sai42.recommendation.dto.response.RecommendationCardResponse;
import a509.sai42.common.response.CursorPage;
import a509.sai42.common.exception.*;

class OwnedChatLookupProviderTest {
    UUID user=UUID.randomUUID(),company=UUID.randomUUID();
    MembershipQueryService members=mock(MembershipQueryService.class);
    RecommendationListQueryService recommendations=mock(RecommendationListQueryService.class);
    SavedNoticeService saved=mock(SavedNoticeService.class);
    PreparationService preparations=mock(PreparationService.class);
    StaticListableBeanFactory beans=new StaticListableBeanFactory();
    OwnedChatLookupProvider adapter;
    @BeforeEach void setup(){
        beans.addBean("recommendations",recommendations);beans.addBean("saved",saved);beans.addBean("preparations",preparations);
        adapter=new OwnedChatLookupProvider(members,beans.getBeanProvider(RecommendationListQueryService.class),beans.getBeanProvider(SavedNoticeService.class),beans.getBeanProvider(PreparationService.class));
        beans.addBean("lookup",adapter);
        when(recommendations.get(any(),any(),any(),any(),anyInt())).thenReturn(new CursorPage<>(List.of(),null,false));
        when(saved.list(any(),any(),anyInt())).thenReturn(new CursorPage<>(List.of(),null,false));
        when(preparations.listForChat(any(),any(),anyInt())).thenReturn(new CursorPage<>(List.of(),null,false));
    }
    ChatTools tools(){return new ChatTools(members,mock(NoticeChatQueryService.class),mock(DocumentQueryService.class),beans.getBeanProvider(ChatLookupProvider.class));}
    SavedNoticeViews.SavedItem item(boolean current,UUID scope,boolean accessible) {
        return new SavedNoticeViews.SavedItem(UUID.randomUUID(),UUID.randomUUID(),java.time.Instant.now(),current,scope,accessible,
            new SavedNoticeViews.NoticeSummary("notice-no",UUID.randomUUID(),"public notice",false,null,null,null,false),List.of());
    }
    @Test void recommendations_use_existing_owner_filters_and_preserve_partial_page(){
        var card=mock(RecommendationCardResponse.class);UUID id=UUID.randomUUID();when(card.noticeId()).thenReturn(id);when(card.title()).thenReturn("ranked notice");
        when(recommendations.get(eq(user),eq(company),any(),isNull(),eq(5))).thenReturn(new CursorPage<>(List.of(card),"next",true));
        var out=adapter.lookup(user,company,ChatLookupProvider.Topic.RECOMMENDATIONS);assertEquals(id,out.items().getFirst().id());assertTrue(out.hasMore());
        verify(recommendations).get(user,company,new RecommendationFilters(Set.of(),Set.of(),Set.of()),null,5);
    }
    @Test void recommendations_link_the_parent_announcement_not_the_application_unit(){
        var card=mock(RecommendationCardResponse.class);UUID unit=UUID.randomUUID(),parent=UUID.randomUUID();
        when(card.noticeId()).thenReturn(unit);when(card.parentNoticeId()).thenReturn(parent);when(card.title()).thenReturn("unit notice");
        when(recommendations.get(eq(user),eq(company),any(),isNull(),eq(5))).thenReturn(new CursorPage<>(List.of(card),null,false));
        assertEquals(parent,adapter.lookup(user,company,ChatLookupProvider.Topic.RECOMMENDATIONS).items().getFirst().id());
    }
    @Test void saved_skips_historical_other_company_and_inaccessible_rows_before_pagination(){
        var valid=item(true,company,true);
        when(saved.list(user,null,100)).thenReturn(new CursorPage<>(List.of(item(false,null,true),item(true,UUID.randomUUID(),true),item(true,company,false)),"next",true));
        when(saved.list(user,"next",100)).thenReturn(new CursorPage<>(List.of(valid),null,false));
        var out=adapter.lookup(user,company,ChatLookupProvider.Topic.SAVED_NOTICES);assertEquals(1,out.items().size());assertEquals(valid.noticeId(),out.items().getFirst().id());assertFalse(out.hasMore());
    }
    @Test void bounded_incomplete_scan_is_failure_instead_of_false_empty(){
        when(saved.list(eq(user),any(),eq(100))).thenReturn(new CursorPage<>(List.of(item(false,null,true)),"more",true));
        assertEquals(ChatLookupProvider.Status.FAILED,adapter.lookup(user,company,ChatLookupProvider.Topic.SAVED_NOTICES).status());verify(saved,times(4)).list(eq(user),any(),eq(100));
    }
    @Test void preparation_uses_announcement_links_and_preserves_lifecycle_status(){
        for(String status:List.of("IN_PROGRESS","COMPLETED","STOPPED")) {
            var row=mock(PreparationViews.Summary.class);UUID announcement=UUID.randomUUID();when(row.announcementId()).thenReturn(announcement);when(row.title()).thenReturn("preparation");when(row.status()).thenReturn(status);
            when(preparations.listForChat(user,company,5)).thenReturn(new CursorPage<>(List.of(row),null,true));
            var out=adapter.lookup(user,company,ChatLookupProvider.Topic.PREPARATIONS);assertEquals(announcement,out.items().getFirst().id());assertEquals(status,out.items().getFirst().preparationStatus());assertTrue(out.hasMore());
        }
    }
    @Test void missing_service_is_unavailable_not_empty(){
        var empty=new StaticListableBeanFactory();var missing=new OwnedChatLookupProvider(members,empty.getBeanProvider(RecommendationListQueryService.class),empty.getBeanProvider(SavedNoticeService.class),empty.getBeanProvider(PreparationService.class));
        for(var topic:List.of(ChatLookupProvider.Topic.RECOMMENDATIONS,ChatLookupProvider.Topic.SAVED_NOTICES,ChatLookupProvider.Topic.PREPARATIONS))assertEquals(ChatLookupProvider.Status.UNAVAILABLE,missing.lookup(user,company,topic).status());
    }
    @Test void multiple_intents_are_three_distinct_results(){
        var results=tools().lookup(user,company,"추천 저장 준비 공고");assertEquals(3,results.size());
        assertEquals(List.of("RECOMMENDATIONS","SAVED_NOTICES","PREPARATIONS"),results.stream().map(r->r.get("topic")).toList());assertTrue(results.stream().allMatch(r->"EMPTY".equals(r.get("status"))));
    }
    @Test void owner_failure_is_sanitized_and_not_reported_as_zero(){
        when(preparations.listForChat(any(),any(),anyInt())).thenThrow(new IllegalStateException("private-marker"));
        var out=tools().lookup(user,company,"준비");assertEquals("FAILED",out.getFirst().get("status"));assertFalse(out.toString().contains("private-marker"));
    }
    @Test void membership_denial_precedes_owner_services(){
        when(members.requireConnectedMember(user,company)).thenThrow(new BusinessException(CommonErrorCode.COMPANY_ACCESS_DENIED));
        assertThrows(BusinessException.class,()->adapter.lookup(user,company,ChatLookupProvider.Topic.RECOMMENDATIONS));verifyNoInteractions(recommendations,saved,preparations);
    }
}

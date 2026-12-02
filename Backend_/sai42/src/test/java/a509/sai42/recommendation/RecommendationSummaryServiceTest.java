package a509.sai42.recommendation;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.response.CursorPage;
import a509.sai42.company.api.*;
import a509.sai42.recommendation.api.HiddenNoticeSource;
import a509.sai42.recommendation.dto.response.RecommendationCardResponse;
import a509.sai42.recommendation.service.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class RecommendationSummaryServiceTest {
    UUID user=UUID.randomUUID(),company=UUID.randomUUID();MembershipQueryService memberships=mock(MembershipQueryService.class);
    RecommendationListQueryService lists=mock(RecommendationListQueryService.class);
    @SuppressWarnings("unchecked") ObjectProvider<HiddenNoticeSource> sources=mock(ObjectProvider.class);
    HiddenNoticeSource hidden=mock(HiddenNoticeSource.class);
    RecommendationSummaryService service=new RecommendationSummaryService(memberships,lists,sources);
    RecommendationCardResponse card(UUID id,String group) { return new RecommendationCardResponse(UUID.randomUUID(),id,UUID.randomUUID(),"title","org",group,"SATISFIED","HIGH",null,false,false,null,"SUCCEEDED","CURRENT",DataBasis.COMPANY_SHARED,1); }
    @Test void homeHidesUserHiddenNoticesAndKeepsGroupCountsWithoutNewHttpContract() {
        UUID a=UUID.randomUUID(),b=UUID.randomUUID();when(sources.getIfAvailable()).thenReturn(hidden);when(hidden.hiddenNoticeIds(user,company)).thenReturn(Set.of(a));
        when(lists.get(eq(user),eq(company),any(),isNull(),eq(100))).thenReturn(new CursorPage<>(List.of(card(a,"PRIORITY_REVIEW"),card(b,"FIT_REVIEW")),null,false));
        var result=service.summarize(user,company,5);assertEquals(0L,result.groupCounts().get("PRIORITY_REVIEW"));assertEquals(1L,result.groupCounts().get("FIT_REVIEW"));assertEquals(List.of(b),result.previewNoticeIds());
        verify(memberships).requirePublicViewer(user,company);
    }
    @Test void missingHiddenSourceIsNotAssumedToBeEmpty() { assertThrows(BusinessException.class,()->service.summarize(user,company,5));verifyNoInteractions(lists); }
}

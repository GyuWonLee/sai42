package a509.sai42.recommendation;
import java.util.*;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.recommendation.api.*;
import a509.sai42.recommendation.service.*;
import a509.sai42.recommendation.dto.*;
import a509.sai42.recommendation.pagination.*;
import static org.junit.jupiter.api.Assertions.*;
class RecommendationPolicyTest {
    @Test void unscoredKeysStayDistinctFromZeroAndTheirCursorRoundTrips() {
        var zero=new RecommendationRankingPolicy.Key(BigDecimal.ZERO,BigDecimal.ZERO,UUID.randomUUID());
        var unknown=new RecommendationRankingPolicy.Key(null,BigDecimal.ZERO,UUID.randomUUID());
        assertTrue(RecommendationRankingPolicy.ORDER.compare(zero,unknown)<0);
        var scope=new RecommendationCursorCodec.Scope(UUID.randomUUID(),DataBasis.COMPANY_SHARED,3,";;");
        var codec=new RecommendationCursorCodec();assertEquals(unknown,codec.decode(codec.encode(scope,unknown),scope));
        assertEquals(zero,codec.decode(codec.encode(scope,zero),scope));
        assertThrows(IllegalArgumentException.class,()->new RecommendationRankingPolicy.Key(BigDecimal.ONE.negate(),BigDecimal.ZERO,UUID.randomUUID()));
    }
    RecommendationInterestFilter filter=new RecommendationInterestFilter();
    @Test void techGroupsAndDetailsMatchWithoutIndustryBoost() {
        var group=new RecommendationInterestSource.Field("T",RecommendationInterestSource.Kind.TECH,null);
        var detail=new RecommendationInterestSource.Field("T1",RecommendationInterestSource.Kind.TECH,"T");
        assertTrue(filter.matches(List.of(group),Set.of(new NoticeCardSource.Classification("T1","T"))));
        assertTrue(filter.matches(List.of(detail),Set.of(new NoticeCardSource.Classification("T",null))));
        assertFalse(filter.matches(List.of(detail),Set.of(new NoticeCardSource.Classification("T2","T"))));
        assertFalse(filter.matches(List.of(new RecommendationInterestSource.Field("T",RecommendationInterestSource.Kind.INDUSTRY,null)),Set.of(new NoticeCardSource.Classification("T",null))));
    }
    @Test void uuidTieBreakMatchesPostgresUnsignedOrderAfterOfficialAndBonusScores() {
        var small=new RecommendationRankingPolicy.Key(BigDecimal.TEN,BigDecimal.ZERO,UUID.fromString("00000000-0000-4000-8000-000000000001"));
        var large=new RecommendationRankingPolicy.Key(BigDecimal.TEN,BigDecimal.ZERO,UUID.fromString("f0000000-0000-4000-8000-000000000001"));
        assertTrue(RecommendationRankingPolicy.ORDER.compare(small,large)<0);
        var score=new RecommendationRankingPolicy.Key(BigDecimal.TEN,BigDecimal.ONE,UUID.randomUUID());
        assertTrue(RecommendationRankingPolicy.ORDER.compare(score,small)<0);
    }
    @Test void cursorBindsCompanyBasisFiltersAndCurrentInterestVersion() {
        var codec=new RecommendationCursorCodec(); var scope=new RecommendationCursorCodec.Scope(UUID.randomUUID(),DataBasis.COMPANY_SHARED,3,";;");
        var key=new RecommendationRankingPolicy.Key(new BigDecimal("92.75"),new BigDecimal("2.25"),UUID.randomUUID());
        var token=codec.encode(scope,key);assertEquals(key,codec.decode(token,scope));
        assertThrows(BusinessException.class,()->codec.decode(token,new RecommendationCursorCodec.Scope(UUID.randomUUID(),scope.basis(),3,";;")));
        assertThrows(BusinessException.class,()->codec.decode(token,new RecommendationCursorCodec.Scope(scope.companyId(),DataBasis.PUBLIC_ONLY,3,";;")));
        assertThrows(BusinessException.class,()->codec.decode(token,new RecommendationCursorCodec.Scope(scope.companyId(),scope.basis(),4,";;")));
        assertThrows(BusinessException.class,()->codec.decode(token,new RecommendationCursorCodec.Scope(scope.companyId(),scope.basis(),3,"x;;")));
        assertThrows(BusinessException.class,()->codec.decode("garbage",scope));
        var oldCursor = Base64.getUrlEncoder().encodeToString(("1|" + scope.companyId()
            + "|COMPANY_SHARED|3|;;|1||0.9||" + key.noticeId()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThrows(BusinessException.class, () -> codec.decode(oldCursor, scope));
        var malformedScore = Base64.getUrlEncoder().encodeToString(("2|" + scope.companyId()
            + "|COMPANY_SHARED|3|;;|1E+2147483647|0|" + key.noticeId()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThrows(BusinessException.class, () -> codec.decode(malformedScore, scope));
    }
    @Test void excludedGroupsCannotBeRequestedBackIntoRecommendations() {
        var f=new RecommendationFilters(Set.of("EXCLUDED_TASK_FIT"),null,null);assertTrue(f.visibleGroups().isEmpty());
        assertFalse(new RecommendationFilters(null,Set.of("FAILED"),null).includesPublished());
        assertThrows(IllegalArgumentException.class,()->new RecommendationFilters(Set.of("UNKNOWN"),null,null));
    }
}

package a509.sai42.recommendation;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.recommendation.pagination.AnalysisChangeCursorCodec;
import a509.sai42.recommendation.pagination.AnalysisChangeCursorCodec.Position;
import a509.sai42.recommendation.repository.RecommendationChangeQueryRepository;
import a509.sai42.recommendation.service.RecommendationChangeQueryService;

class AnalysisChangeQueryTest {
    @Test void cursorRoundTripAndForeignScopeRejection() {
        var codec=new AnalysisChangeCursorCodec(); UUID company=UUID.randomUUID(), notice=UUID.randomUUID();
        var position=new Position(Instant.parse("2026-10-27T01:00:00.123456Z"),"publication:"+UUID.randomUUID());
        String cursor=codec.encode(company,notice,position);
        assertEquals(position,codec.decode(cursor,company,notice));
        assertThrows(BusinessException.class,()->codec.decode(cursor,UUID.randomUUID(),notice));
        assertThrows(BusinessException.class,()->codec.decode(cursor,company,UUID.randomUUID()));
        assertThrows(BusinessException.class,()->codec.decode("garbage",company,notice));
    }
    @Test void membershipDenialPreventsAnyHistoryRead() {
        var memberships=mock(MembershipQueryService.class); var repository=mock(RecommendationChangeQueryRepository.class);
        UUID user=UUID.randomUUID(),company=UUID.randomUUID(),notice=UUID.randomUUID();
        doThrow(new BusinessException(a509.sai42.common.exception.CommonErrorCode.AFFILIATION_VERIFICATION_REQUIRED))
            .when(memberships).requireConnectedMember(user,company);
        var service=new RecommendationChangeQueryService(memberships,repository,new AnalysisChangeCursorCodec());
        assertThrows(BusinessException.class,()->service.get(user,company,notice,null,20));
        verifyNoInteractions(repository);
    }
}

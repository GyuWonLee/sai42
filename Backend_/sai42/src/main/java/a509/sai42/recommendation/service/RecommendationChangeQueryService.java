package a509.sai42.recommendation.service;

import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.response.CursorPage;
import a509.sai42.recommendation.dto.response.AnalysisChangeEvent;
import a509.sai42.recommendation.pagination.AnalysisChangeCursorCodec;
import a509.sai42.recommendation.pagination.AnalysisChangeCursorCodec.Position;
import a509.sai42.recommendation.repository.RecommendationChangeQueryRepository;

@Service
public class RecommendationChangeQueryService {
    private final MembershipQueryService memberships;
    private final RecommendationChangeQueryRepository repository;
    private final AnalysisChangeCursorCodec cursors;
    public RecommendationChangeQueryService(MembershipQueryService memberships,
        RecommendationChangeQueryRepository repository, AnalysisChangeCursorCodec cursors) {
        this.memberships=memberships; this.repository=repository; this.cursors=cursors;
    }
    @Transactional(readOnly=true)
    public CursorPage<AnalysisChangeEvent> get(UUID user, UUID company, UUID notice, String cursor, int size) {
        memberships.requireConnectedMember(user,company);
        if (size < 1 || size > 100) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        var found=repository.find(company,notice,cursors.decode(cursor,company,notice),size+1);
        boolean hasNext=found.size()>size;
        var items=found.subList(0,Math.min(size,found.size()));
        String next=null;
        if (hasNext) {
            var last=items.getLast();
            next=cursors.encode(company,notice,new Position(last.occurredAt(),last.eventId()));
        }
        return new CursorPage<>(items,next,hasNext);
    }
}

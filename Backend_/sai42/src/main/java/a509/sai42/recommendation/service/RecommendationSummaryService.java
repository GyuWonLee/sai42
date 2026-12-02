package a509.sai42.recommendation.service;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.ObjectProvider;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.common.exception.*;
import a509.sai42.recommendation.api.HiddenNoticeSource;
import a509.sai42.recommendation.dto.RecommendationFilters;
/** Internal aggregation only. No HTTP summary DTO/endpoint until API 5.3's TBD response is agreed. */
@Service
public class RecommendationSummaryService {
    private final MembershipQueryService memberships;private final RecommendationListQueryService lists;
    private final ObjectProvider<HiddenNoticeSource> hidden;
    public RecommendationSummaryService(MembershipQueryService memberships,RecommendationListQueryService lists,ObjectProvider<HiddenNoticeSource> hidden) {
        this.memberships=memberships;this.lists=lists;this.hidden=hidden;
    }
    public record Snapshot(Map<String,Long> groupCounts,List<UUID> previewNoticeIds) {
        public Snapshot { groupCounts=Map.copyOf(groupCounts); previewNoticeIds=List.copyOf(previewNoticeIds); }
    }
    public Snapshot summarize(UUID user,UUID company,int previewLimit) {
        memberships.requirePublicViewer(user,company);
        if(previewLimit<0 || previewLimit>100) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        var source=hidden.getIfAvailable();if(source==null) throw new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR);
        var excluded=Set.copyOf(Objects.requireNonNull(source.hiddenNoticeIds(user,company)));
        Map<String,Long> counts=new LinkedHashMap<>();RecommendationRankingPolicy.GROUPS.forEach(g->counts.put(g,0L));
        List<UUID> preview=new ArrayList<>();Set<UUID> seen=new HashSet<>();String cursor=null;
        do {
            var page=lists.get(user,company,new RecommendationFilters(null,null,null),cursor,100);
            for(var card:page.items()) if(!excluded.contains(card.noticeId()) && seen.add(card.noticeId())) {
                counts.compute(card.group(),(g,n)->Objects.requireNonNull(n)+1);
                if(preview.size()<previewLimit) preview.add(card.noticeId());
            }
            String next=page.hasNext()?page.nextCursor():null;
            if(page.hasNext() && (next==null || next.equals(cursor))) throw new IllegalStateException("Non-advancing summary cursor");
            cursor=next;
        } while(cursor!=null);
        return new Snapshot(counts,preview);
    }
}

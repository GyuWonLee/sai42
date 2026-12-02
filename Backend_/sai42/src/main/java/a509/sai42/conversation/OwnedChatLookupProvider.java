package a509.sai42.conversation;

import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.recommendation.service.RecommendationListQueryService;
import a509.sai42.recommendation.dto.RecommendationFilters;
import a509.sai42.notice.saved.SavedNoticeService;
import a509.sai42.notice.preparation.PreparationService;

/** Uses owning services and their authorization, filters, ordering, and read-only projections. */
@Service
public final class OwnedChatLookupProvider implements ChatLookupProvider {
    private final MembershipQueryService members;
    private final ObjectProvider<RecommendationListQueryService> recommendations;
    private final ObjectProvider<SavedNoticeService> saved;
    private final ObjectProvider<PreparationService> preparations;
    public OwnedChatLookupProvider(MembershipQueryService members,ObjectProvider<RecommendationListQueryService> recommendations,
        ObjectProvider<SavedNoticeService> saved,ObjectProvider<PreparationService> preparations) {
        this.members=members;this.recommendations=recommendations;this.saved=saved;this.preparations=preparations;
    }
    public boolean supports(Topic topic) {return Set.of(Topic.RECOMMENDATIONS,Topic.SAVED_NOTICES,Topic.PREPARATIONS).contains(topic);}
    public Outcome lookup(UUID user,UUID company,Topic topic) {
        members.requireConnectedMember(user,company);
        switch(topic) {
            case RECOMMENDATIONS -> {
                var source=recommendations.getIfAvailable();if(source==null)return unavailable();
                var page=source.get(user,company,new RecommendationFilters(Set.of(),Set.of(),Set.of()),null,5);
                return result(page.items().stream().map(r->new Item(detailId(r),r.title())).toList(),page.hasNext());
            }
            case PREPARATIONS -> {
                var source=preparations.getIfAvailable();if(source==null)return unavailable();
                var page=source.listForChat(user,company,5);
                return result(page.items().stream().map(r->new Item(r.announcementId(),r.title(),r.status())).toList(),page.hasNext());
            }
            case SAVED_NOTICES -> {
                var source=saved.getIfAvailable();if(source==null)return unavailable();
                List<Item> found=new ArrayList<>();String cursor=null;
                // Personal saves include historical companies. Never pass those into this company chat.
                // A bounded incomplete scan is not an EMPTY result.
                for(int n=0;n<4;n++) {
                    var page=source.list(user,cursor,100);
                    for(var row:page.items()) {
                        if(!row.currentCompany()||!company.equals(row.companyId())||!row.accessible()||row.notice()==null)continue;
                        if(found.size()==5)return result(found,true);
                        found.add(new Item(row.noticeId(),row.notice().title()));
                    }
                    if(!page.hasNext())return result(found,false);
                    cursor=page.nextCursor();
                    if(cursor==null)throw new IllegalStateException("SAVED_CURSOR_MISSING");
                }
                return found.isEmpty()?new Outcome(Status.FAILED,List.of()):result(found,true);
            }
            default -> {return unavailable();}
        }
    }
    /** Chat links open the notice detail, which takes the announcement id; a card carries the application-unit id. */
    private static UUID detailId(a509.sai42.recommendation.dto.response.RecommendationCardResponse r){return r.parentNoticeId()!=null?r.parentNoticeId():r.noticeId();}
    private Outcome unavailable(){return new Outcome(Status.UNAVAILABLE,List.of());}
    private Outcome result(List<Item> items,boolean more){return new Outcome(items.isEmpty()?Status.EMPTY:Status.OK,items,more);}
}

package a509.sai42.conversation;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.ObjectProvider;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.company.document.DocumentQueryService;
import a509.sai42.notice.basic.NoticeChatQueryService;
import a509.sai42.common.exception.*;

/** Server-selected read-only tools. No model-controlled SQL, URLs, company IDs or write operations. */
@Service
public class ChatTools {
    private final MembershipQueryService members;
    private final NoticeChatQueryService notices;
    private final DocumentQueryService documents;
    private final ObjectProvider<ChatLookupProvider> lookups;
    public ChatTools(MembershipQueryService members,NoticeChatQueryService notices,DocumentQueryService documents,ObjectProvider<ChatLookupProvider> lookups) {this.members=members;this.notices=notices;this.documents=documents;this.lookups=lookups;}
    public List<Map<String,Object>> lookup(UUID user,UUID company,String question) {
        members.requireConnectedMember(user,company);
        List<Map<String,Object>> result=new ArrayList<>();
        if(question.contains("공고") && !question.contains("추천") && !question.contains("저장") && !question.contains("준비")) {
            String keyword=question.matches("[공개전체최근\\s]*(공고)[를은는\\s]*(찾아주세요|찾아줘|보여주세요|보여줘|검색해줘|검색)?[.!?\\s]*") ? "" : question.replace("공고", "").replace("검색", "").replace("찾아줘", "").replace("보여줘", "").strip();
            if(keyword.length()>80)keyword=keyword.substring(0,80);
            try {var rows=notices.search(user,keyword);result.add(Map.of("tool","NOTICE_SEARCH","status",rows.isEmpty()?"EMPTY":"OK","items",rows));}
            catch(Exception failure){result.add(Map.of("tool","NOTICE_SEARCH","status","FAILED","items",List.of()));}
        }
        if((question.contains("문서")||question.contains("자료")) && result.size()<2) {
            try {
                var page=documents.list(user,company,null,null,null,10);
                var rows=page.items().stream().map(d->Map.of("documentId",d.documentId().toString(),"uploadStatus","UPLOADED","processingStatus",d.documentStatus(),
                    "confirmationStatus",Objects.toString(d.confirmationStatus(),"NOT_AVAILABLE"),"profileApplicationStatus","NOT_CHECKED")).toList();
                result.add(Map.of("tool","DOCUMENT_STATUS","status",rows.isEmpty()?"EMPTY":"OK","items",rows));
            }catch(Exception failure){result.add(Map.of("tool","DOCUMENT_STATUS","status","FAILED","items",List.of()));}
        }
        if(question.contains("\uCD94\uCC9C"))result.add(topic(user,company,ChatLookupProvider.Topic.RECOMMENDATIONS));
        if(question.contains("\uC800\uC7A5"))result.add(topic(user,company,ChatLookupProvider.Topic.SAVED_NOTICES));
        if(question.contains("\uC900\uBE44"))result.add(topic(user,company,ChatLookupProvider.Topic.PREPARATIONS));
        return result;
    }

    public List<Map<String,Object>> lookupPublic(UUID user,UUID company,String question) {
        members.requirePublicViewer(user,company);
        if(!question.contains("공고"))return List.of();
        String keyword=question.matches("[공개전체최근\\s]*(공고)[를은는\\s]*(찾아주세요|찾아줘|보여주세요|보여줘|검색해줘|검색)?[.!?\\s]*") ? "" : question.replace("공고", "").replace("검색", "").replace("찾아줘", "").replace("보여줘", "").strip();
        if(keyword.length()>80)keyword=keyword.substring(0,80);
        try {var rows=notices.search(user,keyword);return List.of(Map.of("tool","NOTICE_SEARCH","status",rows.isEmpty()?"EMPTY":"OK","items",rows));}
        catch(Exception failure){return List.of(Map.of("tool","NOTICE_SEARCH","status","FAILED","items",List.of()));}
    }
    private Map<String,Object> topic(UUID user,UUID company,ChatLookupProvider.Topic topic) {
        var outcome=new ChatLookupProvider.Outcome(ChatLookupProvider.Status.UNAVAILABLE,List.of());
        try {
            var adapter=lookups.orderedStream().filter(p->p.supports(topic)).findFirst();
            if(adapter.isPresent())outcome=Objects.requireNonNull(adapter.get().lookup(user,company,topic));
        } catch(Exception failure) {outcome=new ChatLookupProvider.Outcome(ChatLookupProvider.Status.FAILED,List.of());}
        var rows=outcome.items().stream().map(item->{
            Map<String,Object> row=new LinkedHashMap<>();row.put("id",item.id().toString());row.put("title",item.title());
            if(item.preparationStatus()!=null)row.put("preparationStatus",item.preparationStatus());return row;
        }).toList();
        return Map.of("tool","RECOMMENDATION_PREPARATION","topic",topic.name(),"status",outcome.status().name(),"items",rows,"hasMore",outcome.hasMore());
    }
}

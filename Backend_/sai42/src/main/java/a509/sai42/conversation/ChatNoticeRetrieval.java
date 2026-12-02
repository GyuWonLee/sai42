package a509.sai42.conversation;

import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import a509.sai42.integration.ai.index.DocumentSearchApiClient;
import a509.sai42.notice.basic.NoticeChatQueryService;

@Service
final class ChatNoticeRetrieval {
    private final NoticeChatQueryService notices;
    private final ObjectProvider<DocumentSearchApiClient> clients;
    ChatNoticeRetrieval(NoticeChatQueryService notices,ObjectProvider<DocumentSearchApiClient> clients) {
        this.notices=notices;this.clients=clients;
    }
    /** Notice sections sent to the AI search, de-duplicated by whitespace-free text. The warm-up uses the same list. */
    static List<Map<String,Object>> corpus(List<Map<String,Object>> sources) {
        var unique=new LinkedHashMap<String,Map<String,Object>>();
        sources.stream().filter(s->"NOTICE_DOCUMENT".equals(s.get("sourceType"))).forEach(s->
            unique.putIfAbsent(s.get("text").toString().replaceAll("\\s+",""),s));
        return new ArrayList<>(unique.values());
    }
    List<Map<String,Object>> rank(UUID user,Map<String,Object> room,String question,List<Map<String,Object>> sources) {
        var corpus=corpus(sources);
        if(corpus.isEmpty() || !(room.get("opportunity_id") instanceof UUID notice))return ChatRetrieval.rank(question,sources);
        var client=clients.getIfAvailable();
        if(client==null)throw new DocumentSearchApiClient.Failure(503,"AI_SEARCH_NOT_CONFIGURED");
        UUID revision=(UUID)notices.latest(user,notice).get("id");
        var ids=client.noticeContexts(revision,question,corpus);
        var byId=new HashMap<String,Map<String,Object>>();corpus.forEach(s->byId.put((String)s.get("evidenceId"),s));
        var chosen=new ArrayList<Map<String,Object>>();
        for(String id:ids) {
            var source=byId.get(id);
            if(source==null || chosen.contains(source))throw new DocumentSearchApiClient.Failure(502,"AI_SEARCH_RESPONSE_INVALID");
            chosen.add(source);
        }
        var remaining=sources.stream().filter(s->!"NOTICE_DOCUMENT".equals(s.get("sourceType"))).toList();
        var ranked=new ArrayList<>(ChatRetrieval.rank(question,remaining));
        // Document-list requests reserve context for complete sections before company summaries.
        if(ChatNoticeSections.submission(question))ranked.addAll(0,chosen);
        else {int at=0;while(at<ranked.size() && Objects.toString(ranked.get(at).get("evidenceId"),"").matches("(?:analysis|performance)-summary:.*"))at++;ranked.addAll(at,chosen.subList(0,Math.min(2,chosen.size())));}
        return ranked;
    }
}

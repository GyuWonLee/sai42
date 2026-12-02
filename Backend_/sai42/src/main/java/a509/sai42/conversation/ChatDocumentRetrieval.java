package a509.sai42.conversation;

import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import a509.sai42.company.document.CompanyDocumentSearchQueryService;
import a509.sai42.company.document.CompanyDocumentSearchQueryService.Document;
import a509.sai42.company.api.CompanyDocumentIndexRecoveryRequested;
import a509.sai42.integration.ai.index.DocumentSearchApiClient;
import tools.jackson.databind.json.JsonMapper;

/** Company document portion of NOTICE chat only; PUBLIC_ONLY never queries company inputs. */
@Service
public class ChatDocumentRetrieval {
    private static final Logger log=LoggerFactory.getLogger(ChatDocumentRetrieval.class);
    private final boolean enabled;
    private final CompanyDocumentSearchQueryService documents;
    private final ObjectProvider<DocumentSearchApiClient> clients;
    private final ApplicationEventPublisher events;
    private final JsonMapper json;
    public ChatDocumentRetrieval(@Value("${sai42.document.processing.index-enabled:false}") boolean enabled,
            CompanyDocumentSearchQueryService documents,ObjectProvider<DocumentSearchApiClient> clients,
            ApplicationEventPublisher events,JsonMapper json) {
        this.enabled=enabled;this.documents=documents;this.clients=clients;this.events=events;this.json=json;
    }
    static String version(Document d) {
        return ChatPolicy.hash(d.contentVersion()+":"+d.fileHash()+":"+d.indexVersion());
    }
    public List<Map<String,Object>> search(UUID user,Map<String,Object> room,String query) {
        if(!enabled || ChatAccess.trial(room) || !"NOTICE".equals(room.get("conversation_type")))return List.of();
        UUID company=(UUID)room.get("company_id");
        var allowed=documents.allowed(user,company);
        if(allowed.isEmpty())return List.of();
        var client=clients.getIfAvailable();
        if(client==null)throw new DocumentSearchApiClient.Failure(503,"AI_SEARCH_NOT_CONFIGURED");
        List<Map<String,Object>> response;
        try {
            // Search API's bounded query is independent of the full question sent to chat.
            String searchQuery=query.substring(0,query.offsetByCodePoints(0,Math.min(2000,query.codePointCount(0,query.length()))));
            response=client.search(company,(UUID)room.get("opportunity_id"),null,searchQuery,
                allowed.stream().map(Document::id).toList());
        }catch(DocumentSearchApiClient.Failure failure) {
            if(failure.status()==410 && "RESULT_EXPIRED".equals(failure.code())
                || failure.status()==409 && "AI_INDEX_NOT_READY".equals(failure.code())) {
                try {
                    events.publishEvent(new CompanyDocumentIndexRecoveryRequested(company,allowed.stream().map(d->
                        new CompanyDocumentIndexRecoveryRequested.Target(d.id(),d.contentVersion(),d.indexVersion())).toList(),failure.code()));
                }catch(RuntimeException recoveryFailure) {
                    // Recovery is best-effort. Keep the original search error and omit document/query/error details.
                    log.warn("Company document index recovery request failed; searchCode={}",failure.code());
                }
            }
            throw failure; // No LLM call or empty-success substitution while company evidence is unavailable.
        }
        List<Map<String,Object>> result=new ArrayList<>();Set<String> ids=new HashSet<>();
        for(var row:response) {
            try {
                if(!"COMPANY_DOCUMENT".equals(row.get("sourceType")))throw new IllegalArgumentException();
                var d=allowed.stream().filter(x->x.id().toString().equals(row.get("resourceId"))).findFirst().orElseThrow();
                if(!(row.get("contentVersion") instanceof Number n) || n.longValue()!=d.contentVersion()
                    || n.doubleValue()!=d.contentVersion() || !"READY".equals(d.indexStatus()) || d.indexVersion()==null)throw new IllegalArgumentException();
                String id=(String)row.get("evidenceId"),text=(String)row.get("text"),block=(String)row.get("blockId");
                if(id==null || !id.matches("idx-[a-f0-9]{64}") || !ids.add(id) || block==null || block.length()>128
                    || text==null || text.isBlank() || text.length()>6000)throw new IllegalArgumentException();
                if(!(row.get("startOffset") instanceof Number start) || !(row.get("endOffset") instanceof Number end)
                    || start.doubleValue()!=start.longValue() || end.doubleValue()!=end.longValue()
                    || start.longValue()<0 || end.longValue()-start.longValue()!=text.codePointCount(0,text.length()))throw new IllegalArgumentException();
                if(!(row.get("location") instanceof Map<?,?>))throw new IllegalArgumentException();
                String location=json.writeValueAsString(row.get("location"));
                if(location.length()>4000 || unsafe(location))throw new IllegalArgumentException();
                String title=Objects.toString(d.title(),"");
                if(title.length()>200 || ChatPolicy.SECRET.matcher(title).find() || ChatPolicy.SECRET.matcher(text).find())continue;
                Map<String,Object> coordinates=new LinkedHashMap<>();
                ((Map<?,?>)row.get("location")).forEach((key,value)->coordinates.put((String)key,value));
                coordinates.put("blockId",block);coordinates.put("startOffset",start.longValue());coordinates.put("endOffset",end.longValue());
                result.add(Map.of("evidenceId",id,"documentId",d.id().toString(),"version",version(d),"text",text,
                    "sourceType","COMPANY_DOCUMENT","title",title,"location",coordinates));
            }catch(RuntimeException invalid){throw new DocumentSearchApiClient.Failure(502,"AI_SEARCH_RESPONSE_INVALID");}
        }
        return result;
    }
    private static boolean unsafe(String value) {
        return java.util.regex.Pattern.compile("(?i)(password|api[_-]?key|secret|token|signature|downloadUrl|signedUrl|X-Amz|https?://)").matcher(value).find();
    }
    public boolean stillAllowed(UUID user,Map<String,Object> room,List<Map<String,Object>> sources) {
        if(sources.isEmpty())return true;
        if(!enabled || ChatAccess.trial(room) || !"NOTICE".equals(room.get("conversation_type")))return false;
        var allowed=documents.allowed(user,(UUID)room.get("company_id"));
        return sources.stream().allMatch(s->allowed.stream().anyMatch(d->"READY".equals(d.indexStatus()) && d.indexVersion()!=null
            && d.id().toString().equals(s.get("documentId")) && version(d).equals(s.get("version"))));
    }
}

package a509.sai42.integration.ai.index;

import java.util.*;
import org.springframework.http.MediaType;
import org.springframework.web.client.*;
import tools.jackson.databind.json.JsonMapper;

/** Single bounded 9.5 call; no provider/GMS calls, retries or error-body logging. */
public class DocumentSearchApiClient {
    private final RestClient client, noticeClient;
    private final String token;
    private final JsonMapper json;
    public DocumentSearchApiClient(RestClient client,String token,JsonMapper json) {
        this(client,token,json,client);
    }
    public DocumentSearchApiClient(RestClient client,String token,JsonMapper json,RestClient noticeClient) {
        this.client=client;this.token=token;this.json=json;this.noticeClient=noticeClient;
    }
    public static class Failure extends RuntimeException {
        private final int status;private final String code;
        public Failure(int status,String code) {super(code);this.status=status;this.code=code;}
        public int status(){return status;}public String code(){return code;}
    }
    /** Embed notice sections ahead of the first chat question. Best effort: the caller ignores failures. */
    public void warmNoticeContexts(UUID revision,List<Map<String,Object>> sources) {
        if(token==null || token.isBlank() || sources.isEmpty() || sources.size()>2048)return;
        var candidates=sources.stream().map(s->Map.of("evidenceId",s.get("evidenceId"),"documentId",s.get("documentId"),
            "version",s.get("version"),"text",s.get("text"))).toList();
        byte[] body=json.writeValueAsBytes(Map.of("noticeVersionId",revision.toString(),"sections",candidates));
        if(body.length>28*1024*1024)return;
        noticeClient.post().uri("/internal/v1/retrieval/notice-contexts/warm").headers(h->h.setBearerAuth(token))
            .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toBodilessEntity();
    }
    /** Stateless search over the complete, current, authorized BE notice sections. No index writes or parse TTL coupling. */
    public List<String> noticeContexts(UUID revision,String query,List<Map<String,Object>> sources) {
        if(token==null || token.isBlank())throw new Failure(503,"AI_SEARCH_NOT_CONFIGURED");
        if(sources.size()>2048)throw new Failure(413,"AI_SEARCH_LIMIT");
        var candidates=sources.stream().map(s->Map.of("evidenceId",s.get("evidenceId"),"documentId",s.get("documentId"),
            "version",s.get("version"),"text",s.get("text"))).toList();
        byte[] body=json.writeValueAsBytes(Map.of("noticeVersionId",revision.toString(),"query",query,"sections",candidates,"topK",4));
        if(body.length>28*1024*1024)throw new Failure(413,"AI_SEARCH_LIMIT");
        try {
            return noticeClient.post().uri("/internal/v1/retrieval/notice-contexts").headers(h->h.setBearerAuth(token))
                .contentType(MediaType.APPLICATION_JSON).body(body).exchange((request,response)->{
                    if(response.getStatusCode().value()!=200)throw new Failure(response.getStatusCode().value(),"AI_NOTICE_SEARCH_FAILED");
                    byte[] bytes=response.getBody().readNBytes(16001);if(bytes.length>16000)throw new Failure(502,"AI_SEARCH_RESPONSE_LIMIT");
                    try {
                        var results=json.readTree(bytes).path("results");
                        if(!results.isArray() || results.size()>4)throw new IllegalArgumentException();
                        var ids=new ArrayList<String>();for(var row:results){var id=row.path("evidenceId");if(!id.isString())throw new IllegalArgumentException();ids.add(id.asString());}
                        return ids;
                    }catch(RuntimeException invalid){throw new Failure(502,"AI_SEARCH_RESPONSE_INVALID");}
                });
        }catch(Failure failure){throw failure;}
        catch(RestClientException failure){throw new Failure(503,"AI_SEARCH_TRANSPORT_ERROR");}
    }
    @SuppressWarnings("unchecked")
    public List<Map<String,Object>> search(UUID company,UUID notice,UUID noticeVersion,String query,List<UUID> documents) {
        if(documents.isEmpty())return List.of();
        if(documents.size()>64 || query.codePointCount(0,query.length())>2000)throw new Failure(413,"AI_SEARCH_LIMIT");
        if(token==null || token.isBlank())throw new Failure(503,"AI_SEARCH_NOT_CONFIGURED");
        Map<String,Object> body=new LinkedHashMap<>();
        body.put("companyId",company.toString());body.put("dataBasis","COMPANY_SHARED");body.put("query",query);
        if(notice!=null)body.put("noticeId",notice.toString());
        if(noticeVersion!=null)body.put("noticeVersionId",noticeVersion.toString());
        body.put("allowedResources",Map.of("noticeDocumentIds",List.of(),"companyDocumentIds",documents.stream().map(UUID::toString).toList()));
        body.put("topK",6);
        try {
            return client.post().uri("/internal/v1/retrieval/search").headers(h->h.setBearerAuth(token))
                .contentType(MediaType.APPLICATION_JSON).body(json.writeValueAsBytes(body)).exchange((request,response)->{
                    int status=response.getStatusCode().value();
                    byte[] bytes=response.getBody().readNBytes(128001);
                    if(bytes.length>128000)throw new Failure(502,"AI_SEARCH_RESPONSE_LIMIT");
                    if(status!=200) {
                        String code="AI_SEARCH_FAILED";
                        try {var node=json.readTree(bytes).path("error").path("code");
                            if(node.isString() && node.asString().matches("[A-Z_]{1,80}"))code=node.asString();
                        }catch(RuntimeException ignored){}
                        throw new Failure(status,code);
                    }
                    try {
                        var root=json.readTree(bytes);
                        if(!root.path("results").isArray() || root.path("results").size()>6)throw new IllegalArgumentException();
                        return (List<Map<String,Object>>)(List<?>)json.convertValue(root.path("results"),List.class);
                    }catch(RuntimeException invalid){throw new Failure(502,"AI_SEARCH_RESPONSE_INVALID");}
                });
        }catch(Failure failure){throw failure;}
        catch(RestClientException failure){throw new Failure(503,"AI_SEARCH_TRANSPORT_ERROR");}
    }
}

package a509.sai42.conversation;
import java.util.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.web.client.RestClient;
import a509.sai42.integration.ai.index.DocumentSearchApiClient;
import a509.sai42.notice.basic.NoticeChatQueryService;
import tools.jackson.databind.json.JsonMapper;

class ChatNoticeRetrievalTest {
    HttpServer server;String received;String reply;int calls;
    final JsonMapper json=new JsonMapper();UUID revision=UUID.randomUUID();
    @AfterEach void stop(){if(server!=null)server.stop(0);}
    ChatNoticeRetrieval retrieval() throws Exception {
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/internal/v1/retrieval/notice-contexts",e->{calls++;received=new String(e.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);
            byte[] body=reply.getBytes(StandardCharsets.UTF_8);e.sendResponseHeaders(200,body.length);try(var stream=e.getResponseBody()){stream.write(body);}});server.start();
        var client=new DocumentSearchApiClient(RestClient.builder().baseUrl("http://127.0.0.1:"+server.getAddress().getPort()).build(),"synthetic-notice-search-token",json);
        var beans=new StaticListableBeanFactory(Map.of("client",client));var notices=mock(NoticeChatQueryService.class);
        when(notices.latest(any(),any())).thenReturn(Map.of("id",revision));return new ChatNoticeRetrieval(notices,beans.getBeanProvider(DocumentSearchApiClient.class));
    }
    Map<String,Object> source(String id,String type,String text){return Map.of("evidenceId",id,"sourceType",type,"text",text,"documentId","doc","version","v1");}
    @SuppressWarnings("unchecked") @Test void complete_public_sections_only_cross_search_boundary_and_rank_before_company_status() throws Exception {
        reply="{\"results\":[{\"evidenceId\":\"notice-section:r\"}]}";var retrieval=retrieval();
        var record=source("notice-section:r","NOTICE_DOCUMENT","6. 제출서류\n① 합성 신청서 1부\n⑬ USB 1매");
        var company=source("performance-summary:c","COMPANY_PROFILE","private-company-data");
        var result=retrieval.rank(UUID.randomUUID(),Map.of("opportunity_id",UUID.randomUUID()),"필요한 증빙 문서는?",List.of(company,record));
        assertSame(record,result.getFirst());assertFalse(received.contains("private-company-data"));assertTrue(received.contains(revision.toString()));
        assertEquals(1,((List<?>)json.readValue(received,Map.class).get("sections")).size());assertEquals(1,calls);
    }
    @Test void unknown_and_duplicate_returned_ids_are_rejected() throws Exception {
        reply="{\"results\":[{\"evidenceId\":\"other-notice\"}]}";var retrieval=retrieval();
        var room=Map.<String,Object>of("opportunity_id",UUID.randomUUID());var corpus=List.of(source("notice-section:r","NOTICE_DOCUMENT","합성"));
        assertThrows(DocumentSearchApiClient.Failure.class,()->retrieval.rank(UUID.randomUUID(),room,"서류",corpus));
        reply="{\"results\":[{\"evidenceId\":\"notice-section:r\"},{\"evidenceId\":\"notice-section:r\"}]}";
        assertThrows(DocumentSearchApiClient.Failure.class,()->retrieval.rank(UUID.randomUUID(),room,"서류",corpus));
    }
    @Test void empty_notice_scope_never_calls_search() throws Exception {
        reply="{\"results\":[]}";var retrieval=retrieval();
        retrieval.rank(UUID.randomUUID(),Map.of(),"제출서류",List.of(source("profile:item","COMPANY_PROFILE","합성 프로필")));assertEquals(0,calls);
    }
    @Test void related_performance_keeps_records_inside_six_source_budget() throws Exception {
        reply="{\"results\":[{\"evidenceId\":\"notice-section:1\"},{\"evidenceId\":\"notice-section:2\"},{\"evidenceId\":\"notice-section:3\"},{\"evidenceId\":\"notice-section:4\"}]}";
        var retrieval=retrieval();var corpus=new ArrayList<Map<String,Object>>();
        for(int i=1;i<=4;i++)corpus.add(source("notice-section:"+i,"NOTICE_DOCUMENT","합성 공고 과업 "+i));
        corpus.add(source("performance-summary:c","COMPANY_PROFILE","실적 요약"));corpus.add(source("analysis-summary:n","COMPANY_PROFILE","분석 요약"));
        corpus.add(source("performance-record:r","COMPANY_PROFILE","합성 영상분석 개발"));
        var selected=retrieval.rank(UUID.randomUUID(),Map.of("opportunity_id",UUID.randomUUID()),"관련 실적은?",corpus).stream().limit(6).toList();
        assertTrue(selected.stream().anyMatch(s->"performance-record:r".equals(s.get("evidenceId"))));
    }
}

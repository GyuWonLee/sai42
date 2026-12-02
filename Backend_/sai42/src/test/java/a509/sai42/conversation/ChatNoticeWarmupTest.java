package a509.sai42.conversation;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.web.client.RestClient;
import a509.sai42.integration.ai.index.DocumentSearchApiClient;
import a509.sai42.notice.basic.NoticeChatQueryService;
import tools.jackson.databind.json.JsonMapper;

/** The warm-up must send the exact sections a later question sends, or the AI cache key never matches. */
class ChatNoticeWarmupTest {
    final JsonMapper json=new JsonMapper();
    final UUID revision=UUID.randomUUID(), notice=UUID.randomUUID(), user=UUID.randomUUID();
    final List<String> warmBodies=new CopyOnWriteArrayList<>(), searchBodies=new CopyOnWriteArrayList<>();
    HttpServer server;
    @AfterEach void stop(){if(server!=null)server.stop(0);}

    Map<String,Object> section(String id,String text){return Map.of("evidenceId",id,"sourceType","NOTICE_DOCUMENT","text",text,"documentId","doc","version","v1");}

    @SuppressWarnings("unchecked")
    @Test void warm_up_sends_the_same_sections_as_the_question_once_per_notice() throws Exception {
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/internal/v1/retrieval/notice-contexts/warm",e->{warmBodies.add(new String(e.getRequestBody().readAllBytes(),StandardCharsets.UTF_8));
            byte[] b="{\"sections\":2,\"pending\":2}".getBytes(StandardCharsets.UTF_8);e.sendResponseHeaders(202,b.length);try(var s=e.getResponseBody()){s.write(b);}});
        server.createContext("/internal/v1/retrieval/notice-contexts",e->{searchBodies.add(new String(e.getRequestBody().readAllBytes(),StandardCharsets.UTF_8));
            byte[] b="{\"results\":[{\"evidenceId\":\"notice-section:a\"}]}".getBytes(StandardCharsets.UTF_8);e.sendResponseHeaders(200,b.length);try(var s=e.getResponseBody()){s.write(b);}});
        server.start();
        var client=new DocumentSearchApiClient(RestClient.builder().baseUrl("http://127.0.0.1:"+server.getAddress().getPort()).build(),"synthetic-token",json);
        var beans=new StaticListableBeanFactory(Map.of("client",client));
        var notices=mock(NoticeChatQueryService.class);when(notices.latest(any(),any())).thenReturn(Map.of("id",revision));
        var sections=List.of(section("notice-section:a","6. 제출서류\n사업자등록증 1부"),section("notice-section:dup","6. 제출서류 사업자등록증 1부"),section("notice-section:b","2. 사업 개요"));
        var sources=mock(ChatSources.class);when(sources.noticeSections(user,notice)).thenReturn(sections);
        var warmup=new ChatNoticeWarmup(sources,notices,beans.getBeanProvider(DocumentSearchApiClient.class));

        warmup.request(user,notice);
        warmup.request(user,notice);
        for(int i=0;i<300 && warmBodies.isEmpty();i++)Thread.sleep(10);
        Thread.sleep(100);
        assertEquals(1,warmBodies.size(),"same notice is warmed once within the repeat window");

        var retrieval=new ChatNoticeRetrieval(notices,beans.getBeanProvider(DocumentSearchApiClient.class));
        var company=Map.<String,Object>of("evidenceId","performance-summary:c","sourceType","COMPANY_PROFILE","text","private-company-data");
        retrieval.rank(user,Map.of("opportunity_id",notice),"제출 서류는?",new ArrayList<>(List.of(company,sections.get(0),sections.get(1),sections.get(2))));
        assertEquals(1,searchBodies.size());

        var warm=json.readValue(warmBodies.getFirst(),Map.class);var search=json.readValue(searchBodies.getFirst(),Map.class);
        assertEquals(revision.toString(),warm.get("noticeVersionId"));
        assertEquals(search.get("noticeVersionId"),warm.get("noticeVersionId"));
        assertEquals(search.get("sections"),warm.get("sections"));
        assertEquals(2,((List<?>)warm.get("sections")).size(),"whitespace duplicates are dropped the same way");
        assertFalse(warmBodies.getFirst().contains("private-company-data"));
    }

    @Test void the_notice_version_decides_so_a_new_version_is_warmed_at_once() throws Exception {
        var notices=mock(NoticeChatQueryService.class);UUID v1=UUID.randomUUID(),v2=UUID.randomUUID();
        when(notices.latest(any(),any())).thenReturn(Map.of("id",v1));
        var client=mock(DocumentSearchApiClient.class);var beans=new StaticListableBeanFactory(Map.of("client",client));
        var sources=mock(ChatSources.class);when(sources.noticeSections(any(),any())).thenReturn(List.of(section("notice-section:a","합성")));
        // Open window 0 so repeated opens reach the version check; the version window stays long.
        var warmup=new ChatNoticeWarmup(sources,notices,beans.getBeanProvider(DocumentSearchApiClient.class),0,java.util.concurrent.TimeUnit.MINUTES.toMillis(10));
        warmup.request(user,notice);
        verify(client,timeout(2000).times(1)).warmNoticeContexts(eq(v1),any());
        warmup.request(user,notice);   // same version again: not re-sent
        verify(notices,timeout(2000).times(2)).latest(user,notice);
        Thread.sleep(100);
        verify(client,times(1)).warmNoticeContexts(eq(v1),any());
        when(notices.latest(any(),any())).thenReturn(Map.of("id",v2));
        warmup.request(user,notice);   // new version within the window: warmed at once
        verify(client,timeout(2000).times(1)).warmNoticeContexts(eq(v2),any());
    }

    @Test void a_notice_dropped_by_a_full_queue_is_not_blocked_for_the_repeat_window() throws Exception {
        var gate=new java.util.concurrent.CountDownLatch(1);var started=new java.util.concurrent.CountDownLatch(1);
        var notices=mock(NoticeChatQueryService.class);
        when(notices.latest(any(),any())).thenAnswer(a->{started.countDown();gate.await();return Map.of("id",revision);});
        var client=mock(DocumentSearchApiClient.class);var beans=new StaticListableBeanFactory(Map.of("client",client));
        var sources=mock(ChatSources.class);when(sources.noticeSections(any(),any())).thenReturn(List.of());
        var warmup=new ChatNoticeWarmup(sources,notices,beans.getBeanProvider(DocumentSearchApiClient.class));
        warmup.request(user,UUID.randomUUID());
        assertTrue(started.await(2,java.util.concurrent.TimeUnit.SECONDS));
        for(int i=0;i<8;i++)warmup.request(user,UUID.randomUUID());   // fills the queue of 8
        UUID dropped=UUID.randomUUID();
        warmup.request(user,dropped);                                  // rejected: queue full
        gate.countDown();
        verify(notices,timeout(3000).times(9)).latest(eq(user),any());
        warmup.request(user,dropped);                                  // retried at once, not blocked for 10 minutes
        verify(notices,timeout(3000)).latest(user,dropped);
    }

    @Test void failures_are_swallowed_and_allow_a_later_retry() throws Exception {
        var notices=mock(NoticeChatQueryService.class);when(notices.latest(any(),any())).thenThrow(new IllegalStateException("synthetic"));
        var client=mock(DocumentSearchApiClient.class);var beans=new StaticListableBeanFactory(Map.of("client",client));
        var warmup=new ChatNoticeWarmup(mock(ChatSources.class),notices,beans.getBeanProvider(DocumentSearchApiClient.class));
        warmup.request(user,notice);
        verify(notices,timeout(2000).times(1)).latest(user,notice);
        Thread.sleep(100);
        warmup.request(user,notice);
        verify(notices,timeout(2000).times(2)).latest(user,notice);
        verifyNoInteractions(client);
    }
}

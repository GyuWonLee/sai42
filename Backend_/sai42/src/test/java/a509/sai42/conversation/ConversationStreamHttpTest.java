package a509.sai42.conversation;

import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.net.URI;
import java.net.http.*;
import java.io.*;
import java.nio.file.Files;
import org.apache.catalina.startup.Tomcat;
import org.springframework.context.annotation.*;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.*;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import a509.sai42.common.security.CurrentUserArgumentResolver;
import a509.sai42.common.security.SecurityConfig;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.web.filter.DelegatingFilterProxy;
import org.apache.tomcat.util.descriptor.web.FilterDef;
import org.apache.tomcat.util.descriptor.web.FilterMap;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.exception.GlobalExceptionHandler;
import a509.sai42.common.exception.RateLimitExceededException;
import tools.jackson.databind.json.JsonMapper;

/** Real embedded Tomcat/DispatcherServlet and HTTP socket; only durable service boundary is mocked. */
class ConversationStreamHttpTest {
    static final UUID USER=UUID.randomUUID(), ROOM=UUID.randomUUID();
    Tomcat tomcat;
    AnnotationConfigWebApplicationContext context;
    ConversationService service;
    ConversationStream streams;
    ChatInformationService information;
    final CountDownLatch gate=new CountDownLatch(1);
    final AtomicInteger calls=new AtomicInteger();
    final ConcurrentHashMap<UUID,ConversationService.Claim> claims=new ConcurrentHashMap<>();
    final ConcurrentHashMap<UUID,Map<String,Object>> results=new ConcurrentHashMap<>();
    final Set<UUID> cancelled=ConcurrentHashMap.newKeySet();
    final CountDownLatch generated=new CountDownLatch(1);
    String base;

    @Configuration @EnableWebMvc @EnableWebSecurity @Import({SecurityConfig.class,GlobalExceptionHandler.class})
    @ComponentScan(basePackages="a509.sai42.common.security",useDefaultFilters=false,
        includeFilters=@ComponentScan.Filter(type=FilterType.REGEX,pattern=".*(RestAuthenticationEntryPoint|RestAccessDeniedHandler|SecurityErrorResponseWriter)"))
    static class Config implements WebMvcConfigurer {
        @Bean ConversationService service(){return mock(ConversationService.class);}
        @Bean ChatInformationService information(){return mock(ChatInformationService.class);}
        @Bean JwtDecoder decoder(){return token->Jwt.withTokenValue(token).header("alg","none").subject(USER.toString())
            .issuedAt(java.time.Instant.now()).expiresAt(java.time.Instant.now().plusSeconds(60)).build();}
        @Bean JsonMapper json(){return new JsonMapper();}
        @Bean ConversationStream streams(ConversationService s,ChatInformationService i,JsonMapper j){return new ConversationStream(s,i);}
        @Bean ConversationController controller(ConversationService s,ConversationStream c,ChatInformationService i){return new ConversationController(s,c,i);}
        @Override public void addArgumentResolvers(List<HandlerMethodArgumentResolver> list){
            list.add(new CurrentUserArgumentResolver());
        }
    }
    @BeforeEach void start() throws Exception {
        tomcat=new Tomcat();tomcat.setBaseDir(Files.createTempDirectory("chat-sse-289-").toString());
        tomcat.setPort(0);tomcat.getConnector().setProperty("address","127.0.0.1");
        var web=tomcat.addContext("",Files.createTempDirectory("chat-sse-web-289-").toString());
        context=new AnnotationConfigWebApplicationContext();context.register(Config.class);context.setServletContext(web.getServletContext());
        var servlet=Tomcat.addServlet(web,"mvc",new DispatcherServlet(context));servlet.setAsyncSupported(true);servlet.setLoadOnStartup(1);
        web.addServletMappingDecoded("/","mvc");
        var filter=new FilterDef();filter.setFilterName("security");filter.setFilter(new DelegatingFilterProxy("springSecurityFilterChain",context));filter.setAsyncSupported("true");web.addFilterDef(filter);
        var mapping=new FilterMap();mapping.setFilterName("security");mapping.addURLPattern("/*");mapping.setDispatcher("REQUEST");mapping.setDispatcher("ASYNC");mapping.setDispatcher("ERROR");web.addFilterMap(mapping);
        tomcat.start();
        service=context.getBean(ConversationService.class);streams=context.getBean(ConversationStream.class);information=context.getBean(ChatInformationService.class);
        when(information.ensure(any(),any(),any(),anyString())).thenReturn(List.of());when(information.list(any(),any())).thenReturn(List.of());
        when(service.claim(any(),any(),anyString(),any())).thenAnswer(i->{
            UUID key=i.getArgument(3);var fresh=new ConversationService.Claim(UUID.randomUUID(),UUID.randomUUID(),true,"RESERVED",Map.of(),Map.of());
            var previous=claims.putIfAbsent(key,fresh);if(previous==null)return fresh;
            return new ConversationService.Claim(previous.execution(),previous.assistant(),false,cancelled.contains(key)?"CANCELLED":"COMPLETED",Map.of(),results.getOrDefault(previous.assistant(),Map.of()));
        });
        when(service.generate(any(),any(),anyString(),any())).thenAnswer(i->{
            calls.incrementAndGet();assertTrue(gate.await(30,TimeUnit.SECONDS));
            var claim=(ConversationService.Claim)i.getArgument(3);
            if(cancelled.size()>0)throw new IllegalStateException("private-provider-marker");
            var answer=Map.<String,Object>of("text","검증된 답변","evidence",List.of(),"references",List.of(),"grounded",false);
            results.put(claim.assistant(),answer);generated.countDown();return answer;
        });
        when(service.delivery(any(),any(),any())).thenAnswer(i->results.getOrDefault(i.getArgument(2),Map.of()));
        doAnswer(i->{
            var current=service.delivery(i.getArgument(0),i.getArgument(1),i.getArgument(2));
            if(current.isEmpty())return false;
            ((ConversationDeliveryQueue)i.getArgument(3)).admit(i.getArgument(2),current,i.getArgument(4));return true;
        }).when(service).admitDelivery(any(),any(),any(),any(),any());
        when(service.executionStatus(any(),any(),any())).thenAnswer(i->!cancelled.isEmpty()?"CANCELLED":results.containsKey(i.getArgument(2))?"COMPLETED":"RESERVED");
        when(service.detail(any(),any(),any(),anyInt())).thenAnswer(i->new LinkedHashMap<>(Map.of("messages",new ArrayList<>(results.values()))));
        doAnswer(i->{cancelled.add(i.getArgument(2));return null;}).when(service).cancel(any(),any(),any());
        base="http://127.0.0.1:"+tomcat.getConnector().getLocalPort()+"/api/v1/conversations/"+ROOM;
    }
    @AfterEach void stop() throws Exception {gate.countDown();if(streams!=null)streams.close();if(tomcat!=null){tomcat.stop();tomcat.destroy();}}
    HttpResponse<InputStream> open(UUID key) throws Exception {
        var request=HttpRequest.newBuilder(URI.create(base+"/messages/stream")).header("Authorization","Bearer test-only-sse-289").timeout(java.time.Duration.ofSeconds(35))
            .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString("{\"content\":\"질문\",\"clientMessageId\":\""+key+"\"}")).build();
        return HttpClient.newHttpClient().send(request,HttpResponse.BodyHandlers.ofInputStream());
    }
    String event(BufferedReader reader) throws Exception {
        StringBuilder b=new StringBuilder();String line;
        while((line=reader.readLine())!=null){b.append(line).append("\n");if(line.isEmpty())break;}return b.toString();
    }
    BufferedReader reader(HttpResponse<InputStream> response){assertEquals(200,response.statusCode());assertEquals("no-store",response.headers().firstValue("Cache-Control").orElseThrow());return new BufferedReader(new InputStreamReader(response.body(),java.nio.charset.StandardCharsets.UTF_8));}
    @Test void pre_stream_rejections_remain_json_with_browser_sse_accept_and_do_not_generate() throws Exception {
        for(var code:List.of(CommonErrorCode.TOO_MANY_REQUESTS,CommonErrorCode.COMPANY_ACCESS_DENIED,
                CommonErrorCode.RESOURCE_NOT_FOUND,CommonErrorCode.IDEMPOTENCY_KEY_REUSED,ChatErrorCode.CHAT_TRIAL_EXHAUSTED,
                ChatErrorCode.CHAT_DAILY_LIMIT_EXCEEDED)) {
            doThrow(new BusinessException(code)).when(service).claim(any(),any(),anyString(),any());
            var response=HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(base+"/messages/stream"))
                .header("Authorization","Bearer test-only-sse-289").header("Accept","text/event-stream")
                .header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"content\":\"질문\",\"clientMessageId\":\""+UUID.randomUUID()+"\"}")).build(),HttpResponse.BodyHandlers.ofString());
            assertEquals(code.status().value(),response.statusCode(),code.code()+" "+response.body());
            assertTrue(response.headers().firstValue("Content-Type").orElse("").contains("application/json"));
            assertTrue(response.body().contains("\"code\":\""+code.code()+"\""));
            assertFalse(response.body().contains("message.started"));
            if(code==ChatErrorCode.CHAT_DAILY_LIMIT_EXCEEDED) {
                assertTrue(response.body().contains("다음 날"));assertTrue(response.body().contains("\"retryable\":false"));
            }
        }
        verify(service,never()).generate(any(),any(),anyString(),any());
        verifyNoInteractions(information);
    }
    @Test void stream_rate_limit_preserves_retry_after_and_safe_error_details() throws Exception {
        doThrow(new RateLimitExceededException(java.time.Duration.ofSeconds(7))).when(service).claim(any(),any(),anyString(),any());
        var response=HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(base+"/messages/stream"))
            .header("Authorization","Bearer test-only-sse-289").header("Accept","text/event-stream")
            .header("Content-Type","application/json")
            .POST(HttpRequest.BodyPublishers.ofString("{\"content\":\"질문\",\"clientMessageId\":\""+UUID.randomUUID()+"\"}")).build(),HttpResponse.BodyHandlers.ofString());
        assertEquals(429,response.statusCode());assertEquals("7",response.headers().firstValue("Retry-After").orElseThrow());
        assertTrue(response.body().contains("TOO_MANY_REQUESTS"));
        verify(service,never()).generate(any(),any(),anyString(),any());
    }
    @Test void access_endpoint_requires_authentication_and_preserves_quota_contract() throws Exception {
        UUID company=UUID.randomUUID();
        when(service.access(USER,company,null)).thenReturn(Map.of("available",true,"dataBasis","PUBLIC_ONLY","remainingAttempts",5,"remainingTokens",20000,"blockedReason","NONE"));
        String url=base.substring(0,base.lastIndexOf('/'))+"/access?companyId="+company;
        var client=HttpClient.newHttpClient();
        assertEquals(401,client.send(HttpRequest.newBuilder(URI.create(url)).GET().build(),HttpResponse.BodyHandlers.ofString()).statusCode());
        var response=client.send(HttpRequest.newBuilder(URI.create(url)).header("Authorization","Bearer test-only-sse-289").GET().build(),HttpResponse.BodyHandlers.ofString());
        assertEquals(200,response.statusCode());assertTrue(response.body().contains("PUBLIC_ONLY"));assertTrue(response.body().contains("remainingAttempts"));
        verify(service).access(USER,company,null);
    }
    @Test void started_arrives_before_generation_finishes_and_duplicate_does_not_regenerate() throws Exception {
        UUID key=UUID.randomUUID();var response=open(key);
        try(var r=reader(response)){
            assertTrue(event(r).contains("message.started"));assertEquals(1,gate.getCount());assertTrue(results.isEmpty());
            assertTrue(event(r).contains("message.progress"));
            try(var duplicate=reader(open(key))){String text=duplicate.lines().reduce("",(a,b)->a+b);assertTrue(text.contains("HISTORY_RECOVERY_REQUIRED"));assertTrue(text.contains("\"replayed\":true"));assertTrue(text.contains("\"status\":\"RESERVED\""));}
            gate.countDown();String tail=r.lines().reduce("",(a,b)->a+b);assertTrue(tail.contains("delta"),tail);assertTrue(tail.contains("검증된 답변"));assertTrue(tail.contains("message.completed"),tail);
        }
        try(var replay=reader(open(key))){assertTrue(replay.lines().reduce("",(a,b)->a+b).contains("message.completed"));}
        assertEquals(1,calls.get());
        var history=HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(base)).header("Authorization","Bearer test-only-sse-289").GET().build(),HttpResponse.BodyHandlers.ofString());assertEquals(200,history.statusCode());assertTrue(history.body().contains("검증된 답변"));
    }
    @Test void provider_failure_is_a_sanitized_terminal_error_without_completed() throws Exception {
        doAnswer(i->{calls.incrementAndGet();gate.await(30,TimeUnit.SECONDS);throw new IllegalStateException("private-provider-marker");}).when(service).generate(any(),any(),anyString(),any());
        doReturn("FAILED").when(service).executionStatus(any(),any(),any());
        UUID key=UUID.randomUUID();try(var r=reader(open(key))){assertTrue(event(r).contains("message.started"));gate.countDown();var text=r.lines().reduce("",(a,b)->a+b);assertTrue(text.contains("HISTORY_RECOVERY_REQUIRED"));assertTrue(text.contains("FAILED"));assertFalse(text.contains("private-provider-marker"));assertFalse(text.contains("message.completed"));}
        try(var r=reader(open(key))){r.lines().toList();}assertEquals(1,calls.get());
    }
    @Test void disconnect_keeps_one_durable_generation_for_history_recovery() throws Exception {
        UUID key=UUID.randomUUID();try(var r=reader(open(key))){assertTrue(event(r).contains("message.started"));}
        gate.countDown();assertTrue(generated.await(5,TimeUnit.SECONDS));
        try(var r=reader(open(key))){assertTrue(r.lines().reduce("",(a,b)->a+b).contains("message.completed"));}assertEquals(1,calls.get());
    }
    @Test void explicit_cancel_during_generation_never_emits_success_or_regenerates() throws Exception {
        UUID key=UUID.randomUUID();try(var r=reader(open(key))){assertTrue(event(r).contains("message.started"));
            var cancel=HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(base+"/messages/"+key+"/cancel")).header("Authorization","Bearer test-only-sse-289").POST(HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.ofString());assertEquals(200,cancel.statusCode());
            gate.countDown();var text=r.lines().reduce("",(a,b)->a+b);assertTrue(text.contains("HISTORY_RECOVERY_REQUIRED"));assertFalse(text.contains("message.completed"));}
        try(var r=reader(open(key))){r.lines().toList();}assertTrue(results.isEmpty());assertEquals(1,calls.get());
    }
    @Test void source_revoked_before_delivery_suppresses_answer_and_success() throws Exception {
        var answer=Map.<String,Object>of("text","sensitive answer","evidence",List.of(),"references",List.of());
        doReturn(answer,Map.of()).when(service).delivery(any(),any(),any());
        try(var r=reader(open(UUID.randomUUID()))){assertTrue(event(r).contains("message.started"));gate.countDown();
            var text=r.lines().reduce("",(x,y)->x+y);assertTrue(text.contains("HISTORY_RECOVERY_REQUIRED"));
            assertFalse(text.contains("sensitive answer"));assertFalse(text.contains("message.completed"));}
    }
    @Test void heartbeat_arrives_while_production_generation_is_still_blocked() throws Exception {
        try(var r=reader(open(UUID.randomUUID()))){
            assertTrue(event(r).contains("message.started"));assertTrue(event(r).contains("message.progress"));
            assertTrue(event(r).contains(":keep-alive"));assertEquals(1,gate.getCount());assertTrue(results.isEmpty());
            gate.countDown();assertTrue(r.lines().reduce("",(x,y)->x+y).contains("message.completed"));
        }
    }
    @Test void unauthenticated_stream_is_rejected_before_claim() throws Exception {
        var response=HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(base+"/messages/stream"))
            .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString("{}")).build(),HttpResponse.BodyHandlers.ofString());
        assertEquals(401,response.statusCode());verifyNoInteractions(service);
    }
    @Test void admission_limit_rejects_before_claiming_and_shutdown_rejects_new_work() throws Exception {
        var responses=new ArrayList<HttpResponse<InputStream>>();
        try {
            for(int n=0;n<4;n++){var response=open(UUID.randomUUID());responses.add(response);assertTrue(event(reader(response)).contains("message.started"));}
            var e=assertThrows(BusinessException.class,()->streams.open(USER,ROOM,"q",UUID.randomUUID()));assertEquals(CommonErrorCode.TOO_MANY_REQUESTS,e.getErrorCode());
            verify(service,times(4)).claim(any(),any(),anyString(),any());gate.countDown();streams.close();assertThrows(BusinessException.class,()->streams.open(USER,ROOM,"q",UUID.randomUUID()));
        }finally{gate.countDown();for(var response:responses)response.body().close();}
    }
}

package a509.sai42.conversation;

import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import org.springframework.web.client.RestClient;
import a509.sai42.integration.ai.index.DocumentSearchApiClient;
import tools.jackson.databind.json.JsonMapper;

class DocumentSearchApiClientTest {
    HttpServer server;DocumentSearchApiClient client;JsonMapper json=new JsonMapper();
    String response="{\"results\":[]}",auth;Map<?,?> request;int status=200;AtomicInteger calls=new AtomicInteger();
    @BeforeEach void start() throws Exception {
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/internal/v1/retrieval/search",exchange->{
            calls.incrementAndGet();auth=exchange.getRequestHeaders().getFirst("Authorization");
            request=json.readValue(exchange.getRequestBody().readAllBytes(),Map.class);
            byte[] bytes=response.getBytes(StandardCharsets.UTF_8);exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(status,bytes.length);exchange.getResponseBody().write(bytes);exchange.close();
        });server.start();
        client=new DocumentSearchApiClient(RestClient.builder().baseUrl("http://127.0.0.1:"+server.getAddress().getPort()).build(),"synthetic-key",json);
    }
    @AfterEach void stop(){server.stop(0);}
    @Test void actual_http_posts_explicit_allowlist_and_internal_auth() {
        UUID company=UUID.randomUUID(),document=UUID.randomUUID();
        assertTrue(client.search(company,null,null,"인증",List.of(document)).isEmpty());
        assertEquals("Bearer synthetic-key",auth);assertEquals(company.toString(),request.get("companyId"));
        assertEquals(Map.of("companyDocumentIds",List.of(document.toString()),"noticeDocumentIds",List.of()),request.get("allowedResources"));
        assertEquals("COMPANY_SHARED",request.get("dataBasis"));assertFalse(request.containsKey("companyProfileSnapshot"));
    }
    @Test void actual_http_preserves_410_and_409_codes() {
        for(var item:Map.of(410,"RESULT_EXPIRED",409,"AI_INDEX_NOT_READY").entrySet()) {
            status=item.getKey();response=json.writeValueAsString(Map.of("error",Map.of("code",item.getValue())));
            var failure=assertThrows(DocumentSearchApiClient.Failure.class,()->client.search(UUID.randomUUID(),null,null,"인증",List.of(UUID.randomUUID())));
            assertEquals(status,failure.status());assertEquals(item.getValue(),failure.code());
        }
        assertEquals(2,calls.get());
    }
    @Test void no_request_for_empty_allowlist_or_missing_token() {
        client.search(UUID.randomUUID(),null,null,"인증",List.of());
        var missing=new DocumentSearchApiClient(RestClient.create(),"",json);
        assertThrows(DocumentSearchApiClient.Failure.class,()->missing.search(UUID.randomUUID(),null,null,"인증",List.of(UUID.randomUUID())));
        assertEquals(0,calls.get());
    }
    @Test void malformed_and_oversized_responses_are_rejected() {
        for(String body:List.of("{}","{\"results\":{}}","x".repeat(128001))) {
            response=body;assertThrows(DocumentSearchApiClient.Failure.class,()->client.search(UUID.randomUUID(),null,null,"인증",List.of(UUID.randomUUID())));
        }
    }
}

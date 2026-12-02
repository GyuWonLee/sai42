package a509.sai42.conversation;

import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import tools.jackson.databind.json.JsonMapper;

class PythonChatProviderTest {
    HttpServer server;
    String received;
    @AfterEach void close(){if(server!=null)server.stop(0);}
    PythonChatProvider provider(int status,String body) throws Exception {
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/answer",exchange->{
            received=new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);
            byte[] bytes=body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status,bytes.length);
            try(var output=exchange.getResponseBody()){output.write(bytes);}
        });server.start();
        return new PythonChatProvider("http://127.0.0.1:"+server.getAddress().getPort()+"/answer","test-only-internal-key-186-abcdef",new JsonMapper());
    }
    @Test void accepts_bounded_json_from_internal_service() throws Exception {
        assertEquals("ok",provider(200,"{\"text\":\"ok\"}").answer("q","GENERAL",List.of(),List.of()).get("text"));
    }
    @Test void rejects_oversize_body_before_deserialization() throws Exception {
        assertThrows(IllegalStateException.class,()->provider(200,"x".repeat(64001)).answer("q","GENERAL",List.of(),List.of()));
    }
    @Test void rejects_error_without_exposing_provider_body() throws Exception {
        var p=provider(500,"private-error-body-marker");
        var e=assertThrows(IllegalStateException.class,()->p.answer("q","GENERAL",List.of(),List.of()));
        assertFalse(e.toString().contains("private-error-body-marker"));assertNull(e.getCause());
    }
    @Test void definite_rejection_keeps_status_and_code_only() throws Exception {
        var p=provider(422,"{\"code\":\"CONTENT_RESTRICTED\",\"detail\":\"private-error-body-marker\"}");
        var e=assertThrows(ChatProviderRejected.class,()->p.answer("q","GENERAL",List.of(),List.of()));
        assertEquals("AI_422_CONTENT_RESTRICTED",e.reason());
        assertFalse(e.toString().contains("private-error-body-marker"));
        assertEquals("AI_422_CONTENT_RESTRICTED",ChatTiming.reason(e));
    }
    @Test void rejection_with_unreadable_body_uses_unspecified_code() throws Exception {
        var p=provider(413,"not-json private-error-body-marker");
        var e=assertThrows(ChatProviderRejected.class,()->p.answer("q","GENERAL",List.of(),List.of()));
        assertEquals("AI_413_UNSPECIFIED",e.reason());
    }
    @Test void failure_reason_keeps_only_code_like_messages() {
        assertEquals("IllegalArgumentException:INVALID_EVIDENCE",ChatTiming.reason(new IllegalArgumentException("INVALID_EVIDENCE")));
        assertEquals("IllegalStateException",ChatTiming.reason(new IllegalStateException("private text marker")));
    }
    @Test void public_trial_budget_crosses_internal_http_boundary() throws Exception {
        var p=provider(200,"{\"text\":\"ok\"}");
        assertEquals("ok",p.answerTrial("q","GENERAL",List.of(),List.of(),List.of(),12000).get("text"));
        var payload=new JsonMapper().readTree(received);
        assertEquals("PUBLIC_TRIAL",payload.path("accessMode").asText());
        assertEquals(12000,payload.path("tokenBudget").asInt());
    }

}

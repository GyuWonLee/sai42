package a509.sai42.conversation;

import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import tools.jackson.databind.json.JsonMapper;

/** Real PostgreSQL -> Java HTTP -> Python parser -> synthetic provider wire. No GMS. */
class ChatResponsePythonIntegrationTest {
    static Process python;
    static int port;
    static Path log;
    @BeforeAll static void start() throws Exception {
        String executable=System.getenv("CHAT_TEST_AI_PYTHON");
        Assumptions.assumeTrue(executable!=null,"Explicit local Python needed; no dependency installation from tests");
        ConversationPersistenceTest.database();
        try(var socket=new ServerSocket(0,0,InetAddress.getLoopbackAddress())) {port=socket.getLocalPort();}
        log=Files.createTempFile("chat-response-contract-",".log");
        var command=new ProcessBuilder(executable,"-m","uvicorn","notice_ai.chat.response_contract_fixture:app","--host","127.0.0.1","--port",String.valueOf(port),"--no-access-log","--log-level","warning");
        command.environment().put("PYTHONPATH",Path.of("../../ai-lab").toAbsolutePath().normalize().toString());
        command.environment().put("CHAT_PAID_ENABLED","false");
        command.redirectErrorStream(true);command.redirectOutput(log.toFile());python=command.start();
        var client=HttpClient.newHttpClient();
        for(int attempt=0;attempt<80;attempt++) {
            if(!python.isAlive())throw new IllegalStateException("Synthetic Python exited");
            try {if(client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/internal/chat/ready")).header("Authorization","Bearer synthetic-chat-response-contract-only").build(),HttpResponse.BodyHandlers.discarding()).statusCode()==200)return;}
            catch(Exception pending) {Thread.sleep(100);}
        }
        throw new IllegalStateException("Synthetic Python not ready");
    }
    @AfterAll static void stop() throws Exception {if(python!=null){python.destroy();if(!python.waitFor(10,java.util.concurrent.TimeUnit.SECONDS))python.destroyForcibly();}}
    ConversationService service(ConversationPersistenceTest f) {
        var tools=org.mockito.Mockito.mock(ChatTools.class);
        org.mockito.Mockito.when(tools.lookup(org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.anyString())).thenReturn(List.of());
        return new ConversationService(f.db,f.members,f.sources,new PythonChatProvider("http://127.0.0.1:"+port+"/internal/chat/answer","synthetic-chat-response-contract-only",new JsonMapper()),new JsonMapper(),new DataSourceTransactionManager(f.data),tools,100000,500000);
    }
    @Test void json_mode_answer_is_saved_delivered_and_replayed_without_resending() {
        var f=new ConversationPersistenceTest();f.setup();var service=service(f);UUID key=UUID.randomUUID();
        String question="추천 공고와 자료 보관함은 어디서 확인하나요?";
        var claim=service.claim(f.user,f.conversation,question,key);
        var result=service.generate(f.user,f.conversation,question,claim);
        assertTrue(result.get("text").toString().contains("자료함"));
        assertEquals("COMPLETED",service.executionStatus(f.user,f.conversation,claim.assistant()));
        assertEquals(result.get("text"),service.delivery(f.user,f.conversation,claim.assistant()).get("text"));
        var replay=service.claim(f.user,f.conversation,question,key);assertFalse(replay.created());assertEquals(result.get("text"),replay.result().get("text"));
        assertEquals(100L,f.db.sql("SELECT charged_units FROM ai_chat_executions WHERE id=:id").param("id",claim.execution()).query(Long.class).single());
        assertEquals(1L,f.db.sql("SELECT COUNT(*) FROM ai_chat_executions WHERE conversation_id=:id").param("id",f.conversation).query(Long.class).single());
    }
    @Test void malformed_output_keeps_unknown_reservation_and_only_logs_safe_category() throws Exception {
        assertSafeFailure("합성 형식 오류","PROVIDER_OUTPUT_JSON_INVALID");
    }
    @Test void invalid_evidence_is_not_restored_or_automatically_retried() throws Exception {
        assertSafeFailure("합성 근거 오류","INVALID_EVIDENCE");
    }
    void assertSafeFailure(String question,String category) throws Exception {
        var f=new ConversationPersistenceTest();f.setup();var service=service(f);UUID key=UUID.randomUUID();
        var claim=service.claim(f.user,f.conversation,question,key);
        assertThrows(a509.sai42.common.exception.BusinessException.class,()->service.generate(f.user,f.conversation,question,claim));
        assertEquals("UNKNOWN",service.executionStatus(f.user,f.conversation,claim.assistant()));
        assertEquals(25000L,f.db.sql("SELECT reservation_units FROM ai_chat_executions WHERE id=:id").param("id",claim.execution()).query(Long.class).single());
        assertNull(f.db.sql("SELECT charged_units FROM ai_chat_executions WHERE id=:id").param("id",claim.execution()).query().singleRow().get("charged_units"));
        assertFalse(service.claim(f.user,f.conversation,question,key).created());
        String logs=Files.readString(log);assertTrue(logs.contains("category="+category));
        assertFalse(logs.contains("synthetic-private-marker"));assertFalse(logs.contains("private-invalid-id"));
    }
}

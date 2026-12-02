package a509.sai42.conversation;

import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import a509.sai42.company.api.*;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.exception.*;
import tools.jackson.databind.json.JsonMapper;

/** Actual PostgreSQL -> Java provider -> loopback FastAPI -> synthetic provider; no GMS. */
class ChatTrialPythonIntegrationTest {
    static Process python;
    static int port;
    @BeforeAll static void start() throws Exception {
        String executable=System.getenv("CHAT_TEST_AI_PYTHON");
        Assumptions.assumeTrue(executable!=null,"Explicit local Python needed; never install dependencies from a test");
        ConversationPersistenceTest.database();
        try(var socket=new ServerSocket(0,0,InetAddress.getLoopbackAddress())) {port=socket.getLocalPort();}
        var command=new ProcessBuilder(executable,"-m","uvicorn","notice_ai.chat.test_loopback_server:app","--host","127.0.0.1","--port",String.valueOf(port),"--no-access-log","--log-level","warning");
        command.environment().put("PYTHONPATH",Path.of("../../ai-lab").toAbsolutePath().normalize().toString());
        command.environment().put("CHAT_PAID_ENABLED","false");
        command.redirectErrorStream(true);command.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        python=command.start();
        var client=HttpClient.newHttpClient();
        for(int attempt=0;attempt<80;attempt++) {
            if(!python.isAlive())throw new IllegalStateException("Synthetic Python exited");
            try {if(client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/internal/chat/ready")).header("Authorization","Bearer synthetic-chat-326-loopback-only").build(),HttpResponse.BodyHandlers.discarding()).statusCode()==200)return;}
            catch(Exception pending) {Thread.sleep(100);}
        }
        throw new IllegalStateException("Synthetic Python not ready");
    }
    @AfterAll static void stop() throws Exception {if(python!=null){python.destroy();if(!python.waitFor(10,java.util.concurrent.TimeUnit.SECONDS))python.destroyForcibly();}}
    @Test void real_http_public_trial_is_saved_and_charged_once() {
        var f=new ConversationPersistenceTest();f.setup();
        when(f.members.requireConnectedMember(f.user,f.company)).thenThrow(new BusinessException(CommonErrorCode.AFFILIATION_VERIFICATION_REQUIRED));
        when(f.members.requirePublicViewer(f.user,f.company)).thenReturn(new PublicViewerAccess(f.user,f.company,CompanyRole.ADMIN_CANDIDATE,DataBasis.PUBLIC_ONLY));
        var tools=mock(ChatTools.class);when(tools.lookupPublic(any(),any(),any())).thenReturn(List.of());
        var service=new ConversationService(f.db,f.members,f.sources,new PythonChatProvider("http://127.0.0.1:"+port+"/internal/chat/answer","synthetic-chat-326-loopback-only",new JsonMapper()),new JsonMapper(),new DataSourceTransactionManager(f.data),tools,100000,500000);
        UUID room=(UUID)service.create(f.user,f.company,"GENERAL",null).get("conversationId"), key=UUID.randomUUID();
        var claim=service.claim(f.user,room,"공개 공고를 알려주세요",key);
        assertEquals("공개 자료를 확인해 주세요.",service.generate(f.user,room,"공개 공고를 알려주세요",claim).get("text"));
        assertEquals("COMPLETED",service.executionStatus(f.user,room,claim.assistant()));
        assertEquals(19900L,service.access(f.user,f.company,room).get("remainingTokens"));
        assertEquals(4,service.access(f.user,f.company,room).get("remainingAttempts"));
        assertFalse(service.claim(f.user,room,"공개 공고를 알려주세요",key).created());
        assertEquals(2,((List<?>)service.detail(f.user,room).get("messages")).size());
    }
}

package a509.sai42.analysis.llm.client;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.llm.api.ChatCompletionGateway.ChatRequest;
import a509.sai42.analysis.llm.config.LlmAssessmentProperties;
import a509.sai42.analysis.llm.persistence.LedgerCallAdapter;
import a509.sai42.analysis.llm.persistence.LlmLedgerCommands;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;
class GmsChatCompletionClientTest {
    @ParameterizedTest
    @EnumSource(value=AssessmentFailure.Stage.class, names={"CLASSIFICATION","SCORING"})
    void recordedChatHoldsUnknownAndRejectsFailedPreparationAndStaleReception(AssessmentFailure.Stage stage) {
        var request = new ChatRequest(stage,UUID.randomUUID(),"gpt-test","rules","fixture","response-v1",256);
        var mapper = new JsonMapper();
        var registration = mapper.createObjectNode().put("stage",stage.name());
        var row = mapper.createObjectNode().put("stage",stage.name()).put("transport_status","UNKNOWN");
        var commands = mock(LlmLedgerCommands.class);
        var attempt = new LlmLedgerCommands.Attempt(request.requestId(),1);
        var claim = new LlmLedgerCommands.Claim(attempt,UUID.randomUUID(),1);
        UUID rowId = UUID.randomUUID();
        when(commands.registerCall(attempt,registration)).thenReturn(rowId);
        when(commands.readCall(rowId,attempt)).thenReturn(row);
        when(commands.claim(attempt,"worker",30)).thenReturn(claim);
        var ledger = new LedgerCallAdapter(commands,1024);
        var validator = new java.util.concurrent.atomic.AtomicInteger();
        Runnable call = () -> client.completeRecorded(request,ledger,attempt,registration,"worker",30,completion -> {
            validator.incrementAndGet();
            return new LedgerCallAdapter.Validated<>(completion.text(),LlmLedgerCommands.ValidationStatus.VALIDATED,
                mapper.createObjectNode(),completion.text(),null);
        });

        assertEquals(AssessmentFailure.Kind.PLAN_NOT_READY,assertThrows(AssessmentFailure.class,call::run).kind());
        verify(commands,never()).claim(any(),any(),anyInt());
        row.put("transport_status","PREPARED");
        doThrow(new IllegalStateException("preparation commit failed")).doNothing().when(commands).prepareSend(eq(claim),any());
        assertThrows(AssessmentFailure.class,call::run);
        server.verify();
        server.expect(requestTo("https://gms.test/v1/chat/completions"))
            .andRespond(withSuccess(success("stop","\"{}\""),MediaType.APPLICATION_JSON));
        doThrow(new IllegalStateException("stale claim")).when(commands).receive(eq(claim),any(),eq(true),anyLong());
        assertThrows(AssessmentFailure.class,call::run);
        assertEquals(0,validator.get());
        verify(commands,never()).validate(any(),any(),any(),any(),any());
        verifyNoInteractions(wire);
        server.verify();

        server.reset();
        server.expect(requestTo("https://gms.test/v1/chat/completions"))
            .andRespond(withSuccess(success("stop","\"{}\""),MediaType.APPLICATION_JSON));
        doNothing().when(commands).receive(eq(claim),any(),eq(true),anyLong());
        clearInvocations(commands);
        call.run();
        var order = inOrder(commands);
        order.verify(commands).prepareSend(eq(claim),any());
        order.verify(commands).receive(eq(claim),any(),eq(true),anyLong());
        order.verify(commands).validate(eq(claim),eq(LlmLedgerCommands.ValidationStatus.VALIDATED),any(),eq("{}"),isNull());
        assertEquals(1,validator.get());
        server.verify();
    }
    /** 9.6 후처리 복구 설계 §2-5(11-11): 같은 고정 시도가 검증까지 끝났으면 재실행에서 다시 보내지 않고 보관 응답을 다시 검증만 한다. */
    @ParameterizedTest
    @EnumSource(value=AssessmentFailure.Stage.class, names={"CLASSIFICATION","SCORING"})
    void validatedStoredResponseIsReusedWithoutSendingAgain(AssessmentFailure.Stage stage) {
        var request = new ChatRequest(stage,UUID.randomUUID(),"gpt-test","rules","fixture","response-v1",256);
        var mapper = new JsonMapper();
        String analysis = UUID.randomUUID().toString();
        var registration = mapper.createObjectNode().put("stage",stage.name()).put("analysisId",analysis)
            .put("inputChecksum","c".repeat(64)).put("manifestChecksum","d".repeat(64));
        var body = new GmsRequestMapper().map(request);
        String raw = success("stop","\"{}\"");
        var row = mapper.createObjectNode().put("stage",stage.name()).put("analysis_id",analysis).put("input_checksum","c".repeat(64))
            .put("manifest_checksum","d".repeat(64)).put("transport_status","RECEIVED").put("response_capture_complete",true)
            .put("validation_status","VALIDATED").put("request_sha256",body.sha256()).put("response_envelope",raw);
        var commands = mock(LlmLedgerCommands.class);
        var attempt = new LlmLedgerCommands.Attempt(request.requestId(),1);
        UUID rowId = UUID.randomUUID();
        when(commands.findCallRowId(attempt)).thenReturn(java.util.Optional.of(rowId));
        when(commands.readCall(rowId,attempt)).thenReturn(row);
        var ledger = new LedgerCallAdapter(commands,1024);
        var seen = new java.util.ArrayList<String>();
        java.util.function.Supplier<String> call = () -> client.completeRecorded(request,ledger,attempt,registration,"worker",30,completion -> {
            seen.add(completion.text());
            return new LedgerCallAdapter.Validated<>(completion.text(),LlmLedgerCommands.ValidationStatus.VALIDATED,mapper.createObjectNode(),completion.text(),null);
        });
        assertEquals("{}",call.get());
        assertEquals(java.util.List.of("{}"),seen);
        verify(commands,never()).claim(any(),any(),anyInt());
        verify(commands,never()).registerCall(any(),any());
        verify(commands,never()).validate(any(),any(),any(),any(),any());
        verifyNoInteractions(wire);
        server.verify();

        // 보관 결과가 다른 고정 요청(입력 체크섬)이거나 지금 요청 바이트와 다르면 받지 않는다
        row.put("input_checksum","0".repeat(64));
        assertTrue(assertThrows(AssessmentFailure.class,call::get).getMessage().contains("different fixed request"));
        row.put("input_checksum","c".repeat(64)).put("request_sha256","0".repeat(64));
        assertTrue(assertThrows(AssessmentFailure.class,call::get).getMessage().contains("another request body"));
        // 다시 검증했더니 통과하지 않으면(규칙이 바뀜) 쓰지 않는다
        row.put("request_sha256",body.sha256());
        java.util.function.Supplier<String> stricter = () -> client.completeRecorded(request,ledger,attempt,registration,"worker",30,completion ->
            new LedgerCallAdapter.Validated<>(null,LlmLedgerCommands.ValidationStatus.REJECTED,null,completion.text(),"VALIDATION"));
        assertTrue(assertThrows(AssessmentFailure.class,stricter::get).getMessage().contains("no longer validates"));
        verify(commands,never()).validate(any(),any(),any(),any(),any());
        server.verify();
    }
    @Test void directHttpClientInsideTransactionStopsBeforeWireAndNetwork() {
        org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThrows(AssessmentFailure.class,()->client.complete(request("private data")));
            org.mockito.Mockito.verifyNoInteractions(wire);server.verify();
        } finally { org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(false); }
    }
    @Test void malformedModelContentIsJournaledBeforeDomainParserRejectsIt() {
        var large=new LlmAssessmentProperties(true,properties.baseUrl(),properties.path(),properties.apiKey(),properties.model(),properties.timeout(),256,120000,20,20,"GMS");
        var gateway=new GmsChatCompletionClient(builder.baseUrl(large.baseUrl()).build(),large,wire);
        var provider=new a509.sai42.analysis.llm.application.LlmClassificationProvider(gateway,
            new a509.sai42.analysis.llm.application.ClassificationPromptFactory(new a509.sai42.analysis.llm.config.AssessmentPromptRegistry()),
            new a509.sai42.analysis.llm.application.ClassificationResponseParser(),a509.sai42.analysis.llm.application.LlmProviderSettings.of(large));
        var input=a509.sai42.analysis.llm.AssessmentFixtures.seed();String raw=success("stop","\"not-json-private-content\"");
        server.expect(requestTo("https://gms.test/v1/chat/completions")).andRespond(withSuccess(raw,MediaType.APPLICATION_JSON));
        var failure=assertThrows(AssessmentFailure.class,()->provider.classify(input));
        org.mockito.Mockito.verify(wire).received(input.classificationRequestId(),200,raw);
        assertFalse(failure.toString().contains("not-json-private-content"));server.verify();
    }
    /** 리다이렉트를 따르지 않아 3xx가 그대로 오면, 본문이 정상 완료 형태여도 원문만 보관하고 거절한다. */
    @Test void nonOkStatusWithWellFormedBodyIsJournaledThenRejected() {
        for (HttpStatus status : new HttpStatus[] {HttpStatus.TEMPORARY_REDIRECT, HttpStatus.PERMANENT_REDIRECT, HttpStatus.ACCEPTED}) {
            server.reset();
            var id=UUID.randomUUID();var req=new ChatRequest(AssessmentFailure.Stage.SCORING,id,"gpt-test","rules","fixture","scoring-response-v1",256);
            String raw=success("stop","\"{}\"");
            server.expect(requestTo("https://gms.test/v1/chat/completions"))
                .andRespond(withStatus(status).contentType(MediaType.APPLICATION_JSON).body(raw));
            var failure=assertThrows(AssessmentFailure.class,()->client.complete(req));
            assertEquals(GmsChatCompletionClient.kind(status.value()),failure.kind());
            org.mockito.Mockito.verify(wire).received(id,status.value(),raw);
            server.verify();
        }
    }
    @Test void recordsExactBodyAndEnvelopeBeforeParsingWithoutCredentials() {
        var id=UUID.randomUUID();var req=new ChatRequest(AssessmentFailure.Stage.SCORING,id,"gpt-test","rules","private evidence","scoring-response-v1",256);
        String raw=success("stop","\"{}\"");
        server.expect(requestTo("https://gms.test/v1/chat/completions")).andRespond(withSuccess(raw,MediaType.APPLICATION_JSON));
        var completion=client.complete(req);
        var order=org.mockito.Mockito.inOrder(wire);
        order.verify(wire).beforeSend(org.mockito.ArgumentMatchers.eq(id),org.mockito.ArgumentMatchers.eq(completion.wire().exactRequest()),org.mockito.ArgumentMatchers.eq(completion.requestSha256()));
        order.verify(wire).received(id,200,raw);
        assertFalse(completion.wire().exactRequest().contains("secret-key"));
        assertFalse(completion.toString().contains("private evidence"));
        assertFalse(completion.wire().toString().contains("private evidence"));
        assertEquals(raw,completion.wire().providerEnvelope());server.verify();
    }
    @Test void malformedAndNonSuccessBodiesReachPrivateStore() {
        var req=request("x");
        server.expect(requestTo("https://gms.test/v1/chat/completions")).andRespond(withSuccess("broken private body",MediaType.APPLICATION_JSON));
        var rejected=request("y");
        server.expect(requestTo("https://gms.test/v1/chat/completions")).andRespond(withStatus(HttpStatus.BAD_REQUEST).body("private error"));
        var failure=assertThrows(AssessmentFailure.class,()->client.complete(req));
        org.mockito.Mockito.verify(wire).received(req.requestId(),200,"broken private body");
        assertFalse(failure.toString().contains("private body"));
        assertThrows(AssessmentFailure.class,()->client.complete(rejected));
        org.mockito.Mockito.verify(wire).received(rejected.requestId(),400,"private error");server.verify();
    }
    @Test void wireFailureBeforeSendPreventsHttpAndDoesNotLeakStoreError() {
        org.mockito.Mockito.doThrow(new IllegalStateException("secret path")).when(wire).beforeSend(org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.any());
        var failure=assertThrows(AssessmentFailure.class,()->client.complete(request("x")));
        assertFalse(failure.toString().contains("secret path"));server.verify();
    }
    @Test void wireFailureAfterReceiveDoesNotRetry() {
        server.expect(requestTo("https://gms.test/v1/chat/completions")).andRespond(withSuccess(success("stop","\"{}\""),MediaType.APPLICATION_JSON));
        org.mockito.Mockito.doThrow(new IllegalStateException("private response")).when(wire).received(org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.anyInt(),org.mockito.ArgumentMatchers.any());
        assertThrows(AssessmentFailure.class,()->client.complete(request("x")));server.verify();
    }
    @Test void retainsInvalidUtf8BeforeRejectingIt() {
        var req = request("x");
        byte[] raw = {(byte) 0xc3, 0x28};
        server.expect(requestTo("https://gms.test/v1/chat/completions")).andRespond(withSuccess(raw,MediaType.APPLICATION_JSON));
        org.mockito.Mockito.doNothing().when(wire).receivedBytes(req.requestId(), 200, raw);
        assertEquals(AssessmentFailure.Kind.MALFORMED, assertThrows(AssessmentFailure.class, () -> client.complete(req)).kind());
        org.mockito.Mockito.verify(wire).receivedBytes(req.requestId(), 200, raw);
        server.verify();
    }
    @Test void absentModelOrTerminationIsNotReplacedByConfiguredModel() {
        server.expect(requestTo("https://gms.test/v1/chat/completions")).andRespond(withSuccess("{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"{}\"}}]}",MediaType.APPLICATION_JSON));
        assertEquals(AssessmentFailure.Kind.MALFORMED,assertThrows(AssessmentFailure.class,()->client.complete(request("x"))).kind());server.verify();
    }
    RestClient.Builder builder=RestClient.builder(); MockRestServiceServer server=MockRestServiceServer.bindTo(builder).build();
    LlmAssessmentProperties properties=new LlmAssessmentProperties(true,"https://gms.test","/v1/chat/completions","secret-key","gpt-test",Duration.ofSeconds(5),256,500,20,20,"GMS");
    a509.sai42.analysis.llm.persistence.AssessmentWireStore wire=org.mockito.Mockito.mock(a509.sai42.analysis.llm.persistence.AssessmentWireStore.class,org.mockito.Mockito.CALLS_REAL_METHODS);
    GmsChatCompletionClient client=new GmsChatCompletionClient(builder.baseUrl(properties.baseUrl()).build(),properties,wire);
    ChatRequest request(String user) { return new ChatRequest(AssessmentFailure.Stage.CLASSIFICATION,UUID.randomUUID(),"gpt-test","system rules",user,"classification-response-v1",256); }
    String success(String finish,String content) {
        return "{\"id\":\"chatcmpl-1\",\"model\":\"gpt-test-2026\",\"choices\":[{\"finish_reason\":\""+finish+"\",\"message\":{\"role\":\"assistant\",\"content\":"+content+"}}],\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":3}}";
    }
    @Test void sendsOneJsonObjectRequestWithBearerAuthAndReturnsExactBodyHash() {
        server.expect(requestTo("https://gms.test/v1/chat/completions")).andExpect(method(HttpMethod.POST))
            .andExpect(header("Authorization","Bearer secret-key")).andExpect(content().contentType(MediaType.APPLICATION_JSON))
            .andExpect(jsonPath("$.model").value("gpt-test")).andExpect(jsonPath("$.temperature").doesNotExist()).andExpect(jsonPath("$.max_completion_tokens").value(256)).andExpect(jsonPath("$.max_tokens").doesNotExist())
            .andExpect(jsonPath("$.response_format.type").value("json_object")).andExpect(jsonPath("$.messages[1].content").value("### DATA\n{}"))
            // 2·3단계 요청도 공급자 쪽 저장을 요청하지 않는다(11-10 운영 점검)
            .andExpect(jsonPath("$.store").value(false))
            .andRespond(withSuccess(success("stop","\"{\\\"ok\\\":true}\""),MediaType.APPLICATION_JSON));
        var completion=client.complete(request("### DATA\n{}"));
        assertEquals("{\"ok\":true}",completion.text()); assertEquals("gpt-test-2026",completion.modelVersion()); assertEquals(12,completion.promptTokens());
        assertTrue(completion.requestSha256().matches("[0-9a-f]{64}")); assertEquals("chatcmpl-1",completion.providerRequestId()); server.verify();
    }
    @Test void truncationRefusalAndEmptyContentAreFailuresNotAnswers() {
        server.expect(requestTo("https://gms.test/v1/chat/completions")).andRespond(withSuccess(success("length","\"partial\""),MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://gms.test/v1/chat/completions")).andRespond(withSuccess(success("content_filter","null"),MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://gms.test/v1/chat/completions")).andRespond(withSuccess("{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{}}]}",MediaType.APPLICATION_JSON));
        assertEquals(AssessmentFailure.Kind.TRUNCATED,assertThrows(AssessmentFailure.class,()->client.complete(request("x"))).kind());
        assertEquals(AssessmentFailure.Kind.REFUSED,assertThrows(AssessmentFailure.class,()->client.complete(request("x"))).kind());
        assertEquals(AssessmentFailure.Kind.MALFORMED,assertThrows(AssessmentFailure.class,()->client.complete(request("x"))).kind());
        server.verify();
    }
    @Test void httpStatusesMapToSafeKindsWithoutRetry() {
        server.expect(requestTo("https://gms.test/v1/chat/completions")).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).body("{\"error\":\"secret details\"}"));
        server.expect(requestTo("https://gms.test/v1/chat/completions")).andRespond(withServerError());
        server.expect(requestTo("https://gms.test/v1/chat/completions")).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        server.expect(requestTo("https://gms.test/v1/chat/completions")).andRespond(withStatus(HttpStatus.UNAUTHORIZED));
        var limited=assertThrows(AssessmentFailure.class,()->client.complete(request("x")));
        assertEquals(AssessmentFailure.Kind.RATE_LIMITED,limited.kind()); assertFalse(limited.getMessage().contains("secret"));
        assertEquals(AssessmentFailure.Kind.TRANSPORT,assertThrows(AssessmentFailure.class,()->client.complete(request("x"))).kind());
        assertEquals(AssessmentFailure.Kind.PROVIDER_UNAVAILABLE,assertThrows(AssessmentFailure.class,()->client.complete(request("x"))).kind());
        assertEquals(AssessmentFailure.Kind.PROVIDER_REJECTED,assertThrows(AssessmentFailure.class,()->client.complete(request("x"))).kind());
        server.verify();
    }
    @Test void oversizedPromptIsRejectedBeforeAnyHttpCall() {
        assertEquals(AssessmentFailure.Kind.BUDGET,assertThrows(AssessmentFailure.class,()->client.complete(request("x".repeat(600)))).kind());
        server.verify();
    }
    @Test void enabledPropertiesRequireEndpointCredentialAndModel() {
        assertThrows(IllegalStateException.class,()->new LlmAssessmentProperties(true,"","/p","k","m",null,0,0,0,0,null));
        var defaults=new LlmAssessmentProperties(false,null,null,null,null,null,0,0,0,0,null);
        assertEquals("/v1/chat/completions",defaults.path()); assertEquals(Duration.ofSeconds(60),defaults.timeout()); assertEquals("GMS",defaults.provider());
    }
}

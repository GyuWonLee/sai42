package a509.sai42.analysis.llm.application;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import a509.sai42.analysis.llm.api.AssessmentFailure.Stage;
import a509.sai42.analysis.llm.persistence.LedgerCallAdapter;
import a509.sai42.analysis.llm.persistence.LlmLedgerCommands;
import a509.sai42.common.idempotency.RequestHasher;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

class LedgerCallAdapterTest {
    private final LlmLedgerCommands commands = mock(LlmLedgerCommands.class);
    private final LlmLedgerCommands.Attempt attempt = new LlmLedgerCommands.Attempt(UUID.randomUUID(), 1);
    private final LlmLedgerCommands.Claim claim = new LlmLedgerCommands.Claim(attempt, UUID.randomUUID(), 1);
    private final JsonMapper json = new JsonMapper();

    @Test void prepareFailurePreventsTransport() throws Exception {
        when(commands.claim(attempt, "worker", 30)).thenReturn(claim);
        var datasource = mock(javax.sql.DataSource.class);
        var connection = mock(java.sql.Connection.class);
        var statement = mock(java.sql.PreparedStatement.class);
        when(datasource.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.execute()).thenThrow(new java.sql.SQLException("autocommit failed"));
        var jdbcCommands = new LlmLedgerCommands(new org.springframework.jdbc.core.JdbcTemplate(datasource));
        doAnswer(call -> {
            jdbcCommands.prepareSend(call.getArgument(0), call.getArgument(1));
            return null;
        }).when(commands).prepareSend(eq(claim), any());
        Runnable transport = mock(Runnable.class);
        assertThrows(org.springframework.dao.DataAccessException.class, () -> new LedgerCallAdapter(commands, 100)
            .execute(attempt, json.createObjectNode(), "worker", 30, Stage.EXTRACTION, wire -> {
                wire.beforeSend(attempt.requestId(), "{}", RequestHasher.sha256("{}"));
                transport.run();
                throw new AssertionError();
            }));
        verifyNoInteractions(transport);
        verify(commands, never()).validate(any(), any(), any(), any(), any());
    }

    @Test void recordsOriginalBytesBeforeValidating() {
        when(commands.claim(attempt, "worker", 30)).thenReturn(claim);
        byte[] raw = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
        var result = json.createObjectNode().put("ok", true);
        var registration = json.createObjectNode();
        new LedgerCallAdapter(commands, 100).execute(attempt, registration, "worker", 30, Stage.EXTRACTION, wire -> {
            wire.beforeSend(attempt.requestId(), "{}", RequestHasher.sha256("{}"));
            wire.receivedBytes(attempt.requestId(), 200, raw);
            return new LedgerCallAdapter.Validated<>(result, LlmLedgerCommands.ValidationStatus.VALIDATED, result, "{}", null);
        });
        var order = inOrder(commands);
        order.verify(commands).registerCall(attempt, registration);
        order.verify(commands).claim(attempt, "worker", 30);
        order.verify(commands).prepareSend(claim, "{}".getBytes(StandardCharsets.UTF_8));
        order.verify(commands).receive(claim, raw, true, raw.length);
        order.verify(commands).validate(claim, LlmLedgerCommands.ValidationStatus.VALIDATED, result, "{}", null);
    }

    @Test void capturedProviderFailureIsRejectedButUncertainDispatchIsNotReplayed() {
        when(commands.claim(attempt,"worker",30)).thenReturn(claim);
        var adapter=new LedgerCallAdapter(commands,100);
        var rejected=new a509.sai42.analysis.llm.api.AssessmentFailure(Stage.EXTRACTION,
            a509.sai42.analysis.llm.api.AssessmentFailure.Kind.PROVIDER_REJECTED,"Rejected");
        assertThrows(rejected.getClass(),()->adapter.execute(attempt,json.createObjectNode(),"worker",30,Stage.EXTRACTION,wire->{
            wire.beforeSend(attempt.requestId(),"{}",RequestHasher.sha256("{}"));
            wire.receivedBytes(attempt.requestId(),400,"{}".getBytes(StandardCharsets.UTF_8));
            throw rejected;
        }));
        verify(commands).validate(claim,LlmLedgerCommands.ValidationStatus.REJECTED,null,null,"PROVIDER_REJECTED");
        clearInvocations(commands);

        var timeout=new a509.sai42.analysis.llm.api.AssessmentFailure(Stage.EXTRACTION,
            a509.sai42.analysis.llm.api.AssessmentFailure.Kind.TIMEOUT,"Unknown outcome");
        assertThrows(timeout.getClass(),()->adapter.execute(attempt,json.createObjectNode(),"worker",30,Stage.EXTRACTION,wire->{
            wire.beforeSend(attempt.requestId(),"{}",RequestHasher.sha256("{}"));
            throw timeout;
        }));
        verify(commands,times(1)).claim(attempt,"worker",30);
        verify(commands,never()).failNotSent(any(),any());
        verify(commands,never()).validate(any(),any(),any(),any(),any());
    }

    @Test void extractsOnlyTheValidatedResponseForTheSameFixedAttempt() {
        UUID id=UUID.randomUUID(),analysis=UUID.randomUUID();
        var response=new a509.sai42.analysis.llm.api.DocumentExtractionResponse(attempt.requestId(),"document-hash",
            java.util.List.of(),java.util.List.of(),java.util.List.of());
        var row=json.createObjectNode().put("analysis_id",analysis.toString()).put("stage","EXTRACTION")
            .put("input_checksum","input").put("manifest_checksum","manifest").put("transport_status","RECEIVED")
            .put("response_capture_complete",true).put("validation_status","VALIDATED");
        row.set("validated_result_json",json.valueToTree(response));
        when(commands.readCall(id,attempt)).thenReturn(row);
        var adapter=new LedgerCallAdapter(commands,100);
        assertEquals(response,adapter.readValidatedExtraction(id,attempt,analysis,"input","manifest").orElseThrow().response());
        assertThrows(IllegalStateException.class,()->adapter.readValidatedExtraction(id,attempt,analysis,"different","manifest"));
        row.put("transport_status","UNKNOWN");
        assertTrue(adapter.readValidatedExtraction(id,attempt,analysis,"input","manifest").isEmpty());
    }
}

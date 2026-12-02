package a509.sai42.analysis.taskfit.integration;

import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.RestClient;
import a509.sai42.common.domain.DataBasis;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class TaskMatchHttpClientTest {
    private static final URI ENDPOINT = URI.create("https://ai.test/contract-fixture");
    private final JsonMapper json = new JsonMapper();
    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final TaskMatchClient.Request request = new TaskMatchClient.Request(UUID.randomUUID(),
        DataBasis.COMPANY_SHARED, UUID.randomUUID(), 1, UUID.randomUUID(), List.of(), List.of(), true);
    private final AtomicInteger decoded = new AtomicInteger();
    private final TaskMatchClient.Response expected = new TaskMatchClient.Response(List.of(), "fixture", "fixture");
    private final TaskMatchHttpClient client = new TaskMatchHttpClient(builder.build(), ENDPOINT,
        input -> json.createObjectNode().put("fixture", input.noticeVersionId().toString()), envelope -> {
            decoded.incrementAndGet();
            return expected;
        });

    @Test void usesExplicitWireMappingOutsideTransaction() {
        server.expect(requestTo(ENDPOINT)).andExpect(method(org.springframework.http.HttpMethod.POST))
            .andExpect(jsonPath("$.fixture").value(request.noticeVersionId().toString()))
            .andRespond(withSuccess("{\"fixture\":true}", MediaType.APPLICATION_JSON));

        assertEquals(expected, client.match(request));
        assertEquals(1, decoded.get());
        server.verify();
    }

    @Test void httpFailureIsNotRetriedOrDecodedAndDoesNotExposeProviderBody() {
        server.expect(requestTo(ENDPOINT)).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE)
            .body("private provider error"));

        var failure = assertThrows(IllegalStateException.class, () -> client.match(request));
        assertFalse(failure.toString().contains("private provider error"));
        assertEquals(0, decoded.get());
        server.verify();
    }

    @Test void transactionStopsBeforeHttp() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThrows(IllegalStateException.class, () -> client.match(request));
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
        server.verify();
    }
}

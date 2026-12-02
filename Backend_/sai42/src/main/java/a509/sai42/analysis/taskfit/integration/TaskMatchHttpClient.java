package a509.sai42.analysis.taskfit.integration;

import java.net.URI;
import java.util.Objects;
import java.util.function.Function;
import org.springframework.http.MediaType;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;

/** Opt-in transport. The binding supplies the trusted endpoint, authentication and negotiated wire mapping. */
public final class TaskMatchHttpClient implements TaskMatchClient {
    private final RestClient http;
    private final URI endpoint;
    private final Function<Request, JsonNode> encode;
    private final Function<JsonNode, Response> decode;

    public TaskMatchHttpClient(RestClient http, URI endpoint, Function<Request, JsonNode> encode,
                               Function<JsonNode, Response> decode) {
        this.http = Objects.requireNonNull(http);
        this.endpoint = Objects.requireNonNull(endpoint);
        this.encode = Objects.requireNonNull(encode);
        this.decode = Objects.requireNonNull(decode);
    }

    @Override
    public Response match(Request request) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Task matching requires an external call outside a transaction");
        }
        JsonNode payload = Objects.requireNonNull(encode.apply(request));
        JsonNode response;
        try {
            response = http.post().uri(endpoint).contentType(MediaType.APPLICATION_JSON)
                .body(payload).retrieve().body(JsonNode.class);
        } catch (RestClientException ex) {
            throw new IllegalStateException("Task matching HTTP call failed");
        }
        if (response == null || !response.isObject()) {
            throw new IllegalStateException("Task matching response envelope is missing or invalid");
        }
        try {
            return Objects.requireNonNull(decode.apply(response));
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Task matching response could not be decoded");
        }
    }
}

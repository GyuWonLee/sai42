package a509.sai42.analysis.llm.client;
import java.net.SocketTimeoutException;
import java.util.Objects;
import java.util.function.Function;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.llm.api.ChatCompletionGateway;
import a509.sai42.analysis.llm.config.LlmAssessmentProperties;
import a509.sai42.analysis.llm.persistence.AssessmentWireStore;
import a509.sai42.analysis.llm.persistence.LedgerCallAdapter;
import a509.sai42.analysis.llm.persistence.LlmLedgerCommands;
import a509.sai42.analysis.llm.client.wire.*;
import java.nio.charset.StandardCharsets;
import tools.jackson.databind.JsonNode;
/**
 * The only class that talks HTTP to the LLM provider. One call per request, no retry, no streaming. Opt-in via
 * sai42.analysis.llm.enabled; the real URL, credential and model come from the supply contract, not from here.
 */
@Component
@ConditionalOnProperty(name="sai42.analysis.llm.enabled",havingValue="true")
public class GmsChatCompletionClient implements ChatCompletionGateway {
    private final RestClient client; private final LlmAssessmentProperties properties;
    private final AssessmentWireRecorder wire;
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(GmsChatCompletionClient.class);
    private final GmsRequestMapper mapper=new GmsRequestMapper(); private final GmsResponseParser parser=new GmsResponseParser();
    @Autowired
    public GmsChatCompletionClient(RestClient.Builder builder,LlmAssessmentProperties properties,AssessmentWireStore store) {
        // 유료 POST는 리다이렉트를 따라가지 않는다(같은 본문 재송신 방지, PaidCallHttp)
        this(builder.requestFactory(PaidCallHttp.requestFactory(properties.timeout(),properties.timeout()))
            .baseUrl(properties.baseUrl()).build(),properties,store);
    }
    /** Core constructor; tests pass a RestClient bound to a mock server. */
    public GmsChatCompletionClient(RestClient client,LlmAssessmentProperties properties,AssessmentWireStore store) {
        this.client=Objects.requireNonNull(client); this.properties=Objects.requireNonNull(properties);
        this.wire=new AssessmentWireRecorder(store);
    }
    @Override public Completion complete(ChatRequest request) {
        return complete(request, wire);
    }

    /** The binding supplies the frozen registration and a stage validator, including its durable result mapping. */
    public <T> T completeRecorded(ChatRequest request, LedgerCallAdapter ledger, LlmLedgerCommands.Attempt attempt,
                                  JsonNode registration, String owner, int leaseSeconds,
                                  Function<Completion, LedgerCallAdapter.Validated<T>> validator) {
        var stage = request.stage();
        if ((stage != AssessmentFailure.Stage.CLASSIFICATION && stage != AssessmentFailure.Stage.SCORING)
            || !request.requestId().equals(attempt.requestId()) || !stage.name().equals(registration.path("stage").asString())) {
            throw new AssessmentFailure(stage, AssessmentFailure.Kind.VALIDATION, "Chat request does not match its registered CALL");
        }
        Objects.requireNonNull(validator);
        // 재실행 재사용(11-11, 9.6 후처리 복구 설계 §2-5): 같은 고정 시도가 이미 검증까지 끝났으면 다시 보내지 않고 보관 응답을 다시 검증만 한다.
        // 지금까지는 같은 시도를 다시 점유하려다 원장이 막아(PREPARED가 아님) 재실행이 이 단계에서 실패했다
        var stored = ledger.storedCall(attempt, registration, stage);
        if (stored.state() == LedgerCallAdapter.StoredState.VALIDATED) return reuseValidated(request, stored.row(), validator);
        return ledger.executePrepared(attempt, registration, owner, leaseSeconds, stage,
            scopedWire -> validator.apply(complete(request, new AssessmentWireRecorder(scopedWire))));
    }

    /**
     * 보관 응답 재검증: 지금 만든 요청 바이트가 그때 보낸 바이트(request_sha256)와 같아야 하고, 보관 응답을 같은 해석·검증에 다시 넣어
     * VALIDATED여야 한다. 송신·원장 쓰기 없음. 다르면 다른 요청의 응답이라 거절한다.
     */
    private <T> T reuseValidated(ChatRequest request, JsonNode row, Function<Completion, LedgerCallAdapter.Validated<T>> validator) {
        var stage = request.stage();
        var body = mapper.map(request);
        if (!body.sha256().equals(row.path("request_sha256").asString(null)))
            throw new AssessmentFailure(stage, AssessmentFailure.Kind.VALIDATION, "Stored response belongs to another request body");
        String response = row.path("response_envelope").asString(null);
        if (response == null || response.isBlank())
            throw new AssessmentFailure(stage, AssessmentFailure.Kind.VALIDATION, "Stored response is not available");
        var parsed = parser.parse(response, body.sha256(), properties.model(), stage);
        var completion = new Completion(parsed.text(), parsed.finishReason(), parsed.modelVersion(), parsed.promptTokens(), parsed.completionTokens(),
            parsed.requestSha256(), parsed.providerRequestId(), new WirePayload(body.json(), response));
        var validated = validator.apply(completion);
        if (validated == null || validated.status() != LlmLedgerCommands.ValidationStatus.VALIDATED)
            throw new AssessmentFailure(stage, AssessmentFailure.Kind.VALIDATION, "Stored response no longer validates");
        log.info("llm_stored_response_reused stage={} requestId={}", stage, request.requestId());
        return validated.value();
    }

    private Completion complete(ChatRequest request, AssessmentWireRecorder wire) {
        a509.sai42.analysis.llm.application.AssessmentTransactionGuard.requireOutside(request.stage());
        if(!properties.model().equals(request.model()) || request.maxOutputTokens()!=properties.maxOutputTokens())
            throw new AssessmentFailure(request.stage(),AssessmentFailure.Kind.VALIDATION,"Request differs from configured provider options");
        if(request.promptChars()>properties.maxRequestChars()) throw new AssessmentFailure(request.stage(),AssessmentFailure.Kind.BUDGET,"Prompt exceeds the request budget");
        var body=mapper.map(request);
        if(body.json().length()>properties.maxRequestChars())
            throw new AssessmentFailure(request.stage(),AssessmentFailure.Kind.BUDGET,"Serialized request exceeds the character budget");
        wire.beforeSend(new AssessmentWireRequest(request.requestId(),body.json(),body.sha256()),request.stage());
        String response;
        try {
            var entity=client.post().uri(properties.path()).contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.AUTHORIZATION,"Bearer "+properties.apiKey()).body(body.json().getBytes(StandardCharsets.UTF_8)).retrieve().toEntity(byte[].class);
            int status=entity.getStatusCode().value();
            response=wire.received(request.requestId(),status,entity.getBody(),request.stage());
            // 리다이렉트를 따르지 않아 3xx도 여기로 온다. 원문은 위에서 보관하고, 200이 아니면 본문이 정상 형태여도 거절한다
            if(status!=200) throw new AssessmentFailure(request.stage(),kind(status),"Provider returned HTTP "+status);
        } catch(RestClientResponseException ex) {
            wire.received(request.requestId(),ex.getStatusCode().value(),ex.getResponseBodyAsByteArray(),request.stage());
            throw new AssessmentFailure(request.stage(),kind(ex.getStatusCode().value()),"Provider returned HTTP "+ex.getStatusCode().value());
        } catch(ResourceAccessException ex) {
            boolean timeout=ex.getCause() instanceof SocketTimeoutException || String.valueOf(ex.getMessage()).toLowerCase().contains("timed out");
            throw new AssessmentFailure(request.stage(),timeout?AssessmentFailure.Kind.TIMEOUT:AssessmentFailure.Kind.TRANSPORT,"Provider unreachable");
        }
        if(response==null || response.isBlank()) throw new AssessmentFailure(request.stage(),AssessmentFailure.Kind.MALFORMED,"Provider returned an empty body");
        var completion=parser.parse(response,body.sha256(),properties.model(),request.stage());
        return new Completion(completion.text(),completion.finishReason(),completion.modelVersion(),completion.promptTokens(),completion.completionTokens(),
            completion.requestSha256(),completion.providerRequestId(),new WirePayload(body.json(),response));
    }
    static AssessmentFailure.Kind kind(int status) {
        if(status==429) return AssessmentFailure.Kind.RATE_LIMITED;
        if(status==503) return AssessmentFailure.Kind.PROVIDER_UNAVAILABLE;
        if(status>=500) return AssessmentFailure.Kind.TRANSPORT;
        return AssessmentFailure.Kind.PROVIDER_REJECTED;
    }
}
